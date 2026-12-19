package com.casc.unittestagent.parser;

import com.casc.unittestagent.model.ClassModel;
import com.casc.unittestagent.model.MethodModel;
import com.casc.unittestagent.util.CodeFingerprint;
import junit.framework.TestCase;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

public class JavaSourceAnalyzerClassTest extends TestCase {
    public void testBatchScanAndTargetAnalysisMatchClassScopeAndKeepMethodContext() {
        String source = """
                package sample;
                import java.util.List;
                class Billing {
                    private int balance;
                    void add(int delta) { balance += delta; }
                    void setBalance(int n) { balance = n; }
                    int read() { return balance; }
                    int fee(List<String> codes, int[]... pairs) {
                        if (codes == null) return -1;
                        return adjust(pairs.length);
                    }
                    int compute() { return fee(List.of()); }
                    private int adjust(int n) { return n + balance; }
                    class Nested { int nested() { return 1; } }
                }
                """;
        var analyzer = new JavaSourceAnalyzer();
        var ids = new ArrayList<String>();
        var skipped = new ArrayList<String>();
        analyzer.scanTargets(source, ids::add, skipped::add, () -> {});
        assertEquals(List.of("sample.Billing#add(int)", "sample.Billing#fee(List,int[][])",
                "sample.Billing#compute()"), ids);
        assertEquals(3, skipped.size());
        var full = analyzer.analyzeClass(source, "Billing", 3);
        assertEquals(ids, full.getMethods().stream().map(MethodModel::getMethodId).toList());
        var target = analyzer.analyzeTargetMethod(source, ids.get(1));
        assertEquals(CodeFingerprint.sha256(source), target.getAnalyzedSourceHash());
        assertEquals(full.getMethods().get(1).getMethodBodyText(), target.getMethodBodyText());
        assertEquals(full.getMethods().get(1).getNameColumn(), target.getNameColumn());
        assertEquals("int[][]", target.getParameters().get(1).getType());
        assertEquals(1, target.getBranches().size());
        assertTrue(target.getCallContexts().stream().anyMatch(c -> c.getSourceCode().contains("n + balance")));
        assertTrue(target.getDeclaredMethodNames().contains("adjust"));
        assertEquals("compute", target.getUsages().get(0).getCallerMethodName());
        assertEquals(List.of("java.util.List"), target.getImports());
    }

    public void testInternalCallContextNeverPicksAnOverloadByDeclarationOrder() {
        String source = """
                class Pricing {
                    int price(int n) { return this.calc(n) + other(n); }
                    int calc(int n) { return n * 3; }
                    int calc() { return 42; }
                    int other(int n) { return n; }
                    int other(String key) { return -1; }
                }
                """;
        var analyzer = new JavaSourceAnalyzer();
        var contexts = analyzer.analyzeTargetMethod(source, "Pricing#price(int)").getCallContexts();
        assertEquals(1, contexts.size());
        assertTrue(contexts.get(0).getSourceCode().contains("n * 3"));
        var ambiguous = analyzer.analyzeTargetMethod(source, "Pricing#other(String)");
        assertEquals("LOW", ambiguous.getUsages().get(0).getConfidence());
    }

    public void testVarargsUsageIncludesEmptyArgumentsButNotSuperCalls() {
        String source = "class Base { int calc(){ return 42; } } class Child extends Base { "
                + "int calc(int... xs){ return 1; } int f(){ return super.calc() + this.calc() + calc(1, 2); } }";
        var method = new JavaSourceAnalyzer().analyzeTargetMethod(source, "Child#calc(int[])");
        assertEquals(List.of("this.calc()", "calc(1, 2)"),
                method.getUsages().stream().map(usage -> usage.getCallExpression()).toList());
    }

    public void testThisInNestedDeclarationIsNotAnOuterDependencyButLambdaKeepsReceiver() {
        String source = """
                class Outer {
                    Store data;
                    void run() {
                        class Local { Buffer data; void flush() { this.data.reset(); } }
                        Runnable task = new Runnable() { Buffer data; public void run() { this.data.reset(); } };
                        Runnable load = () -> this.data.load();
                    }
                }
                """;
        var target = new JavaSourceAnalyzer().analyzeTargetMethod(source, "Outer#run()");
        assertEquals(List.of("load()"), target.getDependencies().get(0).getCallExpressions());
        assertEquals(List.of("this.data.load()"), target.getCallContexts().stream().map(c -> c.getExpression()).toList());
    }

