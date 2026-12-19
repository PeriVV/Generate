package com.casc.unittestagent.coverage;

import com.casc.unittestagent.generator.RepairCandidateRejectedException;
import com.casc.unittestagent.model.RuntimeDiagnostic;
import com.casc.unittestagent.model.ProjectSymbolSnapshot;
import com.casc.unittestagent.model.CallableSymbol;
import com.casc.unittestagent.util.CodeFingerprint;
import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.*;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import java.util.*;
import java.util.regex.Pattern;

/** The actual Mockito unused-stub location proves which shared helper may be repaired. */
public final class SharedStubAnalyzer {
    private SharedStubAnalyzer() { }
    public record Proof(String testHash, Set<String> helpers, List<String> evidence, Set<Integer> unusedLines) {
        public boolean proven() { return !helpers.isEmpty(); }
    }
    private static final Pattern LOCATION = Pattern.compile("(?:->\\s*at|at)\\s+([\\w.$]+)\\.([\\w$]+)\\(([^():]+)\\.java:(\\d+)\\)");

    public static Proof analyze(String code, List<RuntimeDiagnostic> diagnostics) {
        if (diagnostics == null || diagnostics.isEmpty() || diagnostics.stream().anyMatch(d -> d == null
                || !d.getExceptionType().equals("org.mockito.exceptions.misusing.UnnecessaryStubbingException")))
            return new Proof("", Set.of(), List.of(), Set.of());
        try {
            var unit = com.casc.unittestagent.util.JavaSourceParsing.parse(code); Set<String> helpers = new LinkedHashSet<>(); Set<Integer> unusedLines = new LinkedHashSet<>(); List<String> evidence = new ArrayList<>();
            for (var diagnostic : diagnostics) {
                var locations = LOCATION.matcher(diagnostic.getMessage() + "\n" + diagnostic.getFailureDetails());
                while (locations.find()) {
                    String owner = locations.group(1).replace('$', '.'); String method = locations.group(2); int line = Integer.parseInt(locations.group(4));
                    for (MethodDeclaration helper : unit.findAll(MethodDeclaration.class)) {
                        if (!helper.getNameAsString().equals(method) || helper.getBody().isEmpty() || isTest(helper)
                                || helper.findAncestor(ClassOrInterfaceDeclaration.class).map(c -> !c.getFullyQualifiedName().orElse("").equals(owner)).orElse(true)
                                || helper.findAll(MethodCallExpr.class).stream().anyMatch(SharedStubAnalyzer::oracle)
                                || unit.findAll(MethodCallExpr.class).stream().anyMatch(call -> oracle(call)
                                && call.findAll(MethodCallExpr.class).stream().anyMatch(c -> c.getNameAsString().equals(method)))) continue;
                        boolean stub = helper.findAll(MethodCallExpr.class).stream().anyMatch(c -> Set.of("when", "thenReturn", "thenThrow", "doReturn", "doThrow", "doNothing").contains(c.getNameAsString())
                                && c.getRange().map(r -> r.begin.line <= line && r.end.line >= line).orElse(false));
                        if (!stub) continue;
                        unusedLines.add(line);
                        String identity = owner + "#" + helper.getSignature();
                        if (helpers.add(identity)) evidence.add("SHARED_UNUSED_STUB " + identity + "，真实 Mockito 报告行 " + line
                                + "：" + code.lines().skip(line - 1L).findFirst().orElse("")
                                + "。修复此 helper 的共享准备，优先用真实 DTO 与已证明的 setter 承载参数值，或只建立当前路径需要的 stub。"
                                + "保持 helper 参数含义、全部测试正文和断言，不允许 lenient、关闭严格检查或修改其他 helper。共享修改后执行全类回归。");
                    }
                }
            }
            return new Proof(CodeFingerprint.sha256(code), Set.copyOf(helpers), List.copyOf(evidence), Set.copyOf(unusedLines));
        } catch (RuntimeException unknown) { return new Proof("", Set.of(), List.of(), Set.of()); }
    }

    public static void validate(Proof proof, String current, String proposed) {
        validate(proof, current, proposed, null);
    }
    public static void validate(Proof proof, String current, String proposed, ProjectSymbolSnapshot symbols) {
        if (!proof.proven()) return;
        if (!proof.testHash().equals(CodeFingerprint.sha256(current))) throw rejected("共享 stub 证据已过期。");
        var before = com.casc.unittestagent.util.JavaSourceParsing.parse(current); var after = com.casc.unittestagent.util.JavaSourceParsing.parse(proposed);
        SharedFixtureImportGuard.validate(before, after);
        for (MethodDeclaration helper : after.findAll(MethodDeclaration.class)) {
            String identity = helper.findAncestor(ClassOrInterfaceDeclaration.class).map(c -> c.getFullyQualifiedName().orElse("")).orElse("") + "#" + helper.getSignature();
            if (!proof.helpers().contains(identity)) continue;
            MethodDeclaration original = before.findAll(MethodDeclaration.class).stream().filter(m -> m.findAncestor(ClassOrInterfaceDeclaration.class)
                    .map(c -> c.getFullyQualifiedName().orElse("") + "#" + m.getSignature()).orElse("").equals(identity)).findFirst().orElseThrow();
            if (helper.getBody().isEmpty() || helper.findAll(MethodCallExpr.class).stream().anyMatch(c -> oracle(c) || c.getNameAsString().equals("lenient"))
                    || helper.toString().contains("LENIENT")) throw rejected("共享 stub 修复不得弱化检查或插入 Oracle。");
            var declaration = helper.clone(); declaration.setBody(original.getBody().orElseThrow().clone());
            if (!canonical(declaration).equals(canonical(original))) throw rejected("共享 stub 修复不得修改 helper 签名或注解。");
            if (!allowedHelperBody(original, helper, proof.unusedLines(), symbols))
                throw rejected("共享 helper 只能删除真实报告的多余 stub，或将 mock/getter stub 等价改成无参真实 DTO/setter；必须保留原参数值与其余语句。");
            helper.setBody(original.getBody().orElseThrow().clone());
        }
        before.getImports().clear(); after.getImports().clear();
        if (!canonical(before).equals(canonical(after))) throw rejected("共享 stub 修复只能调整有真实行号证据的 helper，所有测试和其余共享成员必须不变。");
    }

