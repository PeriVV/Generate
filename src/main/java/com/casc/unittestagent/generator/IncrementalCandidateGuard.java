package com.casc.unittestagent.generator;

import com.casc.unittestagent.util.JavaSourceParsing;
import com.casc.unittestagent.util.CodeFingerprint;
import com.casc.unittestagent.validation.JUnitTestInventory;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import java.util.*;
import java.util.stream.Collectors;

/** An extension can add tests/private helpers, but cannot silently rewrite a verified fixture or test. */
public final class IncrementalCandidateGuard {
    private IncrementalCandidateGuard() { }

    /** Insert only new declarations, leaving the verified file and its region comments byte-for-byte intact. */
    public static String appendMethods(String baseline, List<String> additions) {
        if (additions.isEmpty()) return baseline;
        var unit = JavaSourceParsing.parse(baseline);
        if (unit.getTypes().size() != 1 || !unit.getType(0).isClassOrInterfaceDeclaration())
            reject("增量补测需要唯一的顶层测试类。");
        var type = unit.getType(0).asClassOrInterfaceDeclaration();
        var names = type.getMethods().stream().map(MethodDeclaration::getNameAsString).collect(Collectors.toSet());
        var parser = new com.github.javaparser.JavaParser(new com.github.javaparser.ParserConfiguration()
                .setLanguageLevel(com.github.javaparser.ParserConfiguration.LanguageLevel.JAVA_17));
        for (String source : additions) {
            var parsed = parser.parseMethodDeclaration(source);
            if (!parsed.isSuccessful() || parsed.getResult().isEmpty())
                reject("additionalMethods 每一项须为一个完整的 Java 方法声明。");
            String name = parsed.getResult().orElseThrow().getNameAsString();
            if (!names.add(name)) reject("追加方法与现有方法或同批方法重名：" + name);
        }
        var closing = type.getEnd().orElseThrow();
        int offset = com.intellij.openapi.util.text.StringUtil.lineColToOffset(baseline, closing.line - 1, closing.column - 1);
        if (offset < 0 || offset >= baseline.length() || baseline.charAt(offset) != '}')
            reject("无法定位顶层测试类的结束位置。");
        String newline = baseline.contains("\r\n") ? "\r\n" : "\n";
        String inserted = additions.stream().map(source -> source.replace("\r\n", "\n").replace("\n", newline))
                .collect(Collectors.joining(newline + newline, newline, newline));
        String candidate = baseline.substring(0, offset) + inserted + baseline.substring(offset);
        validate(baseline, candidate);
        return candidate;
    }

    public static void validate(String baseline, String candidate) {
        var before = JavaSourceParsing.parse(baseline); var after = JavaSourceParsing.parse(candidate);
        if (before.getTypes().size() != 1 || after.getTypes().size() != 1)
            reject("增量候选必须保留唯一顶层测试类。");
        var a = before.getType(0); var b = after.getType(0);
        if (!before.getPackageDeclaration().equals(after.getPackageDeclaration()) || !a.getNameAsString().equals(b.getNameAsString()))
            reject("增量候选改变了测试类身份。");
        var headerA = a.clone(); headerA.getMembers().clear(); var headerB = b.clone(); headerB.getMembers().clear();
        if (!canonical(headerA).equals(canonical(headerB))) reject("增量候选改变了测试类注解、继承或修饰符。");
        var originalImports = before.getImports().stream().map(Object::toString).collect(Collectors.toSet());
        if (!after.getImports().stream().map(Object::toString).collect(Collectors.toSet()).containsAll(originalImports))
            reject("增量候选删除了原有导入。");
        var usedNames = before.findAll(SimpleName.class).stream().map(SimpleName::asString).collect(Collectors.toSet());
        var usedCalls = before.findAll(MethodCallExpr.class).stream()
                .map(MethodCallExpr::getNameAsString).collect(Collectors.toSet());
        before.findAll(MethodReferenceExpr.class).forEach(reference -> usedCalls.add(reference.getIdentifier()));
        for (var imported : after.getImports()) if (!originalImports.contains(imported.toString())) {
            if (imported.isAsterisk() || usedNames.contains(imported.getName().getIdentifier())
                    || imported.isStatic() && usedCalls.contains(imported.getName().getIdentifier()))
                reject("新增导入可能改变已有测试的符号绑定，请使用全限定名。");
        }
        var originals = a.getMembers().stream().map(IncrementalCandidateGuard::canonical).toList();
        var remaining = new ArrayList<BodyDeclaration<?>>();
        int next = 0;
        for (var member : b.getMembers()) {
            if (next < originals.size() && originals.get(next).equals(canonical(member))) next++;
            else remaining.add(member);
        }
        if (next != originals.size()) reject("增量候选修改、删除或重排了已验证的测试、字段或辅助方法。");
        for (var member : remaining) {
            if (!member.isMethodDeclaration()) reject("新增字段、初始化块或嵌套类需要重新准备装配方案。");
            var method = member.asMethodDeclaration();
            if (method.getAnnotations().stream().anyMatch(a1 -> Set.of("BeforeEach", "BeforeAll", "AfterEach", "AfterAll",
                    "Before", "After", "BeforeClass", "AfterClass", "ExtendWith").contains(a1.getName().getIdentifier())))
                reject("新增方法不得改变已有生命周期或扩展。");
            if (usedCalls.contains(method.getNameAsString())) reject("新增方法会遮蔽已有调用：" + method.getNameAsString());
            if (!JUnitTestInventory.isTest(after, method)
                    && (!method.isPrivate() || !method.getAnnotations().isEmpty()))
                reject("增量仅允许新增测试方法及无生命周期注解的私有辅助方法。");
        }
        if (JUnitTestInventory.methods(candidate).size() <= JUnitTestInventory.methods(baseline).size())
            reject("增量候选没有新增可执行测试方法组。");
    }
    public static String fixtureCode(String code) {
        var unit = JavaSourceParsing.parse(code); var type = unit.getType(0);
        type.getMembers().removeIf(m -> m instanceof MethodDeclaration method && JUnitTestInventory.isTest(unit, method));
        return canonical(unit);
    }
    public static String fixtureHash(String code) { return CodeFingerprint.sha256(fixtureCode(code)); }
    private static String canonical(Node node) {
        var copy = node.clone(); copy.getAllContainedComments().forEach(com.github.javaparser.ast.comments.Comment::remove);
        copy.removeComment(); return copy.toString();
    }
    private static void reject(String message) { throw new IllegalArgumentException(message); }
}
