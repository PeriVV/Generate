package com.casc.unittestagent.validation;

import com.casc.unittestagent.generator.TestCodeNormalizationPipeline;
import com.casc.unittestagent.model.MethodModel;
import com.github.javaparser.ParseProblemException;
import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ClassExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import com.github.javaparser.ast.stmt.ExpressionStmt;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Local evidence that an assertion observes the target invocation or its collaborator. */
final class TestBehaviorEvidence {
    private static final Set<String> MOCKITO = Set.of("org.mockito.Mockito");
    private final Map<String, VariableDeclarator> fields = new HashMap<>();
    private final MethodDeclaration test;
    private final ClassOrInterfaceDeclaration owner;
    private final TestValueFlow flow;
    private final MethodModel target;
    private final List<MethodCallExpr> calls;
    private final Set<String> targetNames;
    private final boolean classScope;
    private final List<Invocation> invocations = new ArrayList<>();
    private List<Fixture> fixtures;

    TestBehaviorEvidence(MethodDeclaration method, MethodModel target, Set<String> targetNames, boolean classScope) {
        this.test = method;
        this.owner = method.findAncestor(ClassOrInterfaceDeclaration.class).orElse(null);
        if (owner != null) {
            for (var field : owner.getFields()) {
                for (var variable : field.getVariables()) fields.put(variable.getNameAsString(), variable);
            }
        }
        this.flow = new TestValueFlow(method, fields);
        this.target = target;
        this.targetNames = targetNames;
        this.classScope = classScope;
        this.calls = method.findAll(MethodCallExpr.class).stream().filter(flow::inMethod).toList();
        for (var call : calls) {
            if (invokesTarget(call)) {
                observeReceiver(call, call.getScope().orElse(null));
            }
        }
    }

    List<MethodCallExpr> calls() {
        return calls;
    }

    void observeReceiver(MethodCallExpr act, Expression receiver) {
        invocations.add(new Invocation(act, receiver));
    }

    boolean invokesTarget(MethodCallExpr call) {
        if (!targetNames.contains(call.getNameAsString()) || target == null || target.getClassName() == null
                || !matchesSignature(call, false)) return false;
        var receiver = call.getScope().orElse(null);
        if (receiver != null) return targetReceiver(receiver, 12);
        if (owner == null || !owner.getMethodsByName(call.getNameAsString()).isEmpty()) return false;
        return call.findCompilationUnit().orElseThrow().getImports().stream().anyMatch(item -> item.isStatic()
                && (item.isAsterisk() ? item.getNameAsString().equals(targetOwner(target))
                : item.getNameAsString().equals(targetOwner(target) + "." + call.getNameAsString())));
    }

    boolean matchesSignature(MethodCallExpr call, boolean reflectiveLookup) {
        if (classScope || target == null || target.getMethodId() == null || target.getMethodId().isBlank()) return true;
        var parameters = target.getParameters();
        int offset = reflectiveLookup ? 1 : 0;
        int arity = call.getArguments().size() - offset;
        boolean variadic = !reflectiveLookup && target.getSignature() != null && target.getSignature().contains("...");
        if (variadic ? arity < parameters.size() - 1 : arity != parameters.size()) return false;
        if (target.getDeclaredMethodNames().stream().filter(target.getMethodName()::equals).count() <= 1) return true;
        // An exact static argument type identifies an overload. Widening, boxing, null and
        // a spread vararg need a full Java overload resolver and stay unconfirmed here.
        if (parameters.size() != arity) return false;
        var descriptor = target.getJvmDescriptor();
        var bytecodeTypes = descriptor == null || descriptor.isBlank() ? null : org.objectweb.asm.Type.getArgumentTypes(descriptor);
        if (bytecodeTypes != null && bytecodeTypes.length != parameters.size()) return false;
        for (int index = 0; index < parameters.size(); index++) {
            String expected = bytecodeTypes == null ? parameters.get(index).getType() : bytecodeTypes[index].getClassName();
            var argument = call.getArgument(index + offset);
            String actual;
            if (reflectiveLookup) {
                if (!argument.isClassExpr()) return false;
                actual = argument.asClassExpr().getTypeAsString();
            } else actual = argumentType(argument, 12);
            if (actual == null || !sameArgumentType(actual, expected, call)) return false;
        }
        return true;
    }

