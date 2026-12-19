package com.casc.unittestagent.parser;

import com.casc.unittestagent.model.ClassModel;
import com.casc.unittestagent.model.DependencyModel;
import com.casc.unittestagent.model.MethodModel;
import com.casc.unittestagent.model.MethodModel.ConstructorBinding;
import com.casc.unittestagent.model.ParameterModel;
import com.casc.unittestagent.model.SkippedMethodModel;
import com.casc.unittestagent.util.CodeFingerprint;
import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.Position;
import com.github.javaparser.Range;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.ImportDeclaration;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.ThrowStmt;
import com.github.javaparser.ast.type.ReferenceType;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * 将当前 Java 源码解析为单元测试生成所需的方法模型。
 * 该类聚合约束解析、依赖解析和参数解析，是 IDE 动作进入生成管线后的第一步。
 * 它与同包内的模型、生成器或 UI 组件协作，但自身只保留当前层级需要承担的职责。
 */
public class JavaSourceAnalyzer {
    private static final Set<String> VALUE_TYPES = Set.of("String", "CharSequence", "Object", "Class",
            "Integer", "Long", "Double", "Float", "Byte", "Short", "Boolean", "Character");
    /** 匹配类型文本里的裸标识符（前面不是点、字母数字、下划线或 $），用于嵌套类型限定改写。 */
    private static final Pattern NESTED_NAME_PATTERN = Pattern.compile("(?<![.\\w$])([A-Za-z_$][\\w$]*)");
    /** 约束提取器，负责识别 if 条件中的参数限制。 */
    private final ConstraintExtractor constraintExtractor = new ConstraintExtractor();
    /** 依赖提取器，负责识别字段依赖和调用方法。 */
    private final DependencyExtractor dependencyExtractor = new DependencyExtractor();
    /** 调用点提取器，负责识别当前类内对被测方法的调用。 */
    private final MethodUsageExtractor methodUsageExtractor = new MethodUsageExtractor();
    /** 调用链上下文提取器，负责识别被测方法内部调用形态。 */
    private final CallContextExtractor callContextExtractor = new CallContextExtractor();
    /** JavaParser 实例，显式使用 Java 17 语言级别以兼容 switch expression、record、yield 和 var。 */
    private final JavaParser javaParser;

