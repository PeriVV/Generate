package com.casc.unittestagent.coverage;

import com.casc.unittestagent.model.RuntimeDiagnostic;
import com.casc.unittestagent.util.JavaSourceParsing;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import java.util.*;
import java.util.regex.Pattern;

/** Removes only simple mock stubs identified by the current Mockito execution, in one batch.
 * The caller must compile and run the entire class, preserving all previously passing tests.
 */
public final class UnusedStubCleanup {
    private static final String UNUSED = "org.mockito.exceptions.misusing.UnnecessaryStubbingException";
    private static final Pattern LOCATION = Pattern.compile("->\\s*at\\s+([\\w.$]+)\\.([\\w$]+)\\(([^():]+)\\.java:(\\d+)\\)");
    private static final Set<String> TESTS = Set.of("Test", "ParameterizedTest", "RepeatedTest", "TestFactory", "TestTemplate");
    public record Patch(String code, List<String> tests, List<String> evidence, boolean shared) {
        public boolean available() { return !evidence.isEmpty(); }
    }
    private UnusedStubCleanup() { }

    public static Patch propose(String code, List<RuntimeDiagnostic> diagnostics, Set<String> failingTests) {
        try {
            var unit = JavaSourceParsing.parse(code);
            // A locally declared when/mock could rebind an unqualified Mockito API.
            if (unit.findAll(MethodDeclaration.class).stream().anyMatch(m -> Set.of("when", "mock").contains(m.getNameAsString())))
                return empty(code);
            var removals = new LinkedHashSet<ExpressionStmt>();
            var tests = new LinkedHashSet<String>(); var evidence = new ArrayList<String>(); boolean shared = false;
            for (var diagnostic : diagnostics) {
                if (diagnostic == null || !UNUSED.equals(diagnostic.getExceptionType())) continue;
                // Only the numbered Mockito origin lines, never arbitrary stack frames.
                var locations = LOCATION.matcher(diagnostic.getMessage());
                while (locations.find()) {
                    String owner = locations.group(1).replace('$', '.'); String method = locations.group(2);
                    int line = Integer.parseInt(locations.group(4));
                    for (var declaration : unit.findAll(MethodDeclaration.class)) {
                        if (!declaration.getNameAsString().equals(method) || declaration.getBody().isEmpty()) continue;
                        var type = declaration.findAncestor(ClassOrInterfaceDeclaration.class).orElse(null);
                        if (type == null || !owner.equals(type.getFullyQualifiedName().orElse(""))
                                || unit.getTypes().isEmpty() || !locations.group(3).equals(unit.getType(0).getNameAsString())) continue;
                        boolean test = declaration.getAnnotations().stream().anyMatch(a -> TESTS.contains(a.getName().getIdentifier()));
                        if (test && !failingTests.contains(method)) continue;
                        if (test && declaration.getBody().orElseThrow().getStatements().size() <= 1) continue;
                        if (!test && (declaration.findAll(MethodCallExpr.class).stream().anyMatch(UnusedStubCleanup::oracle)
                                || unit.findAll(MethodCallExpr.class).stream().filter(UnusedStubCleanup::oracle)
                                .anyMatch(c -> c.findAll(MethodCallExpr.class).stream().anyMatch(h -> h.getNameAsString().equals(method))))) continue;
                        for (var statement : declaration.getBody().orElseThrow().getStatements()) {
                            if (!(statement instanceof ExpressionStmt expr) || !statement.getRange().map(r -> r.begin.line <= line && line <= r.end.line).orElse(false)
                                    || !simpleMockStub(expr, declaration, type)) continue;
                            // Multiple expressions on one reported line are ambiguous; leave them to review.
                            long sameLine = declaration.getBody().orElseThrow().getStatements().stream()
                                    .filter(s -> s.getRange().map(r -> r.begin.line <= line && line <= r.end.line).orElse(false)).count();
                            if (sameLine != 1 || !removals.add(expr)) continue;
                            evidence.add("Mockito unused stub: " + owner + "#" + method + ":" + line + " " + expr);
                            if (test) tests.add(method); else shared = true;
                        }
                    }
                }
            }
            if (removals.isEmpty()) return empty(code);
            removals.forEach(Node::remove);
            if(unit.findAll(MethodDeclaration.class).stream().anyMatch(m->tests.contains(m.getNameAsString())
                    &&m.getAnnotations().stream().anyMatch(a->TESTS.contains(a.getName().getIdentifier()))
                    &&m.getBody().map(b->b.getStatements().isEmpty()).orElse(true)))return empty(code);
            return new Patch(unit.toString(), List.copyOf(tests), List.copyOf(evidence), shared);
        } catch (RuntimeException unknown) { return empty(code); }
    }