    private String argumentType(Expression expression, int depth) {
        if (depth == 0) return null;
        if (expression.isEnclosedExpr()) return argumentType(expression.asEnclosedExpr().getInner(), depth - 1);
        if (expression.isStringLiteralExpr() || expression.isTextBlockLiteralExpr()) return "java.lang.String";
        if (expression.isBooleanLiteralExpr()) return "boolean";
        if (expression.isCharLiteralExpr()) return "char";
        if (expression.isIntegerLiteralExpr()) return "int";
        if (expression.isLongLiteralExpr()) return "long";
        if (expression.isDoubleLiteralExpr()) return expression.toString().matches(".*[fF]") ? "float" : "double";
        if (expression.isObjectCreationExpr()) return expression.asObjectCreationExpr().getTypeAsString();
        if (expression.isCastExpr()) return expression.asCastExpr().getTypeAsString();
        var binding = flow.binding(expression);
        if (binding == null) return null;
        String type = flow.declaredType(binding);
        if (!"var".equals(type)) return type;
        var value = flow.valueAt(binding, expression);
        return value == null ? null : argumentType(value, depth - 1);
    }

    private boolean sameArgumentType(String actual, String expected, Node location) {
        if (actual.equals(expected) && (actual.contains(".") || javax.lang.model.SourceVersion.isKeyword(actual))) return true;
        // A source-only type name may bind to a type in the production package or its imports.
        if (expected.equals("String") && actual.equals("java.lang.String")
                && target.getImports().stream().noneMatch(name -> name.endsWith(".String") && !name.equals(actual))) return true;
        if (!expected.contains(".")) return false;
        if (actual.contains(".")) return actual.equals(expected);
        var unit = location.findCompilationUnit().orElseThrow();
        if (unit.findAll(com.github.javaparser.ast.body.TypeDeclaration.class).stream()
                .anyMatch(type -> type.getNameAsString().equals(actual))) return false;
        var direct = unit.getImports().stream().filter(i -> !i.isAsterisk() && i.getName().getIdentifier().equals(actual)).toList();
        if (!direct.isEmpty()) return direct.size() == 1 && direct.get(0).getNameAsString().equals(expected);
        String pkg = unit.getPackageDeclaration().map(p -> p.getNameAsString() + ".").orElse("");
        return (pkg + actual).equals(expected) || ("java.lang." + actual).equals(expected);
    }

    private boolean targetReceiver(Expression receiver, int depth) {
        if (depth == 0) return false;
        if (receiver.isEnclosedExpr()) return targetReceiver(receiver.asEnclosedExpr().getInner(), depth - 1);
        if (receiver.isObjectCreationExpr()) return targetType(receiver, receiver.asObjectCreationExpr().getTypeAsString(), target);
        if (receiver.isCastExpr()) return targetType(receiver, receiver.asCastExpr().getTypeAsString(), target);
        var binding = flow.binding(receiver);
        if (binding != null && binding.declaration() != null) {
            String declared = flow.declaredType(binding);
            if (!"var".equals(declared)) return targetType(receiver, declared, target);
            var value = flow.valueAt(binding, receiver);
            return value != null && targetReceiver(value, depth - 1);
        }
        return (receiver.isNameExpr() || receiver.isFieldAccessExpr()) && targetType(receiver, receiver.toString(), target);
    }

    private static String targetOwner(MethodModel target) {
        String id = target.getMethodId();
        if (id != null && id.contains("#")) return id.substring(0, id.indexOf('#')).replace('$', '.');
        String pkg = target.getPackageName();
        return pkg == null || pkg.isBlank() ? target.getClassName() : pkg + "." + target.getClassName();
    }

