package com.casc.unittestagent.generator;

import com.casc.unittestagent.util.JavaSourceParsing;
import com.github.javaparser.ast.*;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.type.Type;
import java.util.*;

/** A Root.get(String) type witness changes compile-time inference, never the invoked method or value.
 * Only actual JPA imports and a uniquely bound Path<T> return variable authorize this normalization.
 */
public final class JpaCriteriaGenericNormalizer {
    public record Result(String code,int edits) { }
    private JpaCriteriaGenericNormalizer() { }
    public static Result normalize(String code) {
        try {
            var unit=JavaSourceParsing.parse(code);int edits=0;
            for(var returns:unit.findAll(MethodCallExpr.class)) {
                if(!returns.getNameAsString().equals("thenReturn")||returns.getArguments().size()!=1
                        ||!(returns.getArgument(0) instanceof NameExpr value)
                        ||!(returns.getScope().orElse(null) instanceof MethodCallExpr when)
                        ||!when.getNameAsString().equals("when")||when.getArguments().size()!=1||!mockitoWhen(unit,when)
                        ||!(when.getArgument(0) instanceof MethodCallExpr get)||!get.getNameAsString().equals("get")
                        ||get.getTypeArguments().isPresent()||get.getArguments().size()!=1||!get.getArgument(0).isStringLiteralExpr()
                        ||!(get.getScope().orElse(null) instanceof NameExpr receiver))continue;
                Type rootType=typeOf(get,receiver.getNameAsString()),pathType=typeOf(returns,value.getNameAsString());
                if(!jpaType(unit,rootType,"Root")||!jpaType(unit,pathType,"Path"))continue;
                var args=pathType.asClassOrInterfaceType().getTypeArguments();
                if(args.isEmpty()||args.get().size()!=1||args.get().get(0).isWildcardType()||args.get().get(0).isPrimitiveType())continue;
                get.setTypeArguments(new NodeList<>(args.get().get(0).clone()));edits++;
            }
            return new Result(edits==0?code:unit.toString(),edits);
        }catch(RuntimeException unknown){return new Result(code,0);}
    }
    private static boolean mockitoWhen(CompilationUnit unit,MethodCallExpr when) {
        String scope=when.getScope().map(Object::toString).orElse("");
        if(scope.equals("org.mockito.Mockito"))return true;
        if(unit.findAll(MethodDeclaration.class).stream().anyMatch(m->m.getNameAsString().equals("when")))return false;
        return scope.equals("Mockito")&&unit.getImports().stream().anyMatch(i->!i.isStatic()&&i.getNameAsString().equals("org.mockito.Mockito"))
                ||scope.isEmpty()&&unit.getImports().stream().anyMatch(i->i.isStatic()&&(i.getNameAsString().equals("org.mockito.Mockito.when")
                    ||i.isAsterisk()&&i.getNameAsString().equals("org.mockito.Mockito")));
    }
    private static Type typeOf(Node context,String name) {
        var method=context.findAncestor(MethodDeclaration.class).orElse(null);
        if(method!=null){
            var locals=method.findAll(VariableDeclarator.class).stream().filter(v->v.getNameAsString().equals(name)
                    &&v.findAncestor(MethodDeclaration.class).orElse(null)==method).toList();
            var parameters=method.getParameters().stream().filter(p->p.getNameAsString().equals(name)).toList();
            if(locals.size()+parameters.size()>1)return null;
            if(locals.size()==1)return locals.get(0).getType();if(parameters.size()==1)return parameters.get(0).getType();
        }
        var owner=context.findAncestor(ClassOrInterfaceDeclaration.class).orElse(null);
        while(owner!=null){
            var fields=owner.getFields().stream().flatMap(f->f.getVariables().stream()).filter(v->v.getNameAsString().equals(name)).toList();
            if(fields.size()==1)return fields.get(0).getType();if(fields.size()>1)return null;
            owner=owner.findAncestor(ClassOrInterfaceDeclaration.class).orElse(null);
        }
        return null;
    }
    private static boolean jpaType(CompilationUnit unit,Type type,String simple) {
        if(type==null||!type.isClassOrInterfaceType())return false;
        String name=type.asClassOrInterfaceType().getNameWithScope();
        var qualified=Set.of("jakarta.persistence.criteria."+simple,"javax.persistence.criteria."+simple);
        if(qualified.contains(name))return true;if(!name.equals(simple))return false;
        if(unit.findAll(TypeDeclaration.class).stream().anyMatch(t->t.getNameAsString().equals(simple)))return false;
        var explicit=unit.getImports().stream().filter(i->!i.isStatic()&&!i.isAsterisk()&&i.getName().getIdentifier().equals(simple)).toList();
        if(!explicit.isEmpty())return explicit.size()==1&&qualified.contains(explicit.get(0).getNameAsString());
        return unit.getImports().stream().anyMatch(i->!i.isStatic()&&i.isAsterisk()
                &&Set.of("jakarta.persistence.criteria","javax.persistence.criteria").contains(i.getNameAsString()));
    }
}
