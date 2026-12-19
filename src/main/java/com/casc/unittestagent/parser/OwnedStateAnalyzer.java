package com.casc.unittestagent.parser;

import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import java.util.*;

/** Self-created containers without a public/injected replacement path are ordinary SUT state. */
public final class OwnedStateAnalyzer {
    private OwnedStateAnalyzer() { }
    public static boolean internallyOwned(ClassOrInterfaceDeclaration owner, FieldDeclaration field, VariableDeclarator variable) {
        if (field.getAnnotations().stream().anyMatch(a -> Set.of("Autowired", "Resource", "Inject").contains(a.getName().getIdentifier()))) return false;
        String name = variable.getNameAsString();
        if (owner.getConstructors().stream().flatMap(c -> c.findAll(AssignExpr.class).stream())
                .anyMatch(a -> a.getTarget().toString().equals(name) || a.getTarget().toString().equals("this." + name))) return false;
        boolean setters = owner.getAnnotations().stream().anyMatch(a -> Set.of("Data", "Setter").contains(a.getName().getIdentifier()))
                || field.getAnnotations().stream().anyMatch(a -> a.getName().getIdentifier().equals("Setter"))
                || owner.getMethods().stream().filter(m -> m.isPublic() || m.isProtected()).anyMatch(m -> m.findAll(AssignExpr.class).stream()
                .anyMatch(a -> (a.getTarget().toString().equals(name) || a.getTarget().toString().equals("this." + name))
                        && m.getParameters().stream().anyMatch(p -> a.getValue().toString().equals(p.getNameAsString()))));
        if (variable.getInitializer().isEmpty() || variable.getInitializer().get().isNullLiteralExpr())
            return field.isPrivate() && !field.isFinal() && !setters && !initializationMethods(owner, name).isEmpty();
        if (field.isFinal()) return true;
        if (!field.isPrivate() || !variable.getInitializer().get().isObjectCreationExpr()) return false;
        String raw = variable.getTypeAsString().replaceAll("<.*>", ""); String simple = raw.substring(raw.lastIndexOf('.') + 1);
        if (!Set.of("Map", "List", "Set", "Collection", "Queue", "Deque", "ConcurrentMap", "SortedMap", "SortedSet", "NavigableMap", "NavigableSet",
                "HashMap", "LinkedHashMap", "ConcurrentHashMap", "TreeMap", "EnumMap", "IdentityHashMap", "WeakHashMap", "Hashtable",
                "ArrayList", "LinkedList", "CopyOnWriteArrayList", "HashSet", "LinkedHashSet", "TreeSet", "CopyOnWriteArraySet",
                "ArrayDeque", "PriorityQueue", "ConcurrentLinkedQueue", "ConcurrentLinkedDeque").contains(simple)) return false;
        boolean jdkContainer = raw.startsWith("java.util.") || owner.findCompilationUnit().orElseThrow().getImports().stream().anyMatch(i -> !i.isStatic()
                && (i.isAsterisk() && Set.of("java.util", "java.util.concurrent").contains(i.getNameAsString())
                || i.getNameAsString().equals("java.util." + simple) || i.getNameAsString().equals("java.util.concurrent." + simple)));
        if (!jdkContainer) return false;
        return !setters;
    }
    public static List<MethodDeclaration> initializationMethods(ClassOrInterfaceDeclaration owner, String field) {
        return owner.getMethods().stream().filter(m -> m.isPublic() && !m.isStatic() && m.getParameters().isEmpty())
                .filter(m -> m.getNameAsString().equals("afterPropertiesSet") || m.getAnnotations().stream().anyMatch(a -> a.getName().getIdentifier().equals("PostConstruct")))
                .filter(m -> writes(owner, m, field, new HashSet<>(), 0)).toList();
    }
    private static boolean writes(ClassOrInterfaceDeclaration owner, MethodDeclaration method, String field, Set<MethodDeclaration> seen, int depth) {
        if (depth > 3 || !seen.add(method) || method.findAll(VariableDeclarator.class).stream().anyMatch(v -> v.getNameAsString().equals(field))) return false;
        if (method.findAll(AssignExpr.class).stream().anyMatch(a -> a.getTarget().toString().equals(field) || a.getTarget().toString().equals("this." + field))) return true;
        for (MethodCallExpr call : method.findAll(MethodCallExpr.class)) {
            if (call.getScope().isPresent() && !call.getScope().get().isThisExpr()) continue;
            for (var helper : owner.getMethodsByName(call.getNameAsString()))
                if (helper.getParameters().size() == call.getArguments().size() && writes(owner, helper, field, seen, depth + 1)) return true;
        }
        return false;
    }
}