    static boolean targetType(Node location, String declared, MethodModel target) {
        if (declared == null || target == null || target.getClassName() == null) return false;
        String ownerName = targetOwner(target);
        String type = declared.split("<", 2)[0].strip();
        if (type.contains(".")) return type.equals(ownerName);
        if (!type.equals(target.getClassName())) return false;
        var unit = location.findCompilationUnit().orElseThrow();
        if (unit.findAll(com.github.javaparser.ast.body.TypeDeclaration.class).stream()
                .anyMatch(local -> local.getNameAsString().equals(type))) return false;
        var direct = unit.getImports().stream().filter(i -> !i.isAsterisk() && i.getName().getIdentifier().equals(type)).toList();
        if (!direct.isEmpty()) return direct.size() == 1 && ownerName.equals(direct.get(0).getNameAsString());
        String pkg = unit.getPackageDeclaration().map(p -> p.getNameAsString() + ".").orElse("");
        if ((pkg + type).equals(ownerName)) return true;
        var wildcards = unit.getImports().stream().filter(i -> i.isAsterisk() && !i.isStatic()).toList();
        return wildcards.size() == 1 && (wildcards.get(0).getNameAsString() + "." + type).equals(ownerName);
    }

    boolean observesValue(Expression actual, MethodCallExpr assertion, boolean includeUnresolved) {
        return readsObservation(actual, assertion.getNameAsString().startsWith("assertThrows"), includeUnresolved, 24);
    }

    private boolean readsObservation(Expression expression, boolean runsLambda, boolean includeUnresolved, int remaining) {
        if (remaining == 0) return false;
        for (var call : expression.findAll(MethodCallExpr.class)) {
            if (flow.inMethod(call) && (invokesTarget(call) || includeUnresolved && targetNames.contains(call.getNameAsString()))
                    && executesWithin(call, expression, runsLambda)) {
                return true;
            }
        }
        for (var use : expression.findAll(Expression.class)) {
            if (!executesWithin(use, expression, runsLambda)) continue;
            var binding = flow.binding(use);
            if (binding == null) continue;
            if (readsReceiverState(use) && binding.declaration() != null) {
                for (var invocation : invocations) {
                    if (invocation.receiver() != null && TestValueFlow.reaches(invocation.call(), use)
                            && flow.sameValue(invocation.receiver(), use)) {
                        return true;
                    }
                }
            }
            Expression value = flow.valueAt(binding, use);
            if (value != null && readsObservation(value, false, includeUnresolved, remaining - 1)) return true;
        }
        return false;
    }

    private static boolean executesWithin(Node use, Expression expression, boolean runsLambda) {
        for (Node node = use; node != expression; node = node.getParentNode().orElseThrow()) {
            Node parent = node.getParentNode().orElseThrow();
            if (parent instanceof AssignExpr assignment && assignment.getTarget() == node) return false;
            if (parent instanceof LambdaExpr lambda && !runsLambda) {
                if (!(lambda.getParentNode().orElse(null) instanceof MethodCallExpr wrapper)
                        || !wrapper.getNameAsString().equals("assertDoesNotThrow")) return false;
            }
        }
        return true;
    }

    private static boolean readsReceiverState(Expression receiver) {
        var parent = receiver.getParentNode().orElse(null);
        while (parent instanceof com.github.javaparser.ast.expr.EnclosedExpr enclosed) {
            receiver = enclosed;
            parent = enclosed.getParentNode().orElse(null);
        }
        return parent instanceof MethodCallExpr call && call.getScope().orElse(null) == receiver
                || parent instanceof com.github.javaparser.ast.expr.FieldAccessExpr field && field.getScope() == receiver;
    }

