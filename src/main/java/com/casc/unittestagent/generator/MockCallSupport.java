package com.casc.unittestagent.generator;

import com.casc.unittestagent.model.DependencyModel;
import com.casc.unittestagent.model.MethodModel;
import com.casc.unittestagent.model.ProjectSymbolSnapshot;
import com.github.javaparser.ast.expr.MethodCallExpr;

import java.util.Set;
import java.util.function.Predicate;

/** Resolve a direct invocation before constructing Mockito stubs or verification expressions. */
final class MockCallSupport {
    private MockCallSupport() {}

    private static final Set<String> OBJECT_METHODS = Set.of("equals", "hashCode", "getClass", "toString", "clone",
            "wait", "notify", "notifyAll", "finalize");

    /** A standalone test class cannot declare the subject's own type variables. Keep concrete generic types. */
    static String fieldType(MethodModel method, DependencyModel dependency) {
        String type = dependency.getFieldType();
        if (type == null || !type.contains("<") || method.getTypeVariables().isEmpty()) return type;
        int angle = type.indexOf('<');
        for (String argument : type.substring(angle).split("[<>,\\s\\[\\]?]+")) {
            if (method.getTypeVariables().contains(argument)) return type.substring(0, angle).strip();
        }
        return type;
    }

    static boolean inaccessible(MethodModel method, DependencyModel dependency) {
        if (method.getMemberClasses().isEmpty() || dependency.getFieldType() == null) return false;
        String raw = dependency.getFieldType().split("<", 2)[0].strip();
        for (var member : method.getMemberClasses()) {
            if (!member.privateType()) continue;
            String nested = method.getClassName() + "." + member.name();
            if (raw.equals(nested) || raw.equals(method.getPackageName() + "." + nested)) return true;
        }
        return false;
    }

    static String accessProblem(MethodModel method) {
        for (var d : method.getDependencies()) {
            if (!d.isInternallyOwned() && !d.getCallExpressions().isEmpty() && inaccessible(method, d))
                return "依赖 " + d.getFieldName() + " 的类型为私有成员，测试类无法直接声明。请通过可访问的工厂或公开入口准备实例。";
        }
        return "";
    }

    static DirectOptionalDelegation resolve(MethodModel method, MethodCallExpr call,
                                             ProjectSymbolSnapshot symbols, Set<String> returns) {
        return resolve(method, call, symbols, returns::contains);
    }

    static DirectOptionalDelegation resolve(MethodModel method, MethodCallExpr call,
                                             ProjectSymbolSnapshot symbols, Predicate<String> returns) {
        if (OBJECT_METHODS.contains(call.getNameAsString()) || call.getArguments().stream()
                .anyMatch(arg -> arg.isTextBlockLiteralExpr() || arg.isNullLiteralExpr())) return null;
        var direct = DirectOptionalDelegation.resolve(method, call).orElse(null);
        if (direct == null) return null;
        var dependency = direct.dependency();
        String type = dependency.getFieldType();
        if (type == null || type.endsWith("[]") || JUnitMockitoTestGenerator.isUnmockableValueType(type)
                || method.isStaticMethod() && !dependency.isMethodParameter()
                || method.getDependencies().stream().filter(d -> dependency.getFieldName().equals(d.getFieldName())).count() != 1)
            return null;
        var candidates = ProjectTypeLookup.candidates(method, symbols, type.replaceFirst("<.*", ""));
        if (candidates.stream().anyMatch(t -> t.isFinalType() || t.isSealedType())) return null;
        return BranchMockPlan.returnType(method, dependency, direct.call(), symbols).filter(returns).isPresent()
                ? direct : null;
    }

    static boolean jdkType(MethodModel method, ProjectSymbolSnapshot symbols, String type, String qualified) {
        if (qualified.equals(type)) return true;
        int dot = qualified.lastIndexOf('.');
        if (!qualified.substring(dot + 1).equals(type) || type.equals(method.getClassName())
                || method.getSourceTypeNames().contains(type)
                || method.getMemberClasses().stream().anyMatch(t -> type.equals(t.name()))
                || method.getImports().stream().anyMatch(i -> i.endsWith("." + type) && !qualified.equals(i))
                || ProjectTypeLookup.candidates(method, symbols, type).stream()
                    .anyMatch(t -> !qualified.equals(t.getQualifiedName()))) return false;
        return qualified.startsWith("java.lang.") || method.getImports().contains(qualified)
                || method.getImports().contains(qualified.substring(0, dot) + ".*");
    }

    static boolean shadowed(MethodModel method, String name) {
        return name.equals(method.getClassName()) || method.getSourceTypeNames().contains(name)
                || method.getMemberClasses().stream().anyMatch(c -> name.equals(c.name()))
                || method.getImports().stream().anyMatch(i -> i.endsWith("." + name) && !i.equals("java.lang." + name));
    }

    static String sample(String type, int index) {
        return switch (type) {
            case "String", "java.lang.String" -> "\"value" + index + "\"";
            case "int", "Integer", "java.lang.Integer" -> Integer.toString(index);
            case "long", "Long", "java.lang.Long" -> index + "L";
            case "boolean", "Boolean", "java.lang.Boolean" -> Boolean.toString(index % 2 == 1);
            default -> null;
        };
    }
}
