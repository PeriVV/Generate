package com.casc.unittestagent.parser;

import com.casc.unittestagent.model.CallContextModel;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.BodyDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 提取被测方法的一层调用链上下文。
 * 该提取器不依赖具体业务方法名，只按调用形态分类内部调用、静态调用、参数对象调用和链式调用。
 */
public class CallContextExtractor {
    public List<CallContextModel> extract(ClassOrInterfaceDeclaration classDeclaration, MethodDeclaration methodDeclaration) {
        List<CallContextModel> contexts = new ArrayList<>();
        if (classDeclaration == null || methodDeclaration == null) {
            return contexts;
        }

        var declaredMethods = declaredMethods(classDeclaration);
        Map<String, String> parameterTypes = parameterTypes(methodDeclaration);
        Map<String, String> fieldTypes = fieldTypes(classDeclaration);
        Map<String, ClassOrInterfaceDeclaration> availableTypes = availableTypes(classDeclaration);
        Set<String> seen = new LinkedHashSet<>();

        for (MethodCallExpr call : methodDeclaration.findAll(MethodCallExpr.class, c -> belongsToMethod(c, methodDeclaration))) {
            CallContextModel context = contextForCall(classDeclaration, methodDeclaration, call, declaredMethods,
                    parameterTypes, fieldTypes, availableTypes);
            if (context != null && seen.add(context.getKind() + "|" + context.getExpression())) {
                contexts.add(context);
            }
        }
        return contexts;
    }

    /** Lambdas keep the enclosing receiver. Members of local and anonymous classes have their own receiver. */
    static boolean belongsToMethod(MethodCallExpr call, MethodDeclaration method) {
        return call.findAncestor(BodyDeclaration.class).orElse(null) == method;
    }

    private CallContextModel contextForCall(ClassOrInterfaceDeclaration classDeclaration,
                                            MethodDeclaration currentMethod,
                                            MethodCallExpr call,
                                            Map<String, List<MethodDeclaration>> declaredMethods,
                                            Map<String, String> parameterTypes,
                                            Map<String, String> fieldTypes,
                                            Map<String, ClassOrInterfaceDeclaration> availableTypes) {
        Optional<Expression> scope = call.getScope();
        if (scope.isEmpty() || "this".equals(scope.get().toString())) {
            MethodDeclaration internal = uniqueInternalMethod(declaredMethods, call);
            return internal == null || internal == currentMethod ? null
                    : internalContext(classDeclaration, internal, call, declaredMethods);
        }

        String scopeText = scope.get().toString();
        if (scope.get() instanceof FieldAccessExpr field && field.getScope().isThisExpr()
                && field.getScope().asThisExpr().getTypeName().isEmpty()) {
            String name = field.getNameAsString();
            String type = fieldTypes.get(name);
            if (type == null) return null;
            return dependencyContext("FIELD_DEPENDENCY_CALL", name, type, call, availableTypes);
        }
        if (isClassName(scopeText)) {
            return simpleContext("STATIC_CALL", scopeText, call.getNameAsString(), call.toString(), "", "", "", "");
        }

        String root = rootReceiver(scopeText);
        if (parameterTypes.containsKey(root)) {
            String kind = scopeText.contains(".") ? "PARAMETER_CHAIN_CALL" : "PARAMETER_OBJECT_CALL";
            String type = parameterTypes.get(root);
            return dependencyContext(kind, root, type, call, availableTypes);
        }
        if (fieldTypes.containsKey(root)) {
            String type = fieldTypes.get(root);
            String kind = scopeText.contains(".") ? "FIELD_CHAIN_CALL" : "FIELD_DEPENDENCY_CALL";
            return dependencyContext(kind, root, type, call, availableTypes);
        }
        return null;
    }