    /** Absence is observable only for an actual local mock passed to a real, direct void invocation.
     * Keep a single use between creation and verification: aliases, resets, earlier verification or
     * other consumers would make the absence of recorded interactions ambiguous. */
    boolean observesNoInteraction(MethodCallExpr check) {
        if (!Set.of("verifyNoMoreInteractions", "verifyNoInteractions").contains(check.getNameAsString())
                || target == null || !"void".equals(target.getReturnType()) || classScope
                || !directStatement(test, check) || check.getArguments().size() != 1
                || !TestCodeNormalizationPipeline.boundTo(check, MOCKITO)
                || !(check.getArgument(0) instanceof NameExpr mock)) return false;
        var binding = flow.binding(mock);
        if (binding == null || binding.field() || !(flow.valueAt(binding, mock) instanceof MethodCallExpr creation)
                || !(creation.getParentNode().orElse(null) instanceof VariableDeclarator variable)
                || !directStatement(test, variable.getParentNode().orElseThrow())
                || !creation.getNameAsString().equals("mock") || creation.getArguments().size() != 1
                || !creation.getArgument(0).isClassExpr() || !TestCodeNormalizationPipeline.boundTo(creation, MOCKITO))
            return false;
        var uses = test.findAll(NameExpr.class).stream().filter(n -> TestValueFlow.before(n, check)
                && flow.sameValue(n, mock)).toList();
        if (uses.size() != 1 || !(uses.get(0).getParentNode().orElse(null) instanceof MethodCallExpr act)
                || !directStatement(test, act) || !TestValueFlow.reaches(act, check)
                || !invokesTarget(act) || !realSubject(act) || act.getArguments().size() != target.getParameters().size())
            return false;
        for (int i = 0; i < act.getArguments().size(); i++) {
            if (act.getArgument(i) == uses.get(0)) return canInteract(target.getParameters().get(i).getName());
        }
        return false;
    }

    private static boolean directStatement(MethodDeclaration method, Node expression) {
        return expression.getParentNode().orElse(null) instanceof ExpressionStmt statement
                && statement.getParentNode().orElse(null) == method.getBody().orElse(null);
    }

    private boolean realSubject(MethodCallExpr act) {
        var receiver = act.getScope().orElse(null);
        var subject = receiver == null ? null : flow.binding(receiver);
        if (target.isStaticMethod()) return receiver == null || (receiver.isNameExpr() || receiver.isFieldAccessExpr())
                && (subject == null || subject.declaration() == null);
        if (receiver == null) return false;
        if (subject != null) {
            var field = subject.field() ? fields.get(subject.name()) : null;
            if (fieldAnnotated(field, "org.mockito.Mock") || fieldAnnotated(field, "org.mockito.Spy")) return false;
            var construction = subjectValue(subject, receiver);
            if (construction == null) {
                return fieldAnnotated(field, "org.mockito.InjectMocks") && fixtureFieldUnchanged(subject, receiver)
                        && (hasMockitoExtension() || fixtures().stream().anyMatch(fixture ->
                        fixture.method().findAll(MethodCallExpr.class).stream().anyMatch(call ->
                                directStatement(fixture.method(), call) && call.getArguments().size() == 1
                                        && call.getArgument(0).isThisExpr()
                                        && Set.of("initMocks", "openMocks").contains(call.getNameAsString())
                                        && TestCodeNormalizationPipeline.boundTo(call, Set.of("org.mockito.MockitoAnnotations")))));
            }
            receiver = construction.value();
        }
        return receiver.isObjectCreationExpr() && receiver.asObjectCreationExpr().getAnonymousClassBody().isEmpty()
                && targetType(receiver, receiver.asObjectCreationExpr().getTypeAsString(), target);
    }

    /** The parameter must actually be a potential interaction sink in production, even on paths
     * where this particular input produces no calls. Mere membership in the signature is insufficient. */
    private boolean canInteract(String parameter) {
        String source = target.getMethodBodyText();
        if (source == null || source.isBlank()) return false;
        var sites = target.getCallContexts().stream().filter(c -> "PARAMETER_OBJECT_CALL".equals(c.getKind())
                && c.getOwner() != null && c.getOwner().startsWith(parameter + ":")
                && !Set.of("equals", "hashCode", "toString", "getClass").contains(c.getMethodName()))
                .map(c -> c.getExpression()).toList();
        if (sites.isEmpty()) return false;
        try {
            var body = StaticJavaParser.parseBlock(source);
            if (body.findAll(AssignExpr.class).stream().anyMatch(a -> a.getTarget().toString().equals(parameter))) return false;
            return body.findAll(MethodCallExpr.class).stream().anyMatch(call ->
                    call.getParentNode().orElse(null) instanceof ExpressionStmt && sites.contains(call.toString())
                            && call.findAncestor(LambdaExpr.class).isEmpty() && call.findAncestor(MethodDeclaration.class).isEmpty());
        } catch (ParseProblemException unknown) {
            return false;
        }
    }

