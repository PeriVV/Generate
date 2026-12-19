package com.casc.unittestagent.coverage;

import com.casc.unittestagent.generator.RepairCandidateRejectedException;
import com.casc.unittestagent.model.*;
import com.casc.unittestagent.util.CodeFingerprint;
import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.*;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.ExpressionStmt;

import java.util.*;

/** Source-backed initialization facts; these do not authorize new business expectations. */
public final class FixturePreparationAnalyzer {
    private FixturePreparationAnalyzer() { }
    public record Requirement(String owner, String field, String setup, String evidence) { }
    public record Proof(String testHash, List<Requirement> requirements) {
        public boolean proven() { return !requirements.isEmpty(); }
        public List<String> evidence() { return requirements.stream().map(Requirement::evidence).toList(); }
    }

    public static List<String> describe(MethodModel method, List<String> sources) {
        List<String> facts = new ArrayList<>();
        requirements(method, sources).forEach(r -> facts.add(r.evidence()));
        for (CompilationUnit unit : parse(sources)) for (ClassOrInterfaceDeclaration owner : unit.findAll(ClassOrInterfaceDeclaration.class)) {
            String name = owner.getFullyQualifiedName().orElse(owner.getNameAsString());
            for (FieldDeclaration field : owner.getFields()) for (VariableDeclarator variable : field.getVariables()) {
                if (field.isPrivate() && com.casc.unittestagent.parser.OwnedStateAnalyzer.internallyOwned(owner, field, variable))
                    facts.add("INTERNAL_STATE " + name + "." + variable.getNameAsString() + " = " + variable.getInitializer().map(Node::toString).orElse("由公开生命周期建立")
                            + "；这是自行建立的真实状态，不是可注入协作者。通过公开入口准备，不要另造同名 mock 或替换私有字段。");
            }
            for (MethodDeclaration setup : owner.getMethods()) {
                if (!setup.isPublic() || setup.isStatic() || setup.getBody().isEmpty()) continue;
                if (setup.getAnnotations().stream().noneMatch(a -> a.getName().getIdentifier().equals("PostConstruct"))
                        && !setup.getNameAsString().equals("afterPropertiesSet")) continue;
                String text = setup.toString();
                facts.add("PUBLIC_LIFECYCLE " + name + "；直接构造对象不会自动执行此入口。先准备构造依赖、配置和 loader 返回的真实数据，再调用："
                        + text.substring(0, Math.min(text.length(), 2000)));
            }
            if (facts.size() >= 48) return List.copyOf(facts.subList(0, 48));
        }
        return List.copyOf(facts);
    }

    public static Proof analyze(MethodModel method, List<String> sources, String code, List<RuntimeDiagnostic> diagnostics) {
        if (diagnostics == null || diagnostics.isEmpty() || diagnostics.stream().anyMatch(d -> d == null
                || !d.getExpectedExceptionType().isBlank()
                || !(d.getRootCauseType().equals("java.lang.NullPointerException")
                || d.getExceptionType().equals("java.lang.NullPointerException")
                || d.getCategory().equals("ASSERTION_VALUE_MISMATCH") && d.getActualValue().equals("null"))))
            return new Proof("", List.of());
        try {
            var test = com.casc.unittestagent.util.JavaSourceParsing.parse(code);
            if (test.findAll(com.github.javaparser.ast.expr.AnnotationExpr.class).stream().anyMatch(a -> Set.of(
                    "SpringBootTest", "ContextConfiguration", "ContextHierarchy", "SpringJUnitConfig", "SpringJUnitWebConfig")
                    .contains(a.getName().getIdentifier())) || code.contains("SpringExtension") || code.contains("SpringRunner")
                    || code.contains("ApplicationContext") || code.contains("SpringApplication")) return new Proof("", List.of());
            List<Requirement> missing = requirements(method, sources).stream().filter(r ->
                    !executedSetup(test, method, r, diagnostics)
                    && !activeStaticMock(test, method, r, diagnostics)
                    && !code.contains("getDeclaredField") && !code.contains("ReflectionTestUtils")).toList();
            return new Proof(CodeFingerprint.sha256(code), missing);
        } catch (RuntimeException unknown) { return new Proof("", List.of()); }
    }