    private CallContextModel internalContext(ClassOrInterfaceDeclaration classDeclaration, MethodDeclaration method,
                                             MethodCallExpr call, Map<String, List<MethodDeclaration>> declaredMethods) {
        CallContextModel context = simpleContext("INTERNAL_METHOD_CALL",
                classDeclaration.getNameAsString(),
                method.getNameAsString(),
                call.toString(),
                method.getType().toString(),
                signature(method),
                method.getBody().map(Object::toString).orElse(""),
                parameterUsageSummary(method));
        context.setNestedCalls(nestedCallSummaries(declaredMethods, method));
        return context;
    }

    private List<String> nestedCallSummaries(Map<String, List<MethodDeclaration>> declaredMethods, MethodDeclaration method) {
        List<String> summaries = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (MethodCallExpr nestedCall : method.findAll(MethodCallExpr.class, c -> belongsToMethod(c, method))) {
            String name = nestedCall.getNameAsString();
            MethodDeclaration nestedMethod = uniqueInternalMethod(declaredMethods, nestedCall);
            if (nestedMethod != null && nestedMethod != method && seen.add(signature(nestedMethod))) {
                summaries.add(signature(nestedMethod) + "; parameterUsage=" + parameterUsageSummary(nestedMethod));
                continue;
            }
            if (nestedCall.getScope().isPresent()) {
                String scope = nestedCall.getScope().get().toString();
                if (isClassName(scope) && seen.add(scope + "." + name)) {
                    summaries.add(scope + "." + name + "(...)");
                }
            }
        }
        return summaries;
    }

    private CallContextModel simpleContext(String kind,
                                           String owner,
                                           String methodName,
                                           String expression,
                                           String returnType,
                                           String signature,
                                           String sourceCode,
                                           String parameterUsageSummary) {
        CallContextModel context = new CallContextModel();
        context.setKind(kind);
        context.setOwner(owner);
        context.setMethodName(methodName);
        context.setExpression(expression);
        context.setReturnType(returnType);
        context.setSignature(signature);
        context.setSourceCode(sourceCode);
        context.setParameterUsageSummary(parameterUsageSummary);
        return context;
    }

    private Map<String, List<MethodDeclaration>> declaredMethods(ClassOrInterfaceDeclaration classDeclaration) {
        Map<String, List<MethodDeclaration>> methods = new LinkedHashMap<>();
        for (MethodDeclaration method : classDeclaration.getMethods()) {
            methods.computeIfAbsent(method.getNameAsString(), ignored -> new ArrayList<>()).add(method);
        }
        return methods;
    }

    private MethodDeclaration uniqueInternalMethod(Map<String, List<MethodDeclaration>> declared, MethodCallExpr call) {
        if (call.getScope().isPresent() && !"this".equals(call.getScope().get().toString())) return null;
        MethodDeclaration match = null;
        for (var method : declared.getOrDefault(call.getNameAsString(), List.of())) {
            if (!matchesArity(method, call.getArguments().size())) continue;
            if (match != null) return null;
            match = method;
        }
        return match;
    }

    static boolean matchesArity(MethodDeclaration method, int count) {
        int size = method.getParameters().size();
        return size == count || size > 0 && method.getParameter(size - 1).isVarArgs() && count >= size - 1;
    }

    private Map<String, String> parameterTypes(MethodDeclaration methodDeclaration) {
        Map<String, String> parameters = new LinkedHashMap<>();
        for (Parameter parameter : methodDeclaration.getParameters()) {
            parameters.put(parameter.getNameAsString(), parameter.getType().toString());
        }
        return parameters;
    }

    private Map<String, String> fieldTypes(ClassOrInterfaceDeclaration classDeclaration) {
        Map<String, String> fields = new LinkedHashMap<>();
        for (FieldDeclaration field : classDeclaration.getFields()) {
            field.getVariables().forEach(variable -> fields.put(variable.getNameAsString(), variable.getType().toString()));
        }
        return fields;
    }

