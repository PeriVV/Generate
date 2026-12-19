package com.casc.unittestagent.generator;

import com.casc.unittestagent.util.JavaSourceParsing;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.*;
import java.util.*;

/** Fresh generated code keeps the configured stub values while restoring Mockito validation.
 * Existing baseline settings are preserved on repair; adding a new lenient scope is rejected.
 */
final class GeneratedMockitoStrictness {
    private GeneratedMockitoStrictness() { }
    static String fresh(String code,List<String> warnings) {
        try {
            var unit=JavaSourceParsing.parse(code);int edits=rewrite(unit);
            if(edits==0)return code;
            warnings.add("已恢复模型新生成代码的 Mockito 严格检查（"+edits+" 处）；保留原 stub 值和业务断言，仍需完整运行并处理真实无用 stub。");
            return unit.toString();
        } catch(RuntimeException invalid) { return code; }
    }
    static void validateRepair(String baseline,String proposed) {
        var before=JavaSourceParsing.parse(baseline);var after=JavaSourceParsing.parse(proposed);
        var original=counts(before);var next=counts(after);
        if(next.entrySet().stream().anyMatch(e->e.getValue()>original.getOrDefault(e.getKey(),0)))
            throw new RepairCandidateRejectedException(RepairCandidateRejectedException.Stage.REPAIR_SCOPE,
                    "运行/编译修复不得新增 lenient 或关闭 Mockito 严格检查；请修复实际路径的装配和无用 stub。");
    }
    private static Map<String,Integer> counts(CompilationUnit unit) {
        var result=new HashMap<String,Integer>();
        // Rewrite a clone to identify precisely which source nodes would relax Mockito.
        for(var call:unit.findAll(MethodCallExpr.class))if(lenientWhen(unit,call)||lenientSettings(unit,call))
            result.merge(owner(call)+"#lenient",1,Integer::sum);
        for(var annotation:unit.findAll(NormalAnnotationExpr.class)) {
            if(annotationName(unit,annotation,"org.mockito.junit.jupiter.MockitoSettings")&&annotation.getPairs().stream()
                    .anyMatch(p->p.getNameAsString().equals("strictness")&&p.getValue().toString().endsWith("Strictness.LENIENT")))
                result.merge(owner(annotation)+"#settings",1,Integer::sum);
            if(annotationName(unit,annotation,"org.mockito.Mock")&&annotation.getPairs().stream()
                    .anyMatch(p->p.getNameAsString().equals("lenient")&&p.getValue().isBooleanLiteralExpr()&&p.getValue().asBooleanLiteralExpr().getValue()))
                result.merge(owner(annotation)+"#mock",1,Integer::sum);
        }
        return result;
    }
    private static int rewrite(CompilationUnit unit) {
        int count=0;
        for(var call:new ArrayList<>(unit.findAll(MethodCallExpr.class))) {
            if(lenientWhen(unit,call)&&call.getParentNode().orElse(null) instanceof MethodCallExpr when
                    &&when.getNameAsString().equals("when")&&when.getScope().orElse(null)==call) {
                when.setScope(com.github.javaparser.StaticJavaParser.parseExpression("org.mockito.Mockito"));count++;
            } else if(lenientSettings(unit,call)) {call.replace(call.getScope().orElseThrow().clone());count++;}
        }
        for(var annotation:unit.findAll(NormalAnnotationExpr.class))for(var pair:annotation.getPairs()) {
            if(annotationName(unit,annotation,"org.mockito.junit.jupiter.MockitoSettings")&&pair.getNameAsString().equals("strictness")
                    &&pair.getValue().toString().endsWith("Strictness.LENIENT")) {
                pair.setValue(com.github.javaparser.StaticJavaParser.parseExpression("org.mockito.quality.Strictness.STRICT_STUBS"));count++;
            }
            if(annotationName(unit,annotation,"org.mockito.Mock")&&pair.getNameAsString().equals("lenient")
                    &&pair.getValue().isBooleanLiteralExpr()&&pair.getValue().asBooleanLiteralExpr().getValue()) {pair.setValue(new BooleanLiteralExpr(false));count++;}
        }
        return count;
    }
    private static boolean lenientWhen(CompilationUnit unit,MethodCallExpr call) {
        return call.getNameAsString().equals("lenient")&&call.getArguments().isEmpty()&&mockitoStatic(unit,call,"lenient");
    }
    private static boolean lenientSettings(CompilationUnit unit,MethodCallExpr call) {
        return call.getNameAsString().equals("lenient")&&call.getArguments().isEmpty()
                &&call.getScope().orElse(null) instanceof MethodCallExpr settings&&settings.getNameAsString().equals("withSettings")
                &&mockitoStatic(unit,settings,"withSettings");
    }
    private static boolean mockitoStatic(CompilationUnit unit,MethodCallExpr call,String name) {
        if(unit.findAll(MethodDeclaration.class).stream().anyMatch(m->m.getNameAsString().equals(name)))return false;
        String scope=call.getScope().map(Object::toString).orElse("");
        if(scope.equals("org.mockito.Mockito"))return true;
        return scope.equals("Mockito")&&unit.getImports().stream().anyMatch(i->!i.isStatic()&&i.getNameAsString().equals("org.mockito.Mockito"))
                ||scope.isEmpty()&&unit.getImports().stream().anyMatch(i->i.isStatic()&&(i.getNameAsString().equals("org.mockito.Mockito."+name)
                    ||i.isAsterisk()&&i.getNameAsString().equals("org.mockito.Mockito")));
    }
    private static boolean annotationName(CompilationUnit unit,AnnotationExpr annotation,String qualified) {
        return annotation.getNameAsString().equals(qualified)||annotation.getNameAsString().equals(qualified.substring(qualified.lastIndexOf('.')+1))
                &&unit.getImports().stream().anyMatch(i->!i.isStatic()&&(i.getNameAsString().equals(qualified)
                    ||i.isAsterisk()&&qualified.startsWith(i.getNameAsString()+".")));
    }
    private static String owner(Node node) {
        String type=node.findAncestor(com.github.javaparser.ast.body.ClassOrInterfaceDeclaration.class).map(c->c.getFullyQualifiedName().orElse(c.getNameAsString())).orElse("");
        return type+node.findAncestor(MethodDeclaration.class).map(m->"#"+m.getSignature()).orElse("");
    }
}
