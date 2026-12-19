package com.casc.unittestagent.validation;

import com.casc.unittestagent.util.JavaSourceParsing;
import com.casc.unittestagent.util.GeneratedTestRegions;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.nodeTypes.NodeWithTypeParameters;
import com.github.javaparser.ast.type.Type;
import com.github.javaparser.ast.type.TypeParameter;
import java.util.*;

/** Shared source inventory and binding of real JUnit IDs to declared method groups. */
public final class JUnitTestInventory {
    private JUnitTestInventory() { }
    public record Method(String id, String owner, String name, int start, int end, boolean removable,
                         String runtimeParameters) {
        public Method(String id, String owner, String name, int start, int end, boolean removable) {
            this(id, owner, name, start, end, removable,
                    normalizedParameters(id.substring(id.lastIndexOf('(') + 1, id.length() - 1)));
        }

        public Method protectedFromRemoval() {
            return new Method(id, owner, name, start, end, false, runtimeParameters);
        }
    }
    private static final Set<String> ANNOTATIONS = Set.of("org.junit.jupiter.api.Test", "org.junit.jupiter.api.RepeatedTest",
            "org.junit.jupiter.api.TestFactory", "org.junit.jupiter.api.TestTemplate", "org.junit.jupiter.params.ParameterizedTest", "org.junit.Test");

    public static List<Method> methods(String code) {
        CompilationUnit unit = JavaSourceParsing.parse(code); List<Method> methods = new ArrayList<>();
        var regions = new GeneratedTestRegions(unit);
        regions.requirePaired();
        String pkg = unit.getPackageDeclaration().map(p -> p.getNameAsString() + ".").orElse("");
        Map<String, String> imports = new HashMap<>();
        unit.getImports().stream().filter(i -> !i.isAsterisk() && !i.isStatic()).forEach(
                i -> imports.put(i.getName().getIdentifier(), i.getNameAsString()));
        unit.findAll(TypeDeclaration.class).forEach(type -> imports.remove(type.getNameAsString()));
        for (MethodDeclaration declaration : unit.findAll(MethodDeclaration.class)) {
            if (!isTest(unit, declaration)) continue;
            String owner = pkg + owner(declaration); int start = declaration.getBegin().orElseThrow().line;
            var signature = declaration.getSignature();
            String id = owner + "#" + signature.asString();
            String parameters = signature.getParameterTypes().stream()
                    .map(type -> erasedName(type, declaration, imports, new HashSet<>()))
                    .collect(java.util.stream.Collectors.joining(","));
            methods.add(new Method(id, owner, declaration.getNameAsString(), start,
                    declaration.getEnd().orElseThrow().line, regions.mayRemove(declaration), parameters));
        }
        return methods;
    }

    public static boolean isTest(CompilationUnit unit, MethodDeclaration method) {
        return method.getAnnotations().stream().anyMatch(a -> {
            String name = a.getNameAsString(); if (ANNOTATIONS.contains(name)) return true;
            if (name.contains(".") || unit.findAll(TypeDeclaration.class).stream().anyMatch(t -> name.equals(t.getNameAsString()))) return false;
            return unit.getImports().stream().anyMatch(i -> !i.isStatic() && (i.isAsterisk()
                    ? ANNOTATIONS.contains(i.getNameAsString() + "." + name)
                    : ANNOTATIONS.contains(i.getNameAsString()) && name.equals(i.getName().getIdentifier())));
        });
    }

    public static Method resolve(List<Method> methods, Set<String> retained, String testId) {
        int hash = testId.indexOf('#'); if (hash < 0) return null;
        String owner = testId.substring(0, hash).replace('$', '.');
        String name = testId.substring(hash + 1).split("[\\[(]", 2)[0];
        var candidates = methods.stream().filter(m -> retained.contains(m.id) && owner.equals(m.owner) && name.equals(m.name)).toList();
        String invocation = testId.substring(hash + 1);
        // Vintage also reports no-argument methods as "name" or "name[case label]".
        String parameters;
        if (invocation.startsWith("(", name.length())) {
            int close = invocation.indexOf(')', name.length() + 1);
            if (close < 0) return null;
            parameters = normalizedParameters(invocation.substring(name.length() + 1, close));
        } else {
            parameters = "";
        }
        var exact = candidates.stream().filter(m -> parametersMatch(m.runtimeParameters, parameters)).toList();
        return exact.size() == 1 ? exact.get(0) : null;
    }

    private static boolean parametersMatch(String declared, String observed) {
        if (declared.equals(observed)) return true;
        String[] expected = declared.split(",", -1), actual = observed.split(",", -1);
        if (expected.length != actual.length) return false;
        for (int i = 0; i < expected.length; i++) {
            // Plain/partially qualified names occur in legacy reports and in wildcard-imported source.
            if (!expected[i].equals(actual[i]) && !expected[i].endsWith("." + actual[i])
                    && !actual[i].endsWith("." + expected[i])) return false;
        }
        return true;
    }

    private static String erasedName(Type type, Node scope, Map<String, String> imports, Set<TypeParameter> seen) {
        if (type.isArrayType()) return erasedName(type.asArrayType().getComponentType(), scope, imports, seen) + "[]";
        if (!type.isClassOrInterfaceType()) return type.asString();
        var named = type.asClassOrInterfaceType();
        String name = named.getNameAsString();
        if (named.getScope().isEmpty()) {
            for (Node node = scope; node != null; node = node.getParentNode().orElse(null)) {
                if (!(node instanceof NodeWithTypeParameters<?> declaration)) continue;
                for (TypeParameter variable : declaration.getTypeParameters()) {
                    if (!name.equals(variable.getNameAsString())) continue;
                    if (variable.getTypeBound().isEmpty() || !seen.add(variable)) return "java.lang.Object";
                    return erasedName(variable.getTypeBound().get(0), node, imports, seen);
                }
            }
        }
        String qualified = named.getNameWithScope();
        int dot = qualified.indexOf('.');
        String first = dot < 0 ? qualified : qualified.substring(0, dot);
        return imports.getOrDefault(first, first) + qualified.substring(first.length());
    }

    private static String normalizedParameters(String parameters) {
        String erased = parameters;
        while (erased.contains("<")) {
            String next = erased.replaceAll("<[^<>]*>", "");
            if (next.equals(erased)) break;
            erased = next;
        }
        return java.util.Arrays.stream(erased.split(",", -1)).map(String::strip)
                .map(p -> p.replace('$', '.').replace("...", "[]"))
                .collect(java.util.stream.Collectors.joining(","));
    }

    public static String owner(Node node) {
        List<String> owners = new ArrayList<>(); Node parent = node.getParentNode().orElse(null);
        while (parent != null) {
            if (parent instanceof TypeDeclaration<?> type) owners.add(0, type.getNameAsString());
            parent = parent.getParentNode().orElse(null);
        }
        return String.join(".", owners);
    }

    public static boolean isRemovableMember(CompilationUnit unit, Node member) {
        var regions = new GeneratedTestRegions(unit);
        regions.requirePaired();
        return regions.mayRemove(member);
    }

}