    /** Only append explicit public lifecycle calls in BeforeEach; preserve every existing statement. */
    public static void validate(Proof proof, String current, String proposed) {
        if (!proof.proven()) return;
        if (!proof.testHash().equals(CodeFingerprint.sha256(current))) throw rejected("初始化证据已过期。");
        var before = com.casc.unittestagent.util.JavaSourceParsing.parse(current); var after = com.casc.unittestagent.util.JavaSourceParsing.parse(proposed);
        SharedFixtureImportGuard.validate(before, after);
        int removed = 0;
        for (ClassOrInterfaceDeclaration owner : after.findAll(ClassOrInterfaceDeclaration.class)) {
            var prior = before.findAll(ClassOrInterfaceDeclaration.class).stream().filter(c ->
                    c.getFullyQualifiedName().equals(owner.getFullyQualifiedName())).findFirst().orElse(null);
            if (prior == null) throw rejected("初始化修复不得增加类型。");
            for (MethodDeclaration setup : new ArrayList<>(owner.getMethods())) {
                if (setup.getBody().isEmpty() || setup.getAnnotations().stream().noneMatch(a -> a.getName().getIdentifier().equals("BeforeEach"))) continue;
                for (var statement : new ArrayList<>(setup.getBody().get().getStatements())) {
                    if (!(statement instanceof ExpressionStmt expression) || !(expression.getExpression() instanceof MethodCallExpr call)
                            || !call.getArguments().isEmpty() || call.getScope().isEmpty()
                            || !(call.getScope().get() instanceof ObjectCreationExpr creation)) continue;
                    boolean authorized = proof.requirements().stream().anyMatch(r -> call.getNameAsString().equals(r.setup())
                            && resolves(after, creation.getType().getNameWithScope(), r.owner()));
                    if (authorized) { statement.remove(); removed++; }
                }
                if (prior.getMethodsByName(setup.getNameAsString()).isEmpty() && setup.getBody().get().getStatements().isEmpty()) setup.remove();
            }
        }
        if (removed == 0 || !canonical(before).equals(canonical(after)))
            throw rejected("只允许在 @BeforeEach 追加 new 已证明类型(真实依赖).公开初始化方法()；原测试、helper 和共享语句必须保持不变。");
    }

    private static List<Requirement> requirements(MethodModel method, List<String> sources) {
        if (method == null) return List.of();
        List<ClassOrInterfaceDeclaration> types = parse(sources).stream().flatMap(u -> u.findAll(ClassOrInterfaceDeclaration.class).stream()).toList();
        List<MethodDeclaration> pending = new ArrayList<>(); Set<MethodDeclaration> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        types.stream().filter(c -> c.getNameAsString().equals(method.getClassName())
                        && c.findCompilationUnit().orElseThrow().getPackageDeclaration().map(p -> p.getNameAsString()).orElse("").equals(method.getPackageName()))
                .flatMap(c -> c.getMethodsByName(method.getMethodName()).stream())
                .filter(m -> m.getParameters().size() == method.getParameters().size())
                .filter(m -> java.util.stream.IntStream.range(0, m.getParameters().size()).allMatch(i ->
                        (m.getParameter(i).getTypeAsString() + (m.getParameter(i).isVarArgs() ? "[]" : "")).replace(" ", "")
                                .equals(method.getParameters().get(i).getType().replace("...", "[]").replace(" ", ""))))
                .forEach(pending::add);
        List<Requirement> result = new ArrayList<>();
        for (int i = 0; i < pending.size() && i < 60; i++) {
            var current = pending.get(i); if (!visited.add(current) || current.getBody().isEmpty()) continue;
            var owner = current.findAncestor(ClassOrInterfaceDeclaration.class).orElse(null); if (owner == null) continue;
            for (MethodCallExpr call : current.getBody().get().findAll(MethodCallExpr.class)) {
                String scope = call.getScope().map(Node::toString).orElse("");
                if (scope.isEmpty() || scope.equals("this")) {
                    owner.getMethodsByName(call.getNameAsString()).stream().filter(m -> m.getParameters().size() == call.getArguments().size()).forEach(pending::add);
                } else {
                    types.stream().filter(c -> resolves(current.findCompilationUnit().orElseThrow(), scope, c.getFullyQualifiedName().orElse("")))
                            .flatMap(c -> c.getMethodsByName(call.getNameAsString()).stream()).filter(m -> m.isStatic()
                                    && m.getParameters().size() == call.getArguments().size()).forEach(pending::add);
                }
            }
            if (!current.isStatic()) continue;
            for (FieldDeclaration field : owner.getFields()) for (VariableDeclarator variable : field.getVariables()) {
                if (!field.isStatic() || field.isFinal() || variable.getInitializer().filter(e -> !e.isNullLiteralExpr()).isPresent()
                        || !simple(variable.getTypeAsString()).equals(owner.getNameAsString())) continue;
                String name = variable.getNameAsString();
                if (owner.getConstructors().stream().flatMap(c -> c.findAll(AssignExpr.class).stream())
                        .anyMatch(a -> a.getTarget().toString().equals(name)
                                || a.getTarget().toString().equals(owner.getNameAsString() + "." + name))) continue;
                if (current.findAll(MethodCallExpr.class).stream().noneMatch(c -> c.getScope().map(Node::toString).orElse("").equals(name))) continue;
                for (MethodDeclaration setup : owner.getMethods()) {
                    if (!setup.isPublic() || setup.isStatic() || !setup.getParameters().isEmpty() || setup.getBody().isEmpty()
                            || setup.getBody().get().getStatements().size() != 1) continue;
                    var statement = setup.getBody().get().getStatement(0);
                    if (!(statement instanceof ExpressionStmt expression) || !(expression.getExpression() instanceof AssignExpr assignment)
                            || assignment.getOperator() != AssignExpr.Operator.ASSIGN || !assignment.getTarget().toString().equals(name)
                            || !assignment.getValue().isThisExpr()) continue;
                    String qualified = owner.getFullyQualifiedName().orElse("");
                    var fact = new Requirement(qualified, name, setup.getNameAsString(), "STATIC_DELEGATE_INITIALIZATION " + qualified + "." + name
                            + " 默认 null；可达静态入口 " + current.getNameAsString() + " 通过它调用实例方法。必须在业务调用前 new " + qualified
                            + "(已准备的真实依赖)." + setup.getNameAsString() + "()；仅构造不会赋值此静态代理。源码证据：" + setup);
                    if (result.stream().noneMatch(r -> r.owner().equals(qualified) && r.field().equals(name))) result.add(fact);
                }
            }
        }
        return result;
    }