    private static boolean simpleMockStub(ExpressionStmt statement, MethodDeclaration method, ClassOrInterfaceDeclaration type) {
        if (!(statement.getExpression() instanceof MethodCallExpr returns) || !returns.getNameAsString().equals("thenReturn")
                || returns.getArguments().isEmpty() || returns.getArguments().stream().anyMatch(a -> !pureReturn(a,method,type))
                || !(returns.getScope().orElse(null) instanceof MethodCallExpr when) || !when.getNameAsString().equals("when")
                || when.getArguments().size() != 1 || !(when.getArgument(0) instanceof MethodCallExpr invocation)
                || invocation.getArguments().stream().anyMatch(a -> !fixtureValue(a, method, 0) && !matcher(a, method))) return false;
        boolean mockitoWhen = when.getScope().map(Object::toString).map(s -> s.equals("Mockito") || s.equals("org.mockito.Mockito"))
                .orElseGet(() -> method.findCompilationUnit().orElseThrow().getImports().stream()
                        .anyMatch(i -> i.isStatic() && (i.getNameAsString().equals("org.mockito.Mockito.when")
                                || i.isAsterisk() && i.getNameAsString().equals("org.mockito.Mockito"))));
        if (!mockitoWhen || !(invocation.getScope().orElse(null) instanceof NameExpr receiver)) return false;
        String name = receiver.getNameAsString();
        if(method.findAll(AssignExpr.class).stream().anyMatch(a->a.getTarget().toString().equals(name)))return false;
        var locals = method.findAll(VariableDeclarator.class).stream().filter(v -> v.getNameAsString().equals(name)).toList();
        if (!locals.isEmpty()) return locals.size() == 1 && locals.get(0).getInitializer().orElse(null) instanceof MethodCallExpr mock
                && mock.getNameAsString().equals("mock") && mock.getArguments().size() == 1 && mock.getArgument(0).isClassExpr()
                && mock.getScope().map(Object::toString).map(s->s.equals("Mockito")||s.equals("org.mockito.Mockito"))
                    .orElseGet(()->method.findCompilationUnit().orElseThrow().getImports().stream().anyMatch(i->i.isStatic()
                        &&(i.getNameAsString().equals("org.mockito.Mockito.mock")||i.isAsterisk()&&i.getNameAsString().equals("org.mockito.Mockito"))));
        if (method.getParameters().stream().anyMatch(p -> p.getNameAsString().equals(name))) return false;
        if(type.findAll(AssignExpr.class).stream().anyMatch(a->Set.of(name,"this."+name).contains(a.getTarget().toString())))return false;
        return type.getFields().stream().anyMatch(f -> f.getVariables().stream().anyMatch(v -> v.getNameAsString().equals(name))
                && f.getAnnotations().stream().anyMatch(a -> a.getName().getIdentifier().equals("Mock"))
                && f.getAnnotations().stream().noneMatch(a -> a.getName().getIdentifier().equals("Spy")||a.toString().contains("CALLS_REAL_METHODS"))
                && f.getVariables().stream().filter(v->v.getNameAsString().equals(name)).noneMatch(v->v.getInitializer().isPresent()));
    }
    private static boolean matcher(Expression value, MethodDeclaration method) {
        if (!(value instanceof MethodCallExpr call) || !Set.of("any", "anyString", "anyLong", "anyInt", "anyList", "anySet", "anyMap", "eq", "isNull", "nullable").contains(call.getNameAsString())) return false;
        var unit = method.findCompilationUnit().orElseThrow();
        String name = call.getNameAsString();
        if (unit.findAll(MethodDeclaration.class).stream().anyMatch(declaration -> declaration.getNameAsString().equals(name))) return false;
        boolean mockitoMatcher = call.getScope()
                .map(scope -> boundType(unit, scope, "org.mockito.Mockito")
                        || boundType(unit, scope, "org.mockito.ArgumentMatchers"))
                .orElseGet(() -> unit.getImports().stream().anyMatch(i -> i.isStatic()
                        && Set.of("org.mockito.Mockito", "org.mockito.ArgumentMatchers").stream()
                        .anyMatch(owner -> i.getNameAsString().equals(i.isAsterisk() ? owner : owner + "." + name))));
        return mockitoMatcher && call.getArguments().stream().allMatch(argument -> fixtureValue(argument, method, 0));
    }
    private static boolean pureReturn(Expression value,MethodDeclaration method,ClassOrInterfaceDeclaration type) {
        if(fixtureValue(value, method, 0))return true;
        if(!(value instanceof MethodCallExpr call))return false;
        String scope=call.getScope().map(Object::toString).orElse("");
        if(!call.getArguments().isEmpty()||!Set.of("toString","getAbsolutePath").contains(call.getNameAsString()))return false;
        if(call.getNameAsString().equals("toString")&&call.getScope().isPresent()&&temporaryPath(call.getScope().get(),type,0))return true;
        return type.getFields().stream().anyMatch(f->f.getVariables().stream().anyMatch(v->v.getNameAsString().equals(scope)
                    &&Set.of("Path","java.nio.file.Path","File","java.io.File").contains(v.getTypeAsString()))
                &&f.getAnnotations().stream().anyMatch(a->a.getName().getIdentifier().equals("TempDir")));
    }

