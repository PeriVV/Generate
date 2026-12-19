package com.casc.unittestagent.parser;

import com.casc.unittestagent.util.CodeFingerprint;
import com.intellij.openapi.roots.ProjectFileIndex;
import com.intellij.psi.*;
import com.intellij.psi.search.GlobalSearchScope;
import com.intellij.psi.util.PsiTreeUtil;
import java.util.*;

/** Bounded test dependency closure with original bindings and per-file provenance. */
final class RelevantTestContext {
    private static final int MAX_CHARS = 8000;
    static String capture(PsiMethod focal) {
        PsiClass owner=focal.getContainingClass(); if(owner==null)return focal.getText();
        var included=new LinkedHashSet<PsiElement>(); var pending=new ArrayDeque<PsiElement>();
        var owners=new LinkedHashSet<PsiClass>(); owners.add(owner); pending.add(focal);
        var ancestors=new ArrayDeque<PsiClass>(); Collections.addAll(ancestors,owner.getSupers());
        while(!ancestors.isEmpty()) {
            var parent=ancestors.removeFirst();
            if(source(parent) && owners.add(parent))Collections.addAll(ancestors,parent.getSupers());
        }
        for(var type:List.copyOf(owners)) {
            for(var constructor:type.getConstructors()) if(source(constructor)) pending.add(constructor);
            for(var initializer:type.getInitializers()) if(source(initializer))pending.add(initializer);
        }
        for(var method:owner.getAllMethods()) if(source(method) && Arrays.stream(method.getAnnotations()).anyMatch(a -> {
            String name=a.getQualifiedName(); return name!=null && Set.of("BeforeEach","BeforeAll","AfterEach","AfterAll","Before","After","BeforeClass","AfterClass").contains(name.substring(name.lastIndexOf('.')+1));
        })) pending.add(method);
        boolean incomplete=false;
        for(var annotation:focal.getAnnotations()) {
            if(!"org.junit.jupiter.params.provider.MethodSource".equals(annotation.getQualifiedName()))continue;
            var providers=new LinkedHashSet<String>(); var value=annotation.findAttributeValue("value");
            if(value==null)providers.add(focal.getName());
            else {
                if(value instanceof PsiLiteralExpression literal && literal.getValue() instanceof String provider)providers.add(provider);
                for(var literal:PsiTreeUtil.findChildrenOfType(value,PsiLiteralExpression.class))if(literal.getValue() instanceof String provider)providers.add(provider);
                if(providers.isEmpty())incomplete=true;
            }
            for(String provider:providers) {
                int hash=provider.indexOf('#'); PsiClass type=hash<0?owner:JavaPsiFacade.getInstance(owner.getProject()).findClass(provider.substring(0,hash),GlobalSearchScope.projectScope(owner.getProject()));
                String name=hash<0?provider:provider.substring(hash+1); name=name.replaceFirst("\\(.*", "");
                if(type==null){incomplete=true;continue;}
                var candidates=Arrays.stream(type.findMethodsByName(name,true)).filter(RelevantTestContext::source).toList();
                if(candidates.size()!=1){incomplete=true;continue;}
                owners.add(type); pending.add(candidates.get(0));
            }
        }
        while(!pending.isEmpty() && included.size()<48) {
            var member=pending.removeFirst(); if(!source(member)||!included.add(member))continue;
            for(var call:PsiTreeUtil.findChildrenOfType(member,PsiMethodCallExpression.class)) {
                var resolved=call.resolveMethod(); if(resolved!=null && testHelper(owners,resolved))pending.addLast(resolved);
            }
            for(var creation:PsiTreeUtil.findChildrenOfType(member,PsiNewExpression.class)) {
                var resolved=creation.resolveConstructor(); if(resolved!=null && testHelper(owners,resolved))pending.addLast(resolved);
            }
            for(var reference:PsiTreeUtil.findChildrenOfType(member,PsiReferenceExpression.class))
                if(reference.resolve() instanceof PsiField field && source(field))pending.addLast(field);
        }
        var text=new StringBuilder("// Existing test context: ").append(owner.getQualifiedName()).append('#').append(focal.getName()).append('\n');
        var files=new HashSet<PsiFile>(); var declarations=new HashSet<PsiClass>();
        for(var member:included) {
            var file=(PsiJavaFile)member.getContainingFile();
            if(files.add(file) && file.getImportList()!=null)text.append("\n// Bindings for ").append(file.getName()).append('\n').append(file.getImportList().getText()).append('\n');
            var declaring=PsiTreeUtil.getParentOfType(member,PsiClass.class);
            if(declaring!=null && declarations.add(declaring)) {
                text.append("// Owner: ").append(declaring.getQualifiedName()).append(' ');
                for(var annotation:declaring.getAnnotations())text.append(annotation.getText()).append(' ');
                if(declaring.getExtendsList()!=null)text.append(declaring.getExtendsList().getText());
                text.append('\n');
            }
            append(text,member); if(text.length()>MAX_CHARS)break;
        }
        if(text.length()>MAX_CHARS || !pending.isEmpty())return text.substring(0,Math.min(text.length(),MAX_CHARS))+"\n// Context truncated: omitted members are not evidence.";
        if(incomplete)text.append("\n// Context incomplete: argument provider could not be uniquely resolved; this is a fixture hint, not Oracle authority.");
        return text.toString();
    }
    private static boolean source(PsiElement element) {return element.getContainingFile() instanceof PsiJavaFile && !(element.getContainingFile() instanceof PsiCompiledFile);}
    private static boolean testHelper(Set<PsiClass> owners,PsiMethod method) {
        if(!source(method))return false; var declaring=method.getContainingClass();
        if(declaring!=null && owners.stream().anyMatch(owner -> owner==declaring || owner.isInheritor(declaring,true)))return true;
        var file=method.getContainingFile().getVirtualFile();
        return file!=null && ProjectFileIndex.getInstance(method.getProject()).isInTestSourceContent(file);
    }
    private static void append(StringBuilder text,PsiElement member) {
        var file=member.getContainingFile();var virtual=file.getVirtualFile();
        int line=1+(int)file.getText().substring(0,member.getTextOffset()).chars().filter(c->c=='\n').count();
        text.append("\n// Source: ").append(virtual==null?file.getName():virtual.getPath()).append(':').append(line).append(" sha256=").append(CodeFingerprint.sha256(file.getText())).append('\n').append(member.getText()).append('\n');
    }
}
