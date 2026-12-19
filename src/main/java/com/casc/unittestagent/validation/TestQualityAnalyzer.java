package com.casc.unittestagent.validation;

import com.casc.unittestagent.model.*;
import com.casc.unittestagent.util.*;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import java.util.*;

/** Conservative syntax/data-flow hints; helpers and custom assertion APIs remain explicitly uncertain. */
public final class TestQualityAnalyzer {
    public static TestQualityReport assess(GenerationResult result,String code) {
        var findings=new ArrayList<TestQualityReport.Finding>(); var gaps=new LinkedHashSet<String>();
        var coverage=result==null?new CoverageReport():result.getCoverageReport();var measured=coverage.getGenerated();
        String sourceHash=result==null||result.getMethodModel()==null?"":result.getMethodModel().getAnalyzedSourceHash();
        boolean full=measured.isAvailable() && measured.getCandidateEvidence()!=null
                && measured.getCandidateEvidence().matches(CodeFingerprint.sha256(code),sourceHash)
                && measured.getExecution().isFullySuccessful() && measured.getLine().isApplicable() && measured.getLine().getMissed()==0
                && measured.getBranch().isApplicable() && measured.getBranch().getMissed()==0
                && (coverage.getStatus()==CoverageStatus.PASSED||coverage.getStatus()==CoverageStatus.BELOW_THRESHOLD);
        if(result!=null)for(var scene:result.getScenarios())if("LIMIT_REASON".equals(scene.getType())
                || !full && "BRANCH_REASON".equals(scene.getType()) && scene.getDescription()!=null
                    && !scene.getDescription().contains("不适用") && !scene.getDescription().contains("未识别到"))gaps.add(scene.getDescription());
        if(result!=null && result.getIncrementalReport().isEnabled())for(var scene:result.getScenarios()) {
            String id=scene.getScenarioId();
            if(result.getIncrementalReport().getPending().contains(id))gaps.add("已选场景待完成："+scene.getMethodNameEn());
            if(result.getIncrementalReport().getDeferred().contains(id))gaps.add("已选场景待确认："+scene.getMethodNameEn());
        }
        try {
            var unit=JavaSourceParsing.parse(code);
            var methods = unit.findAll(MethodDeclaration.class);
            var helperNames = methods.stream().filter(method -> !JUnitTestInventory.isTest(unit, method))
                    .map(MethodDeclaration::getNameAsString).collect(java.util.stream.Collectors.toSet());
            MethodModel target = result == null ? null : result.getMethodModel();
            var targetNames = new HashSet<String>();
            if (target != null && target.getMethodName() != null && !target.getMethodName().isBlank()) {
                targetNames.add(target.getMethodName());
            }
            if (result != null) for (String signature : result.getClassMethodSignatures()) {
                int begin = signature.lastIndexOf('#') + 1;
                int end = signature.indexOf('(', begin);
                if (end > begin) {
                    String prefix = signature.substring(begin, end).strip();
                    targetNames.add(prefix.substring(prefix.lastIndexOf(' ') + 1));
                }
            }
            boolean classScope = result != null && !result.getClassMethodSignatures().isEmpty();
            for (var method : methods) {
                if (!JUnitTestInventory.isTest(unit, method)) continue;
                var evidence = new TestBehaviorEvidence(method, target, targetNames, classScope);
                var calls = evidence.calls();
                var checks = calls.stream().filter(call -> call.getNameAsString().startsWith("assert")
                        || call.getNameAsString().equals("verify")).toList();
                var possibleInputs = new HashSet<String>();
                for (var call : calls) {
                    if (evidence.invokesTarget(call) && "void".equals(target.getReturnType())) {
                        for (var argument : call.getArguments()) if (argument.isNameExpr()) possibleInputs.add(argument.toString());
                    }
                    // A proven helper preserves the identity of the target receiver.
                    for (int index : helperReceiverArguments(unit, call, targetNames, result)) {
                        evidence.observeReceiver(call, call.getArgument(index));
                    }
                }
                // Only the actual operand can establish an observation of the target.
                boolean meaningful = checks.stream().anyMatch(check -> observesBehavior(check)
                        && (check.getNameAsString().equals("verify") ? evidence.observesInteraction(check)
                        : actualValues(check).stream().anyMatch(actual -> evidence.observesValue(actual, check, false))))
                        || calls.stream().anyMatch(evidence::observesNoInteraction);
                boolean noThrow = checks.stream().anyMatch(call -> call.getNameAsString().equals("assertDoesNotThrow"));
                boolean custom = calls.stream().anyMatch(call -> !call.getNameAsString().equals("assertDoesNotThrow")
                        && ((!knownCheck(call.getNameAsString()) && call.getNameAsString().startsWith("assert"))
                        || call.getNameAsString().startsWith("check")
                        || helperNames.contains(call.getNameAsString()) && helperContainsChecks(unit, call.getNameAsString())));
                // A void argument may be mutated or merely read/stored.
                boolean uncertain = checks.stream().anyMatch(check -> check.getNameAsString().equals("verify")
                        || observesBehavior(check) && actualValues(check).stream().anyMatch(actual -> references(actual, possibleInputs)
                                || evidence.observesValue(actual, check, true)));
                var kind = meaningful ? TestQualityReport.Kind.BEHAVIOR_CHECK
                        : custom || uncertain ? TestQualityReport.Kind.NEEDS_CONFIRMATION
                        : noThrow ? TestQualityReport.Kind.NO_THROW_ONLY : TestQualityReport.Kind.NO_BEHAVIOR_CHECK;
                findings.add(new TestQualityReport.Finding(JUnitTestInventory.owner(method) + "#" + method.getNameAsString(), kind,
                        method.getBegin().map(position -> position.line).orElse(-1), switch (kind) {
                            case BEHAVIOR_CHECK -> "包含可观察值、异常或交互检查；仍需审阅期望依据。";
                            case NO_THROW_ONLY -> "仅确认调用未抛异常；未发现与被测对象关联的返回值、状态或必要交互断言。";
                            case NO_BEHAVIOR_CHECK -> "未发现与被测行为关联的检查；独立构造的期望对象或局部集合断言不能证明业务结果。";
                            case NEEDS_CONFIRMATION -> "需要确认输入对象、辅助方法、自定义检查或 Mock 交互是否反映被测调用的实际效果。";
                        }));
            }
            if (result!=null && com.casc.unittestagent.coverage.BehaviorObservationAnalyzer.hasDeferredQuery(result.getMethodModel())
                    && unit.findAll(MethodCallExpr.class).stream().noneMatch(c->c.getNameAsString().equals("toPredicate")))
                gaps.add("查询条件回调未见执行：仅替代仓储返回值不能证明 Specification 字段、运算和值正确；需捕获实际回调并执行 toPredicate 后核验。");
        } catch(RuntimeException invalid) { findings.add(new TestQualityReport.Finding("",TestQualityReport.Kind.NEEDS_CONFIRMATION,-1,"代码无法静态分析，请先修复编译问题。")); }
        return new TestQualityReport(CodeFingerprint.sha256(code),findings,new ArrayList<>(gaps));
    }
    private static Set<Integer> helperReceiverArguments(com.github.javaparser.ast.CompilationUnit unit,MethodCallExpr call,
                                                        Set<String> targets,GenerationResult result) {
        if(call.getScope().isPresent() && !call.getScope().get().isThisExpr())return Set.of();
        var owner = call.findAncestor(ClassOrInterfaceDeclaration.class).orElse(null);
        if (owner == null) return Set.of();
        var candidates = owner.getMethodsByName(call.getNameAsString()).stream()
                .filter(m -> m.getParameters().size() == call.getArguments().size() && !JUnitTestInventory.isTest(unit, m)).toList();
        if(candidates.size()!=1)return Set.of();var helper=candidates.get(0);var indices=new HashSet<Integer>();
        if(helper.getBody().isEmpty())return Set.of();
        if(helper.getBody().get().getStatements().stream().anyMatch(s->s.isIfStmt()||s.isTryStmt()||s.isForStmt()
                ||s.isForEachStmt()||s.isWhileStmt()||s.isDoStmt()||s.isSwitchStmt())
                ||helper.findAll(AssignExpr.class).stream().anyMatch(a->helper.getParameters().stream()
                    .anyMatch(p->p.getNameAsString().equals(a.getTarget().toString()))))return Set.of();
        var helperEvidence = new TestBehaviorEvidence(helper, result == null ? null : result.getMethodModel(), targets,
                result != null && !result.getClassMethodSignatures().isEmpty());
        for(var invocation:helper.findAll(MethodCallExpr.class)) {
            if(invocation.findAncestor(LambdaExpr.class).isPresent() || invocation.findAncestor(MethodDeclaration.class).orElse(null)!=helper)continue;
            if(helperEvidence.invokesTarget(invocation) && invocation.getScope().orElse(null) instanceof NameExpr receiver) {
                for(int i=0;i<helper.getParameters().size();i++)if(helper.getParameter(i).getNameAsString().equals(receiver.getNameAsString())
                        && result != null && TestBehaviorEvidence.targetType(helper, helper.getParameter(i).getTypeAsString(), result.getMethodModel()))indices.add(i);
            }
            if(!invocation.getNameAsString().equals("invoke") || invocation.getArguments().isEmpty()
                    || !(invocation.getArgument(0) instanceof NameExpr receiver)
                    || !(invocation.getScope().orElse(null) instanceof NameExpr method))continue;
            var bindings=helper.findAll(VariableDeclarator.class).stream().filter(v->v.getNameAsString().equals(method.getNameAsString())).toList();
            if(bindings.size()!=1 || !(bindings.get(0).getInitializer().orElse(null) instanceof MethodCallExpr lookup)
                    || !Set.of("getDeclaredMethod","getMethod").contains(lookup.getNameAsString())
                    || lookup.getArguments().isEmpty() || !lookup.getArgument(0).isStringLiteralExpr()
                    || !targets.contains(lookup.getArgument(0).asStringLiteralExpr().asString())
                    || !helperEvidence.matchesSignature(lookup, true)
                    || !(lookup.getScope().orElse(null) instanceof ClassExpr reflectionOwner)
                    || result==null || result.getMethodModel()==null || result.getMethodModel().getClassName()==null
                    || !TestBehaviorEvidence.targetType(reflectionOwner, reflectionOwner.getTypeAsString(), result.getMethodModel())
                    || helper.findAll(AssignExpr.class).stream().anyMatch(a->a.getTarget().toString().equals(method.getNameAsString())))continue;
            for(int i=0;i<helper.getParameters().size();i++)if(helper.getParameter(i).getNameAsString().equals(receiver.getNameAsString()))indices.add(i);
        }
        return indices;
    }
    private static List<Expression> actualValues(MethodCallExpr check) {
        var arguments=check.getArguments();
        if(arguments.isEmpty())return List.of();
        return switch(check.getNameAsString()) {
            case "assertEquals","assertNotEquals","assertSame","assertNotSame","assertArrayEquals",
                    "assertIterableEquals","assertLinesMatch","assertThrows","assertThrowsExactly","assertInstanceOf" ->
                    arguments.size()>1?List.of(arguments.get(1)):List.of();
            case "assertDoesNotThrow","assertAll" -> List.of();
            default -> List.of(arguments.get(0));
        };
    }
    private static boolean references(Expression expression,Set<String> names) {
        return expression.findAll(NameExpr.class).stream().anyMatch(name->names.contains(name.getNameAsString()))
                || expression.findAll(FieldAccessExpr.class).stream().anyMatch(field->names.contains(field.getNameAsString()));
    }
    private static boolean helperContainsChecks(com.github.javaparser.ast.CompilationUnit unit,String helper) {
        return unit.findAll(MethodDeclaration.class).stream().filter(method->method.getNameAsString().equals(helper))
                .flatMap(method->method.findAll(MethodCallExpr.class).stream())
                .anyMatch(call->call.getNameAsString().startsWith("assert") || call.getNameAsString().equals("verify")
                        || call.getNameAsString().startsWith("check"));
    }
    private static boolean observesBehavior(MethodCallExpr call) {
        String name=call.getNameAsString(); var args=call.getArguments();
        if(name.equals("assertDoesNotThrow")||name.equals("assertAll"))return false;
        if(name.equals("assertThrows")||name.equals("assertThrowsExactly")||name.equals("verify"))return true;
        if(name.equals("assertThat"))return false; // Fluent APIs require inspection of their terminal operations.
        if(!Set.of("assertEquals","assertNotEquals","assertSame","assertNotSame","assertArrayEquals","assertIterableEquals","assertLinesMatch",
                "assertTrue","assertFalse","assertNull","assertNotNull","assertInstanceOf").contains(name))return false;
        if(args.isEmpty())return false;
        if(args.get(0) instanceof BinaryExpr b && b.getLeft().toString().equals(b.getRight().toString())
                && Set.of(BinaryExpr.Operator.EQUALS,BinaryExpr.Operator.NOT_EQUALS,BinaryExpr.Operator.LESS_EQUALS,BinaryExpr.Operator.GREATER_EQUALS).contains(b.getOperator()))return false;
        if(args.stream().allMatch(TestQualityAnalyzer::literal))return false;
        if(args.size()>=2 && args.get(0).toString().equals(args.get(1).toString()))return false;
        return true;
    }
    private static boolean knownCheck(String name){return Set.of("assertTrue","assertFalse","assertEquals","assertNotEquals","assertSame","assertNotSame","assertNull","assertNotNull",
            "assertArrayEquals","assertIterableEquals","assertLinesMatch","assertInstanceOf","assertAll","assertThrows","assertThrowsExactly","assertDoesNotThrow","verify").contains(name);}
    private static boolean literal(Expression value){return value instanceof LiteralExpr || value instanceof UnaryExpr u && literal(u.getExpression());}
    private TestQualityAnalyzer() { }
}