    // These factories allocate values without invoking user code on their elements.
    private static boolean fixtureValue(Expression value, MethodDeclaration method, int depth) {
        if (depth > 4) return false;
        if (pureValue(value)) return true;
        if (value instanceof EnclosedExpr enclosed) return fixtureValue(enclosed.getInner(), method, depth + 1);
        if (!(value instanceof MethodCallExpr call) || call.getScope().isEmpty()) return false;
        var unit = method.findCompilationUnit().orElseThrow();
        Expression scope = call.getScope().orElseThrow();
        String name = call.getNameAsString();
        int count = call.getArguments().size();
        boolean knownFactory = switch (name) {
            case "of" -> boundType(unit, scope, "java.util.List")
                    || count == 1 && boundType(unit, scope, "java.util.Optional");
            case "ofNullable" -> count == 1 && boundType(unit, scope, "java.util.Optional");
            case "empty" -> count == 0 && boundType(unit, scope, "java.util.Optional");
            case "singletonList" -> count == 1 && boundType(unit, scope, "java.util.Collections");
            case "emptyList", "emptySet", "emptyMap" -> count == 0 && boundType(unit, scope, "java.util.Collections");
            default -> false;
        };
        return knownFactory && call.getArguments().stream().allMatch(argument -> fixtureValue(argument, method, depth + 1));
    }
    private static boolean temporaryPath(Expression value,ClassOrInterfaceDeclaration type,int depth) {
        if(depth>4)return false;
        if(value instanceof MethodCallExpr call)return call.getNameAsString().equals("resolve")&&call.getArguments().size()==1
                &&call.getArgument(0).isStringLiteralExpr()&&call.getScope().isPresent()&&temporaryPath(call.getScope().get(),type,depth+1);
        if(!(value instanceof NameExpr name))return false;
        return type.getFields().stream().anyMatch(f->f.getVariables().stream().anyMatch(v->v.getNameAsString().equals(name.getNameAsString())
                    &&Set.of("Path","java.nio.file.Path").contains(v.getTypeAsString()))
                &&f.getAnnotations().stream().anyMatch(a->a.getNameAsString().equals("org.junit.jupiter.api.io.TempDir")
                    ||a.getNameAsString().equals("TempDir")&&type.findCompilationUnit().orElseThrow().getImports().stream().anyMatch(i->!i.isStatic()
                        &&(i.getNameAsString().equals("org.junit.jupiter.api.io.TempDir")||i.isAsterisk()&&i.getNameAsString().equals("org.junit.jupiter.api.io")))));
    }
    private static boolean boundType(CompilationUnit unit, Expression scope, String qualifiedType) {
        String text = scope.toString();
        String simple = qualifiedType.substring(qualifiedType.lastIndexOf('.') + 1);
        if (!text.equals(qualifiedType) && !text.equals(simple)) return false;
        String root = text.split("\\.", 2)[0];
        if (unit.findAll(VariableDeclarator.class).stream().anyMatch(v -> v.getNameAsString().equals(root))
                || unit.findAll(com.github.javaparser.ast.body.Parameter.class).stream().anyMatch(p -> p.getNameAsString().equals(root))
                || unit.findAll(com.github.javaparser.ast.body.TypeDeclaration.class).stream().anyMatch(t -> t.getNameAsString().equals(root))) {
            return false;
        }
        return text.equals(qualifiedType) || unit.getImports().stream()
                .anyMatch(i -> !i.isStatic() && !i.isAsterisk() && i.getNameAsString().equals(qualifiedType));
    }
    private static boolean pureValue(Expression value) {
        return value instanceof LiteralExpr || value instanceof NameExpr || value instanceof ClassExpr
                || value instanceof FieldAccessExpr f && pureValue(f.getScope())
                || value instanceof UnaryExpr u && Set.of(UnaryExpr.Operator.MINUS, UnaryExpr.Operator.PLUS, UnaryExpr.Operator.LOGICAL_COMPLEMENT).contains(u.getOperator()) && pureValue(u.getExpression())
                || value instanceof EnclosedExpr e && pureValue(e.getInner())
                || value instanceof CastExpr c && pureValue(c.getExpression());
    }
    private static boolean oracle(MethodCallExpr call) { return call.getNameAsString().startsWith("assert") || call.getNameAsString().startsWith("verify") || call.getNameAsString().startsWith("assume"); }
    private static Patch empty(String code) { return new Patch(code, List.of(), List.of(), false); }
}
