package com.casc.unittestagent.validation;

import com.casc.unittestagent.util.JavaSourceParsing;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import java.util.LinkedHashMap;
import java.util.Map;

/** Compilation repair may fix API usage, but cannot buy a pass by dropping behavior checks. */
public final class CompileRepairAssertionGuard {
    public static String loss(String current, String proposed) {
        Map<String, Integer> before, after;
        try { before=checks(current); after=checks(proposed); }
        catch(RuntimeException invalid) { return ""; } // javac handles candidates that cannot be parsed.
        for(var entry:before.entrySet()) {
            if(!after.containsKey(entry.getKey()))return "编译修复删除了测试："+entry.getKey();
            if(after.get(entry.getKey())<entry.getValue())return "编译修复减少了行为断言："+entry.getKey()
                    +"（"+entry.getValue()+" -> "+after.get(entry.getKey())+"）。不得通过删除断言或改成仅 assertDoesNotThrow 消除编译错误。";
        }
        return "";
    }
    private static Map<String,Integer> checks(String code) {
        var unit=JavaSourceParsing.parse(code); Map<String,Integer> counts=new LinkedHashMap<>();
        for(var method:unit.findAll(MethodDeclaration.class))if(JUnitTestInventory.isTest(unit,method)) {
            String owner=JUnitTestInventory.owner(method);
            int dot=owner.indexOf('.'); owner=dot<0?"":owner.substring(dot+1);
            String id=owner+"#"+method.getNameAsString()+"/"+method.getParameters().size();
            int strong=(int)method.findAll(MethodCallExpr.class).stream().filter(call->
                    call.getNameAsString().equals("verify") || call.getNameAsString().startsWith("assert")
                            && !call.getNameAsString().equals("assertDoesNotThrow") && !call.getNameAsString().equals("assertAll")).count();
            counts.merge(id,strong,Integer::sum);
        }
        return counts;
    }
    private CompileRepairAssertionGuard() { }
}