    boolean observesInteraction(MethodCallExpr verify) {
        if (verify.getArguments().isEmpty() || !TestCodeNormalizationPipeline.boundTo(verify, MOCKITO)
                || !(verify.getParentNode().orElse(null) instanceof MethodCallExpr interaction)
                || interaction.getScope().orElse(null) != verify) return false;
        Expression mock = verify.getArgument(0);
        var binding = flow.binding(mock);
        if (binding == null || calledDirectly(mock, interaction.getNameAsString(), verify)) return false;
        for (var invocation : invocations) {
            if (!TestValueFlow.reaches(invocation.call(), verify)) continue;
            if (invocation.call().getArguments().stream().anyMatch(arg -> flow.sameValue(mock, arg))) return true;
            if (invocation.receiver() == null) continue;
            var subject = flow.binding(invocation.receiver());
            if (subject == null) continue;
            var constructed = subjectValue(subject, invocation.receiver());
            if (constructed != null && constructed.value().isObjectCreationExpr()
                    && constructed.value().asObjectCreationExpr().getArguments().stream()
                            .anyMatch(arg -> usesMock(arg, constructed.flow(), mock))) {
                return true;
            }
            if (usesMockitoInjection(subject, invocation, binding, mock, interaction.getNameAsString())) return true;
        }
        return false;
    }

    private boolean calledDirectly(Expression mock, String methodName, MethodCallExpr verify) {
        if (calls.stream().anyMatch(call -> call.getNameAsString().equals(methodName)
                && TestValueFlow.before(call, verify) && call.getScope().filter(scope -> flow.sameValue(mock, scope)).isPresent()
                && !withinStubbing(call))) return true;
        var binding = flow.binding(mock);
        return binding.field() && flow.latestWrite(binding, mock) == null && fixtures().stream().anyMatch(fixture ->
                fixture.method().findAll(MethodCallExpr.class).stream().anyMatch(call ->
                        call.getNameAsString().equals(methodName) && !withinStubbing(call)
                                && call.getScope().filter(scope -> binding.equals(fixture.flow().binding(scope))).isPresent()));
    }

    private static boolean withinStubbing(MethodCallExpr call) {
        for (var parent = call.getParentNode().orElse(null); parent instanceof MethodCallExpr wrapper;
             parent = parent.getParentNode().orElse(null)) {
            if (wrapper.getNameAsString().equals("when") && TestCodeNormalizationPipeline.boundTo(wrapper, MOCKITO)) return true;
        }
        return false;
    }

    private FixtureValue subjectValue(TestValueFlow.Binding subject, Expression receiver) {
        if (flow.latestWrite(subject, receiver) != null) {
            Expression value = flow.valueAt(subject, receiver);
            return value == null ? null : new FixtureValue(value, flow);
        }
        if (!subject.field()) return null;
        FixtureValue value = null;
        for (var fixture : fixtures()) {
            var writes = fixture.flow().writesTo(subject);
            if (writes.isEmpty()) continue;
            if (value != null || writes.size() != 1) return null;
            var write = writes.get(0);
            if (write.value() == null || !(write.node().getParentNode().orElse(null) instanceof ExpressionStmt statement)
                    || statement.getParentNode().orElse(null) != fixture.method().getBody().orElse(null)) return null;
            value = new FixtureValue(write.value(), fixture.flow());
        }
        if (value != null) return value;
        var field = fields.get(subject.name());
        return field == null ? null : field.getInitializer().map(initializer -> new FixtureValue(initializer, null)).orElse(null);
    }

