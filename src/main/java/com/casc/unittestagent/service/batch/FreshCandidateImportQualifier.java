package com.casc.unittestagent.service.batch;

import com.casc.unittestagent.util.JavaSourceParsing;
import com.github.javaparser.ast.*;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.type.*;
import java.util.*;

/** Qualifies known explicit imports within fresh method candidates; existing user code is never rewritten. */
final class FreshCandidateImportQualifier {
    private FreshCandidateImportQualifier() { }
    static Set<String> conflicts(List<ClassDeliveryService.Draft> drafts) {
        Map<String,Set<String>> names=new HashMap<>();
        for(var draft:drafts) {
            var file=draft.result().getGeneratedTestFile();if(file==null)continue;
            for(var imported:JavaSourceParsing.parse(file.getContent()).getImports())if(!imported.isStatic()&&!imported.isAsterisk())
                names.computeIfAbsent(imported.getName().getIdentifier(),ignored->new HashSet<>()).add(imported.getNameAsString());
        }
        var result=new HashSet<String>();names.forEach((name,qualified)->{if(qualified.size()>1)result.add(name);});return result;
    }
    static void qualify(CompilationUnit unit,Set<String> conflicts) {
        for(var imported:new ArrayList<>(unit.getImports())) {
            if(imported.isStatic()||imported.isAsterisk()||!conflicts.contains(imported.getName().getIdentifier()))continue;
            String name=imported.getName().getIdentifier(),qualified=imported.getNameAsString();
            boolean shadowed=unit.findAll(VariableDeclarator.class).stream().anyMatch(v->v.getNameAsString().equals(name))
                    ||unit.findAll(Parameter.class).stream().anyMatch(p->p.getNameAsString().equals(name))
                    ||unit.findAll(TypeParameter.class).stream().anyMatch(p->p.getNameAsString().equals(name))
                    ||unit.findAll(TypeDeclaration.class).stream().anyMatch(t->t.getNameAsString().equals(name));
            if(shadowed)throw new IllegalStateException("候选 import 冲突名称存在局部遮蔽，不能安全限定："+name);
            for(var type:new ArrayList<>(unit.findAll(ClassOrInterfaceType.class)))if(type.getNameAsString().equals(name)&&type.getScope().isEmpty()) {
                var replacement=com.github.javaparser.StaticJavaParser.parseClassOrInterfaceType(qualified);
                type.getTypeArguments().ifPresent(arguments->{var copy=new NodeList<Type>();arguments.forEach(a->copy.add(a.clone()));replacement.setTypeArguments(copy);});
                type.getAnnotations().forEach(a->replacement.addAnnotation(a.clone()));type.replace(replacement);
            }
            for(var annotation:unit.findAll(AnnotationExpr.class))if(annotation.getNameAsString().equals(name))annotation.setName(qualified);
            for(var expression:new ArrayList<>(unit.findAll(NameExpr.class)))if(expression.getNameAsString().equals(name)) {
                Node parent=expression.getParentNode().orElse(null);
                if(parent instanceof MethodCallExpr call&&call.getScope().orElse(null)==expression
                        ||parent instanceof FieldAccessExpr field&&field.getScope()==expression
                        ||parent instanceof MethodReferenceExpr reference&&reference.getScope()==expression)
                    expression.replace(com.github.javaparser.StaticJavaParser.parseExpression(qualified));
            }
            imported.remove();
        }
    }
}