    /**
     * 创建源码分析器并配置 JavaParser 语言级别。
     * 这里不用 StaticJavaParser 的全局状态，避免插件中其他调用方覆盖配置后影响当前解析结果。
     */
    public JavaSourceAnalyzer() {
        ParserConfiguration configuration = new ParserConfiguration();
        configuration.setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_17);
        this.javaParser = new JavaParser(configuration);
    }

    /**
     * 解析源码并构建单元测试生成所需的方法模型。
     * 会优先选择光标所在方法；无法定位时退回到第一个 public 方法或第一个方法。
     *
     * @param sourceText 当前 Java 源码文本
     * @param preferredMethodName 用户光标所在方法名，非空时优先分析该方法
     * @return 结构化的方法模型
     * @throws IllegalStateException 当源码中找不到类或可分析方法时抛出
     */
    public MethodModel analyze(String sourceText, String preferredMethodName) {
        return analyze(sourceText, preferredMethodName, -1);
    }

    /**
     * 按光标所在源码行精确选择方法，避免内部类或重载方法仅凭名称匹配到错误声明。
     */
    public MethodModel analyze(String sourceText, String preferredMethodName, int preferredSourceLine) {
        return analyze(sourceText, preferredMethodName, preferredSourceLine, -1);
    }

    @SuppressWarnings("unchecked")
    public MethodModel analyze(String sourceText, String preferredMethodName, int preferredSourceLine, int sourceColumn) {
        CompilationUnit compilationUnit = parse(sourceText);
        MethodDeclaration methodDeclaration = findMethod(compilationUnit, preferredMethodName, preferredSourceLine, sourceColumn);
        if (methodDeclaration == null) {
            throw new IllegalStateException("当前 Java 文件中未找到可分析的方法。");
        }
        Optional<ClassOrInterfaceDeclaration> classDeclaration =
                methodDeclaration.findAncestor(ClassOrInterfaceDeclaration.class);
        if (classDeclaration.isEmpty()) {
            throw new IllegalStateException("当前 Java 文件中未找到类。");
        }

        var model = toMethodModel(compilationUnit, classDeclaration.get(), methodDeclaration,
                constructorBindings(classDeclaration.get()));
        model.setAnalyzedSourceHash(CodeFingerprint.sha256(sourceText));
        return model;
    }

    private CompilationUnit parse(String sourceText) {
        ParseResult<CompilationUnit> result = javaParser.parse(sourceText);
        if (!result.isSuccessful() || result.getResult().isEmpty()) {
            throw new IllegalStateException(parseFailureMessage(result));
        }
        return result.getResult().get();
    }

    /** 批量选择时只枚举声明，逐项交给收集器，以便达到上限或取消时立即停止。 */
    public void scanTargets(String sourceText, Consumer<String> onTarget, Consumer<String> onSkipped,
                            Runnable checkCancelled) {
        CompilationUnit unit = parse(sourceText);
        boolean foundClass = false;
        for (var type : unit.getTypes()) {
            checkCancelled.run();
            if (!(type instanceof ClassOrInterfaceDeclaration owner)) continue;
            foundClass = true;
            String name = owner.getNameAsString();
            if (owner.isInterface() || owner.isAbstract()) {
                onSkipped.accept("#" + name + "：接口或抽象类需要先指定具体实现。");
                continue;
            }
            String qualified = qualifiedName(unit, owner);
            Set<String> fields = classFieldNames(owner);
            if (owner.getMethods().isEmpty()) onSkipped.accept("#" + name + "：没有声明方法。");
            for (MethodDeclaration method : owner.getMethods()) {
                checkCancelled.run();
                String reason = skipReason(method, fields);
                if (reason != null) onSkipped.accept("#" + name + "." + displaySignature(method) + "：" + reason);
                else onTarget.accept(methodId(qualified, method));
            }
        }
        if (!foundClass) onSkipped.accept("：当前批量范围仅支持顶层普通类。");
    }

    /** 严格匹配批量选择时的类名和擦除签名，只为命中的声明提取依赖、约束和调用关系。 */
    public MethodModel analyzeTargetMethod(String sourceText, String targetId) {
        if (targetId == null || !targetId.contains("#")) throw new IllegalArgumentException("缺少精确方法标识。");
        String expectedOwner = targetId.substring(0, targetId.indexOf('#'));
        CompilationUnit unit = parse(sourceText);
        for (var type : unit.getTypes()) {
            if (!(type instanceof ClassOrInterfaceDeclaration owner) || owner.isInterface() || owner.isAbstract()
                    || !expectedOwner.equals(qualifiedName(unit, owner))) continue;
            for (MethodDeclaration method : owner.getMethods()) {
                if (!targetId.equals(methodId(expectedOwner, method))) continue;
                if (skipReason(method, classFieldNames(owner)) != null) break;
                MethodModel model = toMethodModel(unit, owner, method, constructorBindings(owner));
                model.setAnalyzedSourceHash(CodeFingerprint.sha256(sourceText));
                return model;
            }
        }
        throw new IllegalStateException("方法已变更或不在批量生成范围内：" + targetId);
    }

    private String qualifiedName(CompilationUnit unit, ClassOrInterfaceDeclaration owner) {
        return unit.getPackageDeclaration().map(pkg -> pkg.getNameAsString() + ".").orElse("")
                + owner.getNameAsString();
    }

    private String methodId(String owner, MethodDeclaration method) {
        return owner + "#" + method.getNameAsString() + "(" + erasedParameterTypes(method) + ")";
    }

    /**
     * 一次解析当前顶层具体类，并为所有符合范围的方法构建 MethodModel。
     */
    public ClassModel analyzeClass(String sourceText, String preferredClassName, int preferredSourceLine) {
        CompilationUnit compilationUnit = parse(sourceText);
        ClassOrInterfaceDeclaration classDeclaration = findTopLevelClass(
                compilationUnit, preferredClassName, preferredSourceLine);
        if (classDeclaration == null) {
            if (compilationUnit.findFirst(com.github.javaparser.ast.body.RecordDeclaration.class,
                    declaration -> declaration.isTopLevelType()).isPresent()) {
                throw new IllegalStateException("整类生成首期不支持 record。");
            }
            if (compilationUnit.findFirst(com.github.javaparser.ast.body.EnumDeclaration.class,
                    declaration -> declaration.isTopLevelType()).isPresent()) {
                throw new IllegalStateException("整类生成首期不支持 enum。");
            }
            if (compilationUnit.findFirst(com.github.javaparser.ast.body.AnnotationDeclaration.class,
                    declaration -> declaration.isTopLevelType()).isPresent()) {
                throw new IllegalStateException("整类生成首期不支持注解类型。");
            }
            throw new IllegalStateException("当前 Java 文件中未找到可生成测试的顶层类。");
        }
        if (classDeclaration.isInterface()) {
            throw new IllegalStateException("整类生成首期不支持接口。");
        }
        if (classDeclaration.isAbstract()) {
            throw new IllegalStateException("整类生成首期不支持抽象类。");
        }

        ClassModel classModel = new ClassModel();
        String packageName = compilationUnit.getPackageDeclaration()
                .map(declaration -> declaration.getName().asString()).orElse("");
        classModel.setPackageName(packageName);
        classModel.setClassName(classDeclaration.getNameAsString());
        classModel.setQualifiedName(qualifiedName(compilationUnit, classDeclaration));
        classModel.setImports(extractImports(compilationUnit));
        classDeclaration.getRange().ifPresent(range -> {
            classModel.setSourceStartLine(range.begin.line);
            classModel.setSourceEndLine(range.end.line);
        });
        List<String> fields = new ArrayList<>();
        classDeclaration.getFields().forEach(field -> field.getVariables().forEach(variable ->
                fields.add(variable.getType() + " " + variable.getNameAsString())));
        classModel.setClassFields(fields);

        List<MethodModel> methods = new ArrayList<>();
        List<SkippedMethodModel> skipped = new ArrayList<>();
        Set<String> fieldNames = classFieldNames(classDeclaration);
        var bindings = constructorBindings(classDeclaration);
        String sourceHash = CodeFingerprint.sha256(sourceText);
        for (MethodDeclaration method : classDeclaration.getMethods()) {
            String reason = skipReason(method, fieldNames);
            if (reason != null) {
                skipped.add(new SkippedMethodModel(displaySignature(method), reason));
                continue;
            }
            var model = toMethodModel(compilationUnit, classDeclaration, method, bindings);
            model.setAnalyzedSourceHash(sourceHash);
            methods.add(model);
        }
        classModel.setMethods(methods);
        classModel.setSkippedMethods(skipped);
        if (methods.isEmpty()) {
            throw new IllegalStateException("当前类中没有符合整类生成范围的方法。");
        }
        return classModel;
    }

    /** Only direct, one-to-one assignments establish which field belongs in each constructor slot. */
    private List<ConstructorBinding> constructorBindings(ClassOrInterfaceDeclaration owner) {
        if (!owner.isTopLevelType() || owner.isAbstract() || owner.isInterface()
                || !owner.getTypeParameters().isEmpty()) return List.of();
        var constructors = owner.getConstructors().stream().filter(c -> !c.isPrivate()).toList();
        if (constructors.size() != 1) return List.of();
        var ctor = constructors.get(0);
        if (ctor.getParameters().size() < 2 || !ctor.getThrownExceptions().isEmpty()
                || !ctor.getTypeParameters().isEmpty() || ctor.getParameters().stream().anyMatch(Parameter::isVarArgs))
            return List.of();
        var fields = new LinkedHashMap<String, VariableDeclarator>();
        owner.getFields().stream().filter(field -> !field.isStatic()).forEach(field ->
                field.getVariables().forEach(variable -> fields.put(variable.getNameAsString(), variable)));
        var parameters = new LinkedHashMap<String, Parameter>();
        ctor.getParameters().forEach(parameter -> parameters.put(parameter.getNameAsString(), parameter));
        var byParameter = new LinkedHashMap<String, ConstructorBinding>();
        for (Statement statement : ctor.getBody().getStatements()) {
            if (!(statement instanceof ExpressionStmt expression)
                    || !(expression.getExpression() instanceof AssignExpr assignment)
                    || assignment.getOperator() != AssignExpr.Operator.ASSIGN
                    || !(assignment.getValue() instanceof NameExpr source)) return List.of();
            String name;
            if (assignment.getTarget() instanceof FieldAccessExpr target && target.getScope().isThisExpr()
                    && target.getScope().asThisExpr().getTypeName().isEmpty()) name = target.getNameAsString();
            else if (assignment.getTarget() instanceof NameExpr target && !parameters.containsKey(target.getNameAsString()))
                name = target.getNameAsString();
            else return List.of();
            var field = fields.remove(name);
            var parameter = parameters.get(source.getNameAsString());
            if (field == null || parameter == null || !field.getType().asString().equals(parameter.getType().asString()))
                return List.of();
            var binding = new ConstructorBinding(name, field.getType().toString());
            if (byParameter.put(source.getNameAsString(), binding) != null) return List.of();
        }
        if (byParameter.size() != ctor.getParameters().size()) return List.of();
        return parameters.keySet().stream().map(byParameter::get).toList();
    }

    /** Keep required peers visible when the method calls just one collaborator of a repeated type. */
    private void includeConstructorPeers(MethodModel model) {
        var slots = model.getConstructorBindings();
        var dependencies = model.getDependencies();
        if (slots.isEmpty() || dependencies.isEmpty()) return;
        var byName = new LinkedHashMap<String, DependencyModel>();
        dependencies.forEach(d -> byName.put(d.getFieldName(), d));
        var peers = new HashSet<String>();
        for (var slot : slots) {
            var dependency = byName.get(slot.fieldName());
            if (dependency == null || dependency.isMethodParameter() || dependency.isInternallyOwned()
                    || dependency.getCalledMethods().isEmpty() || !slot.type().equals(dependency.getFieldType())) continue;
            String raw = eraseType(slot.type());
            if (!raw.startsWith("java.lang.") && !VALUE_TYPES.contains(raw)) peers.add(raw);
        }
        if (peers.isEmpty()) return;
        var reserved = new HashSet<>(byName.keySet());
        model.getParameters().forEach(p -> reserved.add(p.getName()));
        for (var slot : slots) {
            if (reserved.contains(slot.fieldName()) || !peers.contains(eraseType(slot.type()))) continue;
            var dependency = new DependencyModel();
            dependency.setFieldName(slot.fieldName());
            dependency.setFieldType(slot.type());
            dependency.setDependencyType("UNKNOWN");
            dependencies.add(dependency);
        }
    }

    private MethodModel toMethodModel(CompilationUnit compilationUnit,
                                      ClassOrInterfaceDeclaration classDeclaration,
                                      MethodDeclaration methodDeclaration, List<ConstructorBinding> bindings) {
        MethodModel model = new MethodModel();
        model.setLanguage("Java");
        model.setPackageName(compilationUnit.getPackageDeclaration().map(declaration -> declaration.getName().asString()).orElse(""));
        model.setClassName(classDeclaration.getNameAsString());
        model.setMethodName(methodDeclaration.getNameAsString());
        methodDeclaration.getName().getBegin().ifPresent(position -> model.setNamePosition(position.line, position.column));
        model.setReturnType(methodDeclaration.getType().toString());
        model.setAccessModifier(accessModifier(methodDeclaration));
        model.setProtectedMethod(methodDeclaration.isProtected());
        model.setStaticMethod(methodDeclaration.isStatic());
        model.setOwnerInterface(classDeclaration.isInterface());
        model.setOwnerAbstract(classDeclaration.isAbstract());
        model.setSignature(displaySignature(methodDeclaration));
        model.setMethodId(methodId(qualifiedName(compilationUnit, classDeclaration), methodDeclaration));
        model.setImports(extractImports(compilationUnit));
        model.setSourceTypeNames(compilationUnit.getTypes().stream().map(t -> t.getNameAsString()).toList());
        model.setTypeVariables(java.util.stream.Stream.concat(classDeclaration.getTypeParameters().stream(),
                methodDeclaration.getTypeParameters().stream()).map(t -> t.getNameAsString()).distinct().toList());
        model.setThrownExceptions(extractThrownExceptions(methodDeclaration));
        model.setMethodBodyText(methodDeclaration.getBody().map(Object::toString).orElse(""));
        methodDeclaration.getRange().ifPresent(range -> {
            model.setSourceStartLine(range.begin.line);
            model.setSourceEndLine(range.end.line);
        });
        model.setDeclaredMethodNames(extractDeclaredMethodNames(classDeclaration));
        model.setParameters(extractParameters(methodDeclaration));
        model.setConstraints(constraintExtractor.extract(methodDeclaration));
        model.setBranches(constraintExtractor.extractBranches(methodDeclaration));
        model.setDependencies(dependencyExtractor.extract(classDeclaration, methodDeclaration));
        if (!model.isStaticMethod() && methodDeclaration.getParentNode().orElse(null) == classDeclaration)
            model.setConstructorBindings(bindings);
        model.setUsages(methodUsageExtractor.extract(classDeclaration, methodDeclaration));
        model.setCallContexts(callContextExtractor.extract(classDeclaration, methodDeclaration));
        qualifyNestedTypes(model, classDeclaration);
        CursorInputAnalyzer.collect(model, classDeclaration, methodDeclaration);
        model.setValidationRules(SpringValidationAnalyzer.analyze(model, classDeclaration, methodDeclaration));
        includeConstructorPeers(model);
        return model;
    }

    /**
     * 把嵌套类型改写为“顶层类.嵌套类”限定形式。
     * 生成的测试类与被测类同包但不同文件，嵌套类型的裸简单名（如 TypeParser 内的
     * MyTokenizer）在测试类里不可见，new/mock/参数声明都无法编译；改写为限定名后可见。
     */
    private void qualifyNestedTypes(MethodModel model, ClassOrInterfaceDeclaration owner) {
        Map<String, String> nestedPaths = new LinkedHashMap<>();
        ClassOrInterfaceDeclaration outermost = owner;
        while (outermost.findAncestor(ClassOrInterfaceDeclaration.class).isPresent()) {
            outermost = outermost.findAncestor(ClassOrInterfaceDeclaration.class).get();
        }
        collectNestedTypePaths(outermost, outermost.getNameAsString(), nestedPaths);
        if (nestedPaths.isEmpty()) {
            return;
        }
        model.setMemberClasses(owner.getMembers().stream().filter(member -> member.isClassOrInterfaceDeclaration())
                .map(member -> member.asClassOrInterfaceDeclaration())
                .map(member -> new MethodModel.MemberClass(member.getNameAsString(), member.isPrivate())).toList());
        model.setReturnType(qualifyNestedName(model.getReturnType(), nestedPaths));
        for (ParameterModel parameter : model.getParameters()) {
            parameter.setType(qualifyNestedName(parameter.getType(), nestedPaths));
        }
        for (DependencyModel dependency : model.getDependencies()) {
            dependency.setFieldType(qualifyNestedName(dependency.getFieldType(), nestedPaths));
        }
        model.setConstructorBindings(model.getConstructorBindings().stream().map(binding ->
                new ConstructorBinding(binding.fieldName(), qualifyNestedName(binding.type(), nestedPaths))).toList());
    }

    /** 递归收集嵌套类型“简单名 → 顶层类.….嵌套名”路径；同名嵌套以外层第一个为准。 */
    private void collectNestedTypePaths(com.github.javaparser.ast.body.TypeDeclaration<?> owner,
                                        String prefix,
                                        Map<String, String> paths) {
        for (com.github.javaparser.ast.Node member : owner.getMembers()) {
            if (!(member instanceof com.github.javaparser.ast.body.TypeDeclaration<?> nested)) {
                continue;
            }
            String path = prefix + "." + nested.getNameAsString();
            paths.putIfAbsent(nested.getNameAsString(), path);
            collectNestedTypePaths(nested, path, paths);
        }
    }

    /** 把类型文本中的嵌套类型裸名替换为限定路径；已限定（带 .）或其他标识符保持不变。 */
    private String qualifyNestedName(String type, Map<String, String> paths) {
        if (type == null || type.isBlank()) {
            return type;
        }
        java.util.regex.Matcher matcher = NESTED_NAME_PATTERN.matcher(type);
        StringBuilder builder = new StringBuilder();
        while (matcher.find()) {
            String token = matcher.group(1);
            String path = paths.get(token);
            matcher.appendReplacement(builder, java.util.regex.Matcher.quoteReplacement(path == null ? token : path));
        }
        matcher.appendTail(builder);
        return builder.toString();
    }

    private ClassOrInterfaceDeclaration findTopLevelClass(CompilationUnit compilationUnit,
                                                           String preferredClassName,
                                                           int preferredSourceLine) {
        List<ClassOrInterfaceDeclaration> classes = compilationUnit.getTypes().stream()
                .filter(type -> type.isClassOrInterfaceDeclaration())
                .map(type -> type.asClassOrInterfaceDeclaration()).toList();
        // PSI 可以识别同一物理行中的多个顶层类，行号本身无法区分它们。
        if (preferredClassName != null && !preferredClassName.isBlank()) {
            return classes.stream().filter(type -> preferredClassName.equals(type.getNameAsString()))
                    .findFirst().orElse(null);
        }
        if (preferredSourceLine > 0) {
            Optional<ClassOrInterfaceDeclaration> byLine = classes.stream()
                    .filter(declaration -> declaration.getRange().map(range ->
                            range.begin.line <= preferredSourceLine && preferredSourceLine <= range.end.line).orElse(false))
                    .findFirst();
            if (byLine.isPresent()) return byLine.get();
        }
        return classes.isEmpty() ? null : classes.get(0);
    }

    private String skipReason(MethodDeclaration method, Set<String> fieldNames) {
        if (method.isPrivate()) return "private 方法不在首期整类范围内";
        if (method.isAbstract()) return "abstract 方法无可执行方法体";
        if (method.isNative()) return "native 方法无可执行方法体";
        if (method.getBody().isEmpty()) return "方法无可执行方法体";
        if (isObjectOverride(method)) return "Object 基础方法默认跳过";
        if (isSimpleGetter(method, fieldNames)) return "简单 getter 默认跳过";
        if (isSimpleSetter(method, fieldNames)) return "简单 setter 默认跳过";
        return null;
    }

    private boolean isObjectOverride(MethodDeclaration method) {
        if (("toString".equals(method.getNameAsString()) || "hashCode".equals(method.getNameAsString()))
                && method.getParameters().isEmpty()) return true;
        return "equals".equals(method.getNameAsString()) && method.getParameters().size() == 1
                && "Object".equals(method.getParameter(0).getType().asString());
    }

    private boolean isSimpleGetter(MethodDeclaration method, Set<String> fieldNames) {
        if (!method.getParameters().isEmpty() || method.getType().isVoidType()) return false;
        List<Statement> statements = method.getBody().orElseThrow().getStatements();
        if (statements.size() != 1 || !statements.get(0).isReturnStmt()) return false;
        ReturnStmt returnStmt = statements.get(0).asReturnStmt();
        if (returnStmt.getExpression().isEmpty()) return false;
        return fieldName(returnStmt.getExpression().get()).map(fieldNames::contains).orElse(false);
    }

    private boolean isSimpleSetter(MethodDeclaration method, Set<String> fieldNames) {
        if (!method.getType().isVoidType() || method.getParameters().size() != 1) return false;
        List<Statement> statements = method.getBody().orElseThrow().getStatements();
        if (statements.size() != 1 || !statements.get(0).isExpressionStmt()) return false;
        Expression expression = statements.get(0).asExpressionStmt().getExpression();
        if (!expression.isAssignExpr()) return false;
        AssignExpr assign = expression.asAssignExpr();
        if (assign.getOperator() != AssignExpr.Operator.ASSIGN) return false;
        Optional<String> target = fieldName(assign.getTarget());
        return target.map(fieldNames::contains).orElse(false)
                && assign.getValue().isNameExpr()
                && method.getParameter(0).getNameAsString().equals(assign.getValue().asNameExpr().getNameAsString());
    }

    private Optional<String> fieldName(Expression expression) {
        if (expression instanceof NameExpr) return Optional.of(((NameExpr) expression).getNameAsString());
        if (expression instanceof FieldAccessExpr) {
            FieldAccessExpr field = (FieldAccessExpr) expression;
            if (field.getScope().isThisExpr()) return Optional.of(field.getNameAsString());
        }
        return Optional.empty();
    }

    private Set<String> classFieldNames(ClassOrInterfaceDeclaration declaration) {
        Set<String> names = new HashSet<>();
        declaration.getFields().forEach(field -> field.getVariables().forEach(variable -> names.add(variable.getNameAsString())));
        return names;
    }

    private String displaySignature(MethodDeclaration method) {
        List<String> parameters = new ArrayList<>();
        for (Parameter parameter : method.getParameters()) {
            parameters.add(parameter.getType().asString() + (parameter.isVarArgs() ? "..." : ""));
        }
        return method.getNameAsString() + "(" + String.join(", ", parameters) + "): " + method.getType();
    }

    private String erasedParameterTypes(MethodDeclaration method) {
        List<String> parameters = new ArrayList<>();
        for (Parameter parameter : method.getParameters()) {
            String erased = eraseType(parameter.getType().asString());
            if (parameter.isVarArgs()) erased += "[]";
            parameters.add(erased);
        }
        return String.join(",", parameters);
    }

    private String eraseType(String type) {
        StringBuilder result = new StringBuilder();
        int depth = 0;
        for (int index = 0; index < type.length(); index++) {
            char current = type.charAt(index);
            if (current == '<') { depth++; continue; }
            if (current == '>') { depth = Math.max(0, depth - 1); continue; }
            if (depth == 0 && !Character.isWhitespace(current)) result.append(current);
        }
        return result.toString().replace("...", "[]");
    }

    /**
     * 识别方法真实访问修饰符。
     */
    private String accessModifier(MethodDeclaration methodDeclaration) {
        if (methodDeclaration.isPublic()) {
            return "public";
        }
        if (methodDeclaration.isProtected()) {
            return "protected";
        }
        if (methodDeclaration.isPrivate()) {
            return "private";
        }
        return "package-private";
    }

    /**
     * 选择本次生成要分析的方法。
     * 优先使用光标所在方法，其次选择 public 方法，最后退回文件中的第一个方法。
     */
    private MethodDeclaration findMethod(CompilationUnit compilationUnit,
                                         String preferredMethodName,
                                         int preferredSourceLine, int sourceColumn) {
        List<MethodDeclaration> methods = compilationUnit.findAll(MethodDeclaration.class);
        if (preferredSourceLine > 0) {
            Position caret = sourceColumn > 0 ? new Position(preferredSourceLine, sourceColumn) : null;
            // Whitespace outside a declaration still belongs to the closest method on that line.
            Comparator<MethodDeclaration> order = caret == null
                    ? Comparator.comparingInt(method -> method.getRange().orElseThrow().getLineCount())
                    : Comparator.comparingInt((MethodDeclaration method) -> columnDistance(method.getRange().orElseThrow(), caret))
                            .thenComparing(method -> method.getRange().orElseThrow().begin, Comparator.reverseOrder());
            Optional<MethodDeclaration> atCaret = methods.stream()
                    .filter(method -> preferredMethodName == null || preferredMethodName.isBlank()
                            || preferredMethodName.equals(method.getNameAsString()))
                    .filter(method -> method.getRange().map(range ->
                            range.begin.line <= preferredSourceLine && preferredSourceLine <= range.end.line).orElse(false))
                    .min(order);
            if (atCaret.isPresent()) return atCaret.get();
        }
        if (preferredMethodName != null && !preferredMethodName.isBlank()) {
            for (MethodDeclaration method : methods) {
                if (preferredMethodName.equals(method.getNameAsString())) {
                    return method;
                }
            }
        }

        for (MethodDeclaration method : methods) {
            if (method.isPublic()) {
                return method;
            }
        }

        return methods.isEmpty() ? null : methods.get(0);
    }

    private static int columnDistance(Range range, Position caret) {
        if (range.begin.isAfter(caret)) return range.begin.column - caret.column;
        if (range.end.isBefore(caret)) return caret.column - range.end.column;
        return 0;
    }

    /**
     * 从方法声明中提取参数模型。
     * 引用类型本身不能证明 null 是合法输入；只有可空注解或源码中明确处理 null 的路径才标记为可空。
     */
    private List<ParameterModel> extractParameters(MethodDeclaration methodDeclaration) {
        List<ParameterModel> parameters = new ArrayList<>();
        for (Parameter parameter : methodDeclaration.getParameters()) {
            ParameterModel model = new ParameterModel();
            model.setName(parameter.getNameAsString());
            model.setType(parameter.getType().toString() + (parameter.isVarArgs() ? "[]" : ""));
            model.setNullable((parameter.isVarArgs() || !parameter.getType().isPrimitiveType())
                    && (hasNullableAnnotation(parameter) || hasHandledNullPath(methodDeclaration, parameter.getNameAsString())));
            parameters.add(model);
        }
        return parameters;
    }

    /** 只接受明确表达可空语义的常见注解，避免把所有引用类型都当作 null 边界。 */
    private boolean hasNullableAnnotation(Parameter parameter) {
        return parameter.getAnnotations().stream().anyMatch(annotation -> {
            String name = annotation.getName().getIdentifier();
            return "Nullable".equals(name) || "CheckForNull".equals(name)
                    || "NullAllowed".equals(name) || "MaybeNull".equals(name);
        });
    }

    /**
     * 判断源码是否存在能够正常处理 null 的直接路径。
     * `if (value == null) throw ...` 是非空约束，由异常场景覆盖，不能再生成“正常处理 null”的虚假边界场景。
     */
    private boolean hasHandledNullPath(MethodDeclaration method, String parameterName) {
        for (IfStmt ifStmt : method.findAll(IfStmt.class, node -> ConstraintExtractor.inMethodExecution(node, method))) {
            if (!ifStmt.getCondition().isBinaryExpr()) {
                continue;
            }
            BinaryExpr condition = ifStmt.getCondition().asBinaryExpr();
            if (!isDirectNullComparison(condition, parameterName)) {
                continue;
            }
            boolean nullEntersThen = condition.getOperator() == BinaryExpr.Operator.EQUALS;
            if (nullEntersThen) {
                return firstDirectThrow(ifStmt.getThenStmt()) == null;
            }
            return ifStmt.getElseStmt().map(this::firstDirectThrow).orElse(null) == null;
        }
        return false;
    }

    private boolean isDirectNullComparison(BinaryExpr expression, String parameterName) {
        if (expression.getOperator() != BinaryExpr.Operator.EQUALS
                && expression.getOperator() != BinaryExpr.Operator.NOT_EQUALS) {
            return false;
        }
        String left = expression.getLeft().toString();
        String right = expression.getRight().toString();
        return (parameterName.equals(left) && "null".equals(right))
                || ("null".equals(left) && parameterName.equals(right));
    }

    private ThrowStmt firstDirectThrow(Statement statement) {
        if (statement == null) return null;
        if (statement.isThrowStmt()) return statement.asThrowStmt();
        if (!statement.isBlockStmt()) return null;
        for (Statement nested : statement.asBlockStmt().getStatements()) {
            if (nested.isThrowStmt()) return nested.asThrowStmt();
        }
        return null;
    }

    /**
     * 提取当前类声明的方法名。
     * Mock 策略规划需要知道哪些无作用域调用属于本类内部方法，而不是普通函数或语言结构。
     */
    private List<String> extractDeclaredMethodNames(ClassOrInterfaceDeclaration classDeclaration) {
        List<String> names = new ArrayList<>();
        for (MethodDeclaration method : classDeclaration.getMethods()) {
            names.add(method.getNameAsString());
        }
        return names;
    }

    /**
     * 从编译单元中提取 import 文本。
     * 生成测试代码时优先复用源码中的框架 import，避免在 javax 与 jakarta 之间误选。
     */
    private List<String> extractImports(CompilationUnit compilationUnit) {
        List<String> imports = new ArrayList<>();
        for (ImportDeclaration importDeclaration : compilationUnit.getImports()) {
            imports.add(importDeclaration.getNameAsString() + (importDeclaration.isAsterisk() ? ".*" : ""));
        }
        return imports;
    }

    /**
     * 从方法声明中提取 throws 类型。
     * 这些类型用于判断测试方法是否需要统一声明 throws Exception，以及异常场景应断言什么类型。
     */
    private List<String> extractThrownExceptions(MethodDeclaration methodDeclaration) {
        List<String> exceptions = new ArrayList<>();
        for (ReferenceType type : methodDeclaration.getThrownExceptions()) {
            exceptions.add(type.asString());
        }
        return exceptions;
    }

    /**
     * 将 JavaParser 的问题列表整理成中文可展示文本。
     * 服务层会把该文本放入告警，同时尝试 PSI 降级，用户能看到真实失败原因而不是空白页。
     */
    private String parseFailureMessage(ParseResult<CompilationUnit> parseResult) {
        StringBuilder message = new StringBuilder();
        message.append("源码解析失败。\n\n");
        message.append("可能原因：\n");
        message.append("- 当前源码使用了插件暂不支持的 Java 新语法；\n");
        message.append("- JavaParser 版本或语言级别配置过低；\n");
        message.append("- 源码存在语法错误。\n\n");
        message.append("解析错误：\n");
        if (parseResult.getProblems().isEmpty()) {
            message.append("- 未返回具体解析错误。");
        } else {
            parseResult.getProblems().forEach(problem -> message.append("- ").append(problem.getVerboseMessage()).append("\n"));
        }
        return message.toString().trim();
    }
}