    private boolean usesMock(Expression argument, TestValueFlow construction, Expression mock) {
        if (construction == flow) return flow.sameValue(argument, mock);
        var binding = flow.binding(mock);
        var argumentBinding = (construction == null ? flow : construction).binding(argument);
        return binding != null && binding.field() && binding.equals(argumentBinding) && fixtureFieldUnchanged(binding, mock);
    }

    private boolean usesMockitoInjection(TestValueFlow.Binding subject, Invocation invocation,
                                         TestValueFlow.Binding mock, Expression use, String verifiedMethod) {
        if (owner == null || target == null || !invocation.call().getNameAsString().equals(target.getMethodName())
                || !subject.field() || !mock.field() || !fixtureFieldUnchanged(subject, invocation.receiver())
                || !fixtureFieldUnchanged(mock, use)) return false;
        var receiver = fields.get(subject.name());
        var collaborator = fields.get(mock.name());
        if (!fieldAnnotated(receiver, "org.mockito.InjectMocks") || !fieldAnnotated(collaborator, "org.mockito.Mock")
                || !hasMockitoExtension()) {
            return false;
        }
        String mockType = simpleType(collaborator.getTypeAsString());
        return fields.values().stream().filter(field -> fieldAnnotated(field, "org.mockito.Mock")
                && mockType.equals(simpleType(field.getTypeAsString()))).count() == 1
                && target.getDependencies().stream().anyMatch(dependency -> !dependency.isInternallyOwned()
                && !dependency.isMethodParameter() && mock.name().equals(dependency.getFieldName())
                && mockType.equals(simpleType(dependency.getFieldType()))
                && dependency.getCalledMethods().contains(verifiedMethod));
    }

    private boolean hasMockitoExtension() {
        return owner != null && owner.getAnnotations().stream().anyMatch(annotation ->
                annotationType(annotation, "org.junit.jupiter.api.extension.ExtendWith")
                        && annotation.findAll(ClassExpr.class).stream().anyMatch(extension ->
                        boundType(extension, extension.getTypeAsString(), "org.mockito.junit.jupiter.MockitoExtension")));
    }

    private boolean fixtureFieldUnchanged(TestValueFlow.Binding field, Node use) {
        return flow.latestWrite(field, use) == null
                && fixtures().stream().noneMatch(fixture -> !fixture.flow().writesTo(field).isEmpty());
    }

    private List<Fixture> fixtures() {
        if (fixtures == null) {
            fixtures = owner == null ? List.of() : owner.getMethods().stream()
                    .filter(method -> annotated(method, "org.junit.jupiter.api.BeforeEach") || annotated(method, "org.junit.Before"))
                    .map(method -> new Fixture(method, new TestValueFlow(method, fields))).toList();
        }
        return fixtures;
    }

    private static boolean fieldAnnotated(VariableDeclarator variable, String type) {
        return variable != null && variable.getParentNode().orElse(null) instanceof FieldDeclaration field && annotated(field, type);
    }

    private static boolean annotated(NodeWithAnnotations<?> declaration, String type) {
        return declaration.getAnnotations().stream().anyMatch(annotation -> annotationType(annotation, type));
    }

    private static boolean annotationType(com.github.javaparser.ast.expr.AnnotationExpr annotation, String type) {
        return boundType(annotation, annotation.getNameAsString(), type);
    }

    private static boolean boundType(Node node, String name, String type) {
        if (name.equals(type)) return true;
        if (!name.equals(simpleType(type))) return false;
        String packageName = type.substring(0, type.lastIndexOf('.'));
        return node.findCompilationUnit().orElseThrow().getImports().stream().anyMatch(item -> !item.isStatic()
                && (item.isAsterisk() ? item.getNameAsString().equals(packageName) : item.getNameAsString().equals(type)));
    }

    private static String simpleType(String type) {
        if (type == null) return "";
        int generic = type.indexOf('<');
        String raw = generic < 0 ? type : type.substring(0, generic);
        return raw.substring(raw.lastIndexOf('.') + 1).strip();
    }

    private record Invocation(MethodCallExpr call, Expression receiver) { }
    private record Fixture(MethodDeclaration method, TestValueFlow flow) { }
    private record FixtureValue(Expression value, TestValueFlow flow) { }
}