    private Map<String, ClassOrInterfaceDeclaration> availableTypes(ClassOrInterfaceDeclaration classDeclaration) {
        Map<String, ClassOrInterfaceDeclaration> types = new LinkedHashMap<>();
        classDeclaration.findCompilationUnit().ifPresent(unit -> unit.findAll(ClassOrInterfaceDeclaration.class)
                .forEach(type -> types.put(type.getNameAsString(), type)));
        return types;
    }

    /** 在当前编译单元可见类型中按方法名和参数个数解析返回类型；无法证明时保持空值。 */
    private CallContextModel dependencyContext(String kind, String receiver, String ownerType,
                                               MethodCallExpr call,
                                               Map<String, ClassOrInterfaceDeclaration> availableTypes) {
        String simple = ownerType == null ? "" : ownerType.replaceAll("<.*>", "");
        int dot = simple.lastIndexOf('.');
        if (dot >= 0) simple = simple.substring(dot + 1);
        ClassOrInterfaceDeclaration declaration = availableTypes.get(simple);
        String result = "";
        String owner = receiver + ":" + ownerType;
        List<String> declaredThrows = List.of();
        if (declaration != null && !kind.endsWith("_CHAIN_CALL")) {
            var matches = declaration.getMethodsByName(call.getNameAsString()).stream()
                    .filter(m -> matchesArity(m, call.getArguments().size())).toList();
            var returns = matches.stream().map(m -> m.getType().toString()).distinct().limit(2).toList();
            if (returns.size() == 1) result = returns.get(0);
            if (matches.size() == 1) declaredThrows = matches.get(0).getThrownExceptions().stream()
                    .map(t -> t.asString()).toList();
            // Java allows static methods to be called through an instance. Mockito cannot
            // intercept those calls through an instance mock.
            if (!matches.isEmpty() && matches.stream().allMatch(MethodDeclaration::isStatic)) {
                kind = "STATIC_CALL";
                owner = ownerType;
            } else if (!matches.isEmpty() && (declaration.isFinal() || matches.stream()
                    .anyMatch(m -> m.isStatic() || m.isFinal() || m.isPrivate()))) {
                // Equal return types do not establish which overload Java binds. A static,
                // private or final implementation cannot safely be verified on a subclass mock.
                kind = "UNMOCKABLE_CALL";
                result = "";
            }
        }
        var context = simpleContext(kind, owner, call.getNameAsString(), call.toString(), result, "", "", "");
        context.setDeclaredThrows(declaredThrows);
        return context;
    }

    private String signature(MethodDeclaration method) {
        List<String> parameters = new ArrayList<>();
        for (Parameter parameter : method.getParameters()) {
            parameters.add(parameter.getType() + " " + parameter.getNameAsString());
        }
        return method.getType() + " " + method.getNameAsString() + "(" + String.join(", ", parameters) + ")";
    }

    private String parameterUsageSummary(MethodDeclaration method) {
        List<String> usages = new ArrayList<>();
        for (Parameter parameter : method.getParameters()) {
            String name = parameter.getNameAsString();
            Set<String> calls = new LinkedHashSet<>();
            for (MethodCallExpr call : method.findAll(MethodCallExpr.class)) {
                if (call.getScope().isPresent()) {
                    String scope = call.getScope().get().toString();
                    if (name.equals(rootReceiver(scope))) {
                        calls.add(scope + "." + call.getNameAsString() + "(...)");
                    }
                }
            }
            if (!calls.isEmpty()) {
                usages.add(name + " -> " + String.join(", ", calls));
            }
        }
        return usages.isEmpty() ? "未发现参数对象方法读取" : String.join("; ", usages);
    }

    private String rootReceiver(String scopeText) {
        int dot = scopeText.indexOf('.');
        return dot < 0 ? scopeText : scopeText.substring(0, dot);
    }

    private boolean isClassName(String text) {
        return text != null && !text.isBlank() && Character.isUpperCase(text.charAt(0));
    }
}