    private static boolean isTest(MethodDeclaration m) { return m.getAnnotations().stream().anyMatch(a -> Set.of("Test", "ParameterizedTest", "RepeatedTest", "TestFactory", "TestTemplate").contains(a.getName().getIdentifier())); }
    private static boolean allowedHelperBody(MethodDeclaration original, MethodDeclaration proposed, Set<Integer> unusedLines, ProjectSymbolSnapshot symbols) {
        var trimmed = original.clone();
        for (var statement : new ArrayList<>(trimmed.getBody().orElseThrow().getStatements())) {
            if (statement.isExpressionStmt() && statement.findAll(MethodCallExpr.class).stream().anyMatch(c ->
                    Set.of("when", "thenReturn", "thenThrow", "doReturn", "doThrow", "doNothing").contains(c.getNameAsString()))
                    && statement.getRange().map(r -> unusedLines.stream().anyMatch(line -> r.begin.line <= line && line <= r.end.line)).orElse(false)) statement.remove();
        }
        if (canonical(trimmed).equals(canonical(proposed))) return true;
        var real = original.clone(); var objects = real.findAll(VariableDeclarator.class).stream().filter(v ->
                v.getInitializer().orElse(null) instanceof MethodCallExpr call && call.getNameAsString().equals("mock")
                        && call.getArguments().size() == 1 && call.getArgument(0).isClassExpr()).toList();
        if (objects.size() != 1) return false;
        var object = objects.get(0); var mock = object.getInitializer().orElseThrow().asMethodCallExpr();
        object.setInitializer("new " + mock.getArgument(0).asClassExpr().getType() + "()");
        int converted = 0;
        for (var statement : new ArrayList<>(real.getBody().orElseThrow().getStatements())) {
            if (!statement.isExpressionStmt() || !(statement.asExpressionStmt().getExpression() instanceof MethodCallExpr returns)
                    || !returns.getNameAsString().equals("thenReturn") || returns.getArguments().size() != 1
                    || !(returns.getScope().orElse(null) instanceof MethodCallExpr when) || !when.getNameAsString().equals("when")
                    || when.getArguments().size() != 1 || !(when.getArgument(0) instanceof MethodCallExpr getter)
                    || !getter.getArguments().isEmpty() || !getter.getScope().map(Node::toString).orElse("").equals(object.getNameAsString())) continue;
            String name = getter.getNameAsString(); String suffix = name.startsWith("get") ? name.substring(3) : name.startsWith("is") ? name.substring(2) : "";
            if (suffix.isEmpty() || !standardProperty(symbols, mock.getArgument(0).asClassExpr().getTypeAsString(), name, "set" + suffix)) return false;
            statement.replace(StaticJavaParser.parseStatement(object.getNameAsString() + ".set" + suffix + "(" + returns.getArgument(0) + ");")); converted++;
        }
        return converted > 0 && canonical(real).equals(canonical(proposed));
    }
    private static boolean standardProperty(ProjectSymbolSnapshot snapshot, String type, String getter, String setter) {
        if (snapshot == null) return false;
        var types = snapshot.getTypes().stream().filter(t -> t.getQualifiedName().equals(type) || !type.contains(".") && t.getQualifiedName().endsWith("." + type)).toList();
        if (types.size() != 1) return false;
        List<CallableSymbol> getters = types.get(0).getMethods().stream().filter(m -> m.getName().equals(getter) && m.getParameterTypes().isEmpty()).toList();
        List<CallableSymbol> setters = types.get(0).getMethods().stream().filter(m -> m.getName().equals(setter) && m.getParameterTypes().size() == 1).toList();
        return getters.stream().anyMatch(g -> !g.getPropertyReadField().isBlank() && setters.stream().anyMatch(s -> s.getPropertyWriteField().equals(g.getPropertyReadField())));
    }
    private static boolean oracle(MethodCallExpr c) { return c.getNameAsString().startsWith("assert") || c.getNameAsString().startsWith("verify") || c.getNameAsString().startsWith("assume"); }
    private static String canonical(Node n) { var copy = n.clone(); copy.getAllContainedComments().forEach(Node::remove); return copy.toString(); }
    private static RepairCandidateRejectedException rejected(String message) { return new RepairCandidateRejectedException(RepairCandidateRejectedException.Stage.REPAIR_SCOPE, message); }
}