    private static List<MethodDeclaration> setupRoots(CompilationUnit test, List<RuntimeDiagnostic> diagnostics) {
        Set<String> failed = new HashSet<>(); Set<String> classes = new HashSet<>();
        for (var diagnostic : diagnostics) {
            String id = diagnostic.getTestId(); int hash = id.indexOf('#'); if (hash < 0) continue;
            classes.add(id.substring(0, hash).replace('$', '.'));
            String name = id.substring(hash + 1); int paren = name.indexOf('('); failed.add(paren < 0 ? name : name.substring(0, paren));
        }
        List<MethodDeclaration> roots = new ArrayList<>();
        for (var owner : test.findAll(ClassOrInterfaceDeclaration.class)) {
            if (!classes.isEmpty() && !classes.contains(owner.getFullyQualifiedName().orElse(""))) continue;
            owner.getMethods().stream().filter(FixturePreparationAnalyzer::lifecycle).forEach(roots::add);
            owner.getMethods().stream().filter(m -> failed.contains(m.getNameAsString())).forEach(roots::add);
        }
        return roots;
    }
    private static boolean lifecycle(MethodDeclaration method) {
        return method.getAnnotations().stream().anyMatch(a -> Set.of("BeforeEach", "BeforeAll").contains(a.getName().getIdentifier()));
    }
    private enum Prefix { CONTINUE, PREPARED, ACT }
    private static boolean executedSetup(CompilationUnit test, MethodModel target, Requirement requirement, List<RuntimeDiagnostic> diagnostics) {
        for (var root : setupRoots(test, diagnostics)) {
            Prefix result = prefix(root.getBody().orElse(null), root, test, target, requirement, new HashSet<>(), 0);
            if (result == Prefix.PREPARED) return true;
            if (result == Prefix.ACT) return false;
        }
        return false;
    }
    private static Prefix prefix(Node node, MethodDeclaration method, CompilationUnit test, MethodModel target,
                                  Requirement requirement, Set<MethodDeclaration> path, int depth) {
        if (node == null || depth > 12) return Prefix.CONTINUE;
        if (node instanceof LambdaExpr || node instanceof MethodDeclaration || node instanceof ClassOrInterfaceDeclaration) return Prefix.CONTINUE;
        if (node instanceof com.github.javaparser.ast.stmt.IfStmt || node instanceof com.github.javaparser.ast.stmt.TryStmt
                || node instanceof com.github.javaparser.ast.stmt.SwitchStmt || node instanceof SwitchExpr
                || node instanceof com.github.javaparser.ast.stmt.ForStmt || node instanceof com.github.javaparser.ast.stmt.ForEachStmt
                || node instanceof com.github.javaparser.ast.stmt.WhileStmt || node instanceof com.github.javaparser.ast.stmt.DoStmt)
            return node.findAll(MethodCallExpr.class).stream().anyMatch(c -> c.getNameAsString().equals(target.getMethodName())) ? Prefix.ACT : Prefix.CONTINUE;
        // Postorder follows expression evaluation: receiver/arguments execute before the call.
        for (var child : node.getChildNodes()) {
            Prefix result = prefix(child, method, test, target, requirement, path, depth);
            if (result != Prefix.CONTINUE) return result;
        }
        if (!(node instanceof MethodCallExpr call)) return Prefix.CONTINUE;
        if (call.getNameAsString().equals(target.getMethodName())) return Prefix.ACT;
        var owner = method.findAncestor(ClassOrInterfaceDeclaration.class).orElseThrow();
        if (call.getNameAsString().equals(requirement.setup()) && call.getArguments().isEmpty() && call.getScope().isPresent()) {
            var receiver = call.getScope().get();
            if (receiver instanceof ObjectCreationExpr creation && resolves(test, creation.getType().getNameWithScope(), requirement.owner())) return Prefix.PREPARED;
            String name = receiver.toString().replaceFirst("^this\\.", "");
            var variables = new ArrayList<>(method.findAll(VariableDeclarator.class)); owner.getFields().forEach(f -> variables.addAll(f.getVariables()));
            if (variables.stream().anyMatch(v -> v.getNameAsString().equals(name)
                    && (v.findAncestor(FieldDeclaration.class).isPresent() || v.getBegin().isPresent() && call.getBegin().isPresent() && v.getBegin().get().isBefore(call.getBegin().get()))
                    && v.getInitializer().orElse(null) instanceof ObjectCreationExpr creation
                    && resolves(test, creation.getType().getNameWithScope(), requirement.owner()))) return Prefix.PREPARED;
        }
        if (call.getScope().isEmpty() || call.getScope().get().isThisExpr()) for (var helper : owner.getMethodsByName(call.getNameAsString())) {
            if (helper.getParameters().size() != call.getArguments().size() || !path.add(helper)) continue;
            Prefix result = prefix(helper.getBody().orElse(null), helper, test, target, requirement, path, depth + 1); path.remove(helper);
            if (result != Prefix.CONTINUE) return result;
        }
        return Prefix.CONTINUE;
    }
    private static boolean activeStaticMock(CompilationUnit test, MethodModel target, Requirement requirement, List<RuntimeDiagnostic> diagnostics) {
        for (var root : setupRoots(test, diagnostics)) for (var call : root.findAll(MethodCallExpr.class)) {
            if (!call.getNameAsString().equals("mockStatic") || call.getArguments().isEmpty() || !call.getArgument(0).isClassExpr()
                    || !resolves(test, call.getArgument(0).asClassExpr().getTypeAsString(), requirement.owner())) continue;
            var firstAct = root.findAll(MethodCallExpr.class).stream().filter(c -> c.getNameAsString().equals(target.getMethodName()) && c.getBegin().isPresent())
                    .min(Comparator.comparingInt((MethodCallExpr c) -> c.getBegin().get().line).thenComparingInt(c -> c.getBegin().get().column));
            if (firstAct.isPresent() && (call.getBegin().isEmpty() || !call.getBegin().get().isBefore(firstAct.get().getBegin().orElseThrow()))) continue;
            var scope = call.findAncestor(com.github.javaparser.ast.stmt.TryStmt.class).orElse(null);
            if (scope != null) {
                if (firstAct.isPresent() && scope.getTryBlock().findAll(MethodCallExpr.class).contains(firstAct.get())) return true;
            } else if (lifecycle(root) || root.findAll(MethodCallExpr.class).stream().filter(c -> c.getNameAsString().equals(target.getMethodName()))
                    .anyMatch(c -> call.getBegin().isPresent() && c.getBegin().isPresent() && call.getBegin().get().isBefore(c.getBegin().get()))) return true;
        }
        return false;
    }