    public void testExactAnalysisRejectsStaleAndOutOfScopeDeclarations() {
        String source = "package sample; interface API { default void run() {} } "
                + "abstract class Base { void run() {} } class Real { int n; void run() {} "
                + "private int hidden() {return 3;} int getN(){return n;} class Inner {void run(){}} }";
        var analyzer = new JavaSourceAnalyzer();
        for (String id : List.of("sample.API#run()", "sample.Base#run()", "sample.Real#hidden()",
                "sample.Real#getN()", "sample.Inner#run()", "sample.Real#run(int)", "old.Real#run()")) {
            try {
                analyzer.analyzeTargetMethod(source, id);
                fail("Unexpected target " + id);
            } catch (IllegalStateException expected) {
                assertTrue(expected.getMessage(), expected.getMessage().contains(id));
            }
        }
        assertEquals("Real", analyzer.analyzeClass(source, "Real", 1).getClassName());
    }

    public void testAnalyzesAllEligibleDeclaredMethodsAndExplainsSkippedMethods() {
        String source = """
                package sample;

                class BillingService {
                    private int value;

                    public int process(int input) { return input + 1; }
                    public String process(String input) { return input.trim(); }
                    protected void resetBusinessState() { value = 0; audit(); }
                    void packageAction() { audit(); }
                    static int add(int left, int right) { return left + right; }
                    private void audit() { }
                    public int getValue() { return value; }
                    public void setValue(int value) { this.value = value; }
                    public boolean equals(Object other) { return super.equals(other); }
                    public int hashCode() { return value; }
                    public String toString() { return Integer.toString(value); }
                }
                """;

        ClassModel model = new JavaSourceAnalyzer().analyzeClass(source, "BillingService", 4);

        assertEquals("sample.BillingService", model.getQualifiedName());
        assertEquals(5, model.getMethods().size());
        assertEquals(6, model.getSkippedMethods().size());
        Set<String> ids = model.getMethods().stream().map(MethodModel::getMethodId).collect(Collectors.toSet());
        assertTrue(ids.contains("sample.BillingService#process(int)"));
        assertTrue(ids.contains("sample.BillingService#process(String)"));
        MethodModel staticMethod = model.getMethods().stream()
                .filter(method -> method.getMethodName().equals("add")).findFirst().orElseThrow();
        assertTrue(staticMethod.isStaticMethod());
        assertTrue(model.getSkippedMethods().stream().anyMatch(skipped -> skipped.getReason().contains("getter")));
        assertTrue(model.getSkippedMethods().stream().anyMatch(skipped -> skipped.getReason().contains("private")));
        assertTrue(model.getSkippedMethods().stream().anyMatch(skipped -> skipped.getReason().contains("Object")));
    }

    public void testRejectsInterfaceAndAbstractClass() {
        try {
            new JavaSourceAnalyzer().analyzeClass("interface Service { void run(); }", "Service", 1);
            fail("interface should be rejected");
        } catch (IllegalStateException ex) {
            assertTrue(ex.getMessage().contains("接口"));
        }
        try {
            new JavaSourceAnalyzer().analyzeClass("abstract class Service { void run() {} }", "Service", 1);
            fail("abstract class should be rejected");
        } catch (IllegalStateException ex) {
            assertTrue(ex.getMessage().contains("抽象类"));
        }
        try {
            new JavaSourceAnalyzer().analyzeClass("record Value(String text) { String normalized() { return text.trim(); } }", "Value", 1);
            fail("record should be rejected");
        } catch (IllegalStateException ex) {
            assertTrue(ex.getMessage().contains("record"));
        }
    }

    public void testIgnoresNestedMethodsAndRejectsClassWithNoEligibleMethods() {
        String source = """
                package sample;
                class Outer {
                    public int outerWork() { return 1; }
                    class Inner {
                        public int innerWork() { return 2; }
                    }
                }
                """;

        ClassModel model = new JavaSourceAnalyzer().analyzeClass(source, "Outer", 4);

        assertEquals(1, model.getMethods().size());
        assertEquals("outerWork", model.getMethods().get(0).getMethodName());
        try {
            new JavaSourceAnalyzer().analyzeClass("""
                    class OnlyBoilerplate {
                        private int value;
                        public int getValue() { return value; }
                        public void setValue(int value) { this.value = value; }
                    }
                    """, "OnlyBoilerplate", 1);
            fail("class without eligible methods should be rejected");
        } catch (IllegalStateException ex) {
            assertTrue(ex.getMessage().contains("没有符合"));
        }
    }

    public void testMethodIdUsesErasedParameterTypesAndVarargsArrayForm() {
        ClassModel model = new JavaSourceAnalyzer().analyzeClass("""
                package sample;
                import java.util.List;
                class GenericService {
                    public void consume(List<String> values, String... labels) { values.size(); }
                }
                """, "GenericService", 4);

        assertEquals("sample.GenericService#consume(List,String[])",
                model.getMethods().get(0).getMethodId());
    }
}