    private static List<CompilationUnit> parse(List<String> sources) {
        List<CompilationUnit> result = new ArrayList<>(); if (sources == null) return result;
        for (String source : sources) try { result.add(com.casc.unittestagent.util.JavaSourceParsing.parse(source)); } catch (RuntimeException unknown) { /* No source proof. */ }
        return result;
    }
    private static String canonical(CompilationUnit unit) {
        var copy = unit.clone(); copy.getImports().clear(); copy.getAllContainedComments().forEach(Node::remove); return copy.toString();
    }
    private static String simple(String name) { int dot = name.lastIndexOf('.'); return name.substring(dot + 1); }
    private static boolean resolves(CompilationUnit unit, String reference, String qualified) {
        if (qualified.isBlank()) return false;
        if (reference.equals(qualified)) return true;
        if (!reference.equals(simple(qualified))) return false;
        var imports = unit.getImports().stream().filter(i -> !i.isStatic() && !i.isAsterisk() && simple(i.getNameAsString()).equals(reference)).toList();
        if (!imports.isEmpty()) return imports.size() == 1 && imports.get(0).getNameAsString().equals(qualified);
        return unit.getPackageDeclaration().map(p -> p.getNameAsString() + "." + reference).orElse(reference).equals(qualified);
    }
    private static RepairCandidateRejectedException rejected(String message) { return new RepairCandidateRejectedException(RepairCandidateRejectedException.Stage.REPAIR_SCOPE, message); }
}
