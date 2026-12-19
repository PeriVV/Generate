package com.casc.unittestagent.validation;

import com.casc.unittestagent.model.*;
import junit.framework.TestCase;
import java.util.List;

public class TestQualityAnalyzerTest extends TestCase {
    private GenerationResult context() {var r=new GenerationResult();var m=new MethodModel();m.setClassName("Score");m.setMethodName("score");m.setReturnType("int");r.setMethodModel(m);return r;}
    private TestQualityReport check(String body){return TestQualityAnalyzer.assess(context(),"import org.junit.jupiter.api.Test;import static org.junit.jupiter.api.Assertions.*;class ScoreTest{@Test void sample(){"+body+"}}");}
    public void testReturnValueAndDirectCallAreObserved(){assertEquals(1L,check("int actual=Score.score(true);assertEquals(2,actual);").checked());assertEquals(1L,check("assertEquals(2,Score.score(true));").checked());}
    public void testOnlyTheValueReachingTheAssertionCounts() {
        assertEquals(0L, check("int actual=Score.score(true); actual=7; assertEquals(7,actual);").checked());
        assertEquals(0L, check("int actual=Score.score(true); if (flag) actual=7; assertEquals(7,actual);").checked());
        assertEquals(0L, check("int actual=Score.score(true); assertEquals(7,actual=7);").checked());
        assertEquals(0L, check("Score subject=new Score(); subject.score(true); subject=new Score(); assertEquals(7,subject.value());").checked());
        assertEquals(0L, check("Score subject=new Score(); subject.score(true); assertNotNull(subject);").checked());
        assertEquals(1L, check("int actual=7; actual=Score.score(true); assertEquals(2,actual);").checked());
        assertEquals(1L, check("int actual=Score.score(true); int saved=actual; actual=7; assertEquals(2,saved);").checked());
    }

    public void testVerifyRequiresEvidenceForTheSameCollaborator() {
        var result = context();
        String code = """
                import static org.mockito.Mockito.*;
                class ScoreTest {
                    @org.junit.jupiter.api.Test void sample() {
                        Gateway used = mock(Gateway.class);
                        Gateway other = mock(Gateway.class);
                        Score subject = new Score(used);
                        subject.score(true);
                        verify(used).ping();
                    }
                }
                """;
        assertEquals(1L, TestQualityAnalyzer.assess(result, code).checked());
        assertEquals(1L, TestQualityAnalyzer.assess(result, code.replace("verify(used)", "verify(other)")).uncertain());
        assertEquals(1L, TestQualityAnalyzer.assess(result, code.replace("verify(used)", "other.ping(); verify(other)")).uncertain());
        assertEquals(1L, TestQualityAnalyzer.assess(result, code.replace("verify(used)", "used = other; verify(used)")).uncertain());
        assertEquals(1L, TestQualityAnalyzer.assess(result, code.replace("verify(used)", "used.ping(); verify(used)")).uncertain());
    }

    private static final String VALIDATOR = """
            package app;
            import org.springframework.validation.Errors;
            class Validator {
                public void validate(boolean valid, Errors destination) {
                    if (!valid) destination.rejectValue("name", "required");
                }
            }
            """;
    private static final String VALID_TEST = """
            package app;
            import static org.mockito.Mockito.*;
            class ValidatorTest {
                private Validator subject = new Validator();
                @org.junit.jupiter.api.Test void valid() {
                    org.springframework.validation.Errors errors = mock(org.springframework.validation.Errors.class);
                    subject.validate(true, errors);
                    verifyNoMoreInteractions(errors);
                }
            }
            """;

    private TestQualityReport validatorReport(String production, String test) {
        var context = new GenerationResult();
        context.setMethodModel(new com.casc.unittestagent.parser.JavaSourceAnalyzer().analyze(production, "validate"));
        var report = TestQualityAnalyzer.assess(context, test);
        assertEquals(report.toString(), 1, report.findings().size());
        assertTrue(report.toString(), report.findings().get(0).method().endsWith("#valid"));
        return report;
    }

    public void testEmptyInteractionListIsObservableOnTheActualLocalArgument() {
        assertEquals(1L, validatorReport(VALIDATOR, VALID_TEST).checked());
        assertEquals(1L, validatorReport(VALIDATOR, VALID_TEST
                .replace("verifyNoMoreInteractions", "org.mockito.Mockito.verifyNoInteractions")
                .replace("subject.validate", "new Validator().validate")).checked());
        String inject = VALID_TEST.replace("private Validator subject = new Validator();", """
                @org.mockito.InjectMocks private Validator subject;
                @org.junit.jupiter.api.BeforeEach void setup() { org.mockito.MockitoAnnotations.initMocks(this); }
                """);
        assertEquals(1L, validatorReport(VALIDATOR, inject).checked());
        assertEquals(0L, validatorReport(VALIDATOR, inject.replace("org.mockito.MockitoAnnotations.initMocks(this);", "")).checked());
        assertEquals(1L, validatorReport(VALIDATOR.replace("public void", "public static void"),
                VALID_TEST.replace("subject.validate", "Validator.validate")).checked());
    }

    public void testAbsenceCheckNeedsDefiniteOrderAndMockIdentity() {
        String act = "subject.validate(true, errors);";
        String check = "verifyNoMoreInteractions(errors);";
        String mock = "mock(org.springframework.validation.Errors.class)";
        for (var code : List.of(
                VALID_TEST.replace(act, ""),
                VALID_TEST.replace(check, "").replace(act, check + act),
                VALID_TEST.replace(act, "if (flag) " + act),
                VALID_TEST.replace(check, "if (flag) " + check),
                VALID_TEST.replace(act, "Runnable postponed = () -> " + act),
                VALID_TEST.replace(check, "Runnable postponed = () -> " + check),
                VALID_TEST.replace(act, "subject.validate(true, " + mock + ");"),
                VALID_TEST.replace(check, "errors = " + mock + "; " + check),
                VALID_TEST.replace(check, "clearInvocations(errors); " + check),
                VALID_TEST.replace(check, "var alias = errors; reset(alias); " + check),
                VALID_TEST.replace(check, "verifyNoInteractions(errors, " + mock + ");"),
                VALID_TEST.replace(mock, "new FakeErrors()"),
                VALID_TEST.replace(mock, "spy(new FakeErrors())"),
                VALID_TEST.replace("import static org.mockito.Mockito.*;", "import static local.Mockito.*;"),
                VALID_TEST.replace("verifyNoMoreInteractions", "other.Mockito.verifyNoInteractions"),
                VALID_TEST.replace("class ValidatorTest {", "class ValidatorTest { void verifyNoMoreInteractions(Object o) {}"),
                VALID_TEST.replace("class ValidatorTest {", "class ValidatorTest { <T> T mock(Class<T> c) {return null;}"),
                VALID_TEST.replace("new Validator()", "mock(Validator.class)"),
                VALID_TEST.replace("new Validator()", "new Validator() {}"),
                VALID_TEST.replace("Validator subject = new Validator()", "Other subject = new Other()"),
                VALID_TEST.replace("subject.validate", "subject.validateSomethingElse"))) {
            assertEquals(code, 0L, validatorReport(VALIDATOR, code).checked());
        }
    }

    public void testUnusedOrDeferredProductionParameterDoesNotProveAnInteraction() {
        String call = "destination.rejectValue(\"name\", \"required\");";
        for (String source : List.of(
                VALIDATOR.replace(call, "return;"),
                VALIDATOR.replace(call, "destination.toString();"),
                VALIDATOR.replace(call, "{ Runnable later = () -> " + call + " }"),
                VALIDATOR.replace("if (!valid)", "destination = getOther(); if (!valid)"),
                VALIDATOR.replace("public void", "public int").replace(call, call + " return 1;"))) {
            assertEquals(source, 0L, validatorReport(source, VALID_TEST).checked());
        }
    }

    public void testMockitoInjectionUsesProductionDependencyEvidence() {
        var result = context();
        var dependency = new DependencyModel();
        dependency.setFieldName("gateway");
        dependency.setFieldType("Gateway");
        dependency.setCalledMethods(List.of("ping"));
        result.getMethodModel().setDependencies(List.of(dependency));
        String code = """
                import org.mockito.Mock;
                import org.mockito.InjectMocks;
                import org.mockito.junit.jupiter.MockitoExtension;
                import org.junit.jupiter.api.extension.ExtendWith;
                import static org.mockito.Mockito.verify;
                @ExtendWith(MockitoExtension.class)
                class ScoreTest {
                    @Mock Gateway gateway;
                    @InjectMocks Score subject;
                    @org.junit.jupiter.api.Test void sample() {
                        subject.score(true);
                        verify(gateway).ping();
                    }
                }
                """;
        assertEquals(1L, TestQualityAnalyzer.assess(result, code).checked());
        assertEquals(1L, TestQualityAnalyzer.assess(result, code.replace("subject.score", "subject = new Score(); subject.score")).uncertain());
        dependency.setInternallyOwned(true);
        assertEquals(1L, TestQualityAnalyzer.assess(result, code).uncertain());
    }
    public void testNoThrowOnlyAndTautologiesAreNotMeaningfulChecks(){
        assertEquals(1L,check("int actual=assertDoesNotThrow(()->Score.score(true));").weak());
        assertEquals(1L,check("Score.score(true);assertTrue(true);assertEquals(1,1);").weak());
        assertEquals(1L,check("int actual=Score.score(true);assertEquals(actual,actual);assertTrue(actual==actual);").weak());
    }
    public void testCustomHelpersRemainUncertainAndUnrelatedAssertionsDoNotProveTargetBehavior(){
        assertEquals(1L,check("int actual=Score.score(true);assertBusinessResult(actual);").uncertain());
        assertEquals(0L,check("Score.score(true);assertNotNull(new Object());").checked());
    }
    public void testVoidInputNeedsEffectConfirmationAndClassScopeMultipleMethodsAreRecognized(){
        var r=context();r.getMethodModel().setReturnType("void");
        assertEquals(1L,TestQualityAnalyzer.assess(r,"class X{@org.junit.jupiter.api.Test void t(){var output=new StringBuilder();Score.score(output);org.junit.jupiter.api.Assertions.assertEquals(\"ok\",output.toString());}}").uncertain());
        r.setClassMethodSignatures(List.of("Score#score(boolean)","Score#other()"));
        assertEquals(1L,TestQualityAnalyzer.assess(r,"class X{@org.junit.jupiter.api.Test void t(){org.junit.jupiter.api.Assertions.assertEquals(2,Score.other());}}").checked());
    }
    public void testInputAsExpectedDoesNotMakeIndependentActualABehaviorCheck(){
        var r=context();r.getMethodModel().setReturnType("void");
        var report=TestQualityAnalyzer.assess(r,"""
                class X {
                    @org.junit.jupiter.api.Test void t() {
                        Subject subject = new Subject(); Object input = new Object();
                        subject.score(input);
                        var unrelated = new java.util.HashMap<String,Object>(); unrelated.put("id", input);
                        org.junit.jupiter.api.Assertions.assertSame(input, unrelated.get("id"));
                    }
                }
                """);
        assertEquals(0L,report.checked());assertEquals(1L,report.weak());
    }
    public void testArrangeHelperDoesNotHideNoThrowOnly(){
        var report=TestQualityAnalyzer.assess(context(),"""
                class X {
                    Subject createSubject() { return new Subject(); }
                    @org.junit.jupiter.api.Test void t() {
                        Subject subject = createSubject();
                        org.junit.jupiter.api.Assertions.assertDoesNotThrow(()->subject.score(true));
                    }
                }
                """);
        assertEquals(1L,report.weak());assertEquals(0L,report.uncertain());
    }
    public void testReceiverFieldQueryObservesActualState(){
        var r=context();r.getMethodModel().setClassName("Subject");r.getMethodModel().setReturnType("void");
        var report=TestQualityAnalyzer.assess(r,"""
                class X {
                    Subject subject;
                    @org.junit.jupiter.api.Test void t() {
                        this.subject.score("input");
                        org.junit.jupiter.api.Assertions.assertEquals("ok",this.subject.snapshot());
                    }
                }
                """);
        assertEquals(1L,report.checked());assertEquals(0L,report.uncertain());
    }

    public void testTargetCallMustBindToTheBusinessType() {
        var result = context();
        result.getMethodModel().setPackageName("api");
        result.getMethodModel().setClassName("Subject");
        result.getMethodModel().setMethodName("get");
        String test = "package tests; import api.Subject; class X { @org.junit.jupiter.api.Test void t() { "
                + "var subject = new Subject(); org.junit.jupiter.api.Assertions.assertEquals(1, subject.get()); } }";
        assertEquals(1L, TestQualityAnalyzer.assess(result, test).checked());
        assertEquals(0L, TestQualityAnalyzer.assess(result, test.replace("import api.Subject", "import other.Subject")).checked());
        assertEquals(0L, TestQualityAnalyzer.assess(result, test.replace("subject.get()", "java.util.List.of(1).get(0)")).checked());
        assertEquals(0L, TestQualityAnalyzer.assess(result, test.replace("var subject = new Subject()", "var subject = java.util.List.of(1)")
                .replace("subject.get()", "subject.get(0)")).checked());
        assertEquals(0L, TestQualityAnalyzer.assess(result, test.replace("import api.Subject;", "class Subject { int get() {return 1;} }")).checked());
    }

    public void testSameOwnerOverloadNeedsMatchingArgumentsOrStaysUnconfirmed() {
        String source = "package api; public class Score { public int score(int i){return i;} "
                + "public int score(String s){return 7;} public int score(){return 0;} }";
        var result = new GenerationResult();
        var target = new com.casc.unittestagent.parser.JavaSourceAnalyzer().analyze(source, "score");
        result.setMethodModel(target);
        assertEquals("int", target.getParameters().get(0).getType());
        String test = "package api; class T { @org.junit.jupiter.api.Test void t(){ var receiver = new Score(); "
                + "int actual = receiver.score(7); org.junit.jupiter.api.Assertions.assertEquals(7, actual); } }";
        assertEquals(1L, TestQualityAnalyzer.assess(result, test).checked());
        for (String other : List.of("receiver.score(\"seven\")", "receiver.score()", "receiver.score(valueFromHelper())")) {
            var analysis = TestQualityAnalyzer.assess(result, test.replace("receiver.score(7)", other));
            assertEquals(other, 0L, analysis.checked());
            assertEquals(other, 1L, analysis.uncertain());
        }
        result.setClassMethodSignatures(List.of("score(String s)", "score(int i)", "score()"));
        assertEquals(1L, TestQualityAnalyzer.assess(result, test.replace("receiver.score(7)", "receiver.score()")).checked());
    }
    public void testUnsupportedBranchesRemainVisibleDespiteNoExecutableScene(){
        var r=context();var scene=new TestScenario();scene.setType("BRANCH_REASON");scene.setEnabled(false);scene.setDescription("分支 L4 暂不能静态求解：nested.isReady()");r.setScenarios(List.of(scene));
        var report=TestQualityAnalyzer.assess(r,"class X{}");assertEquals(1,report.planningGaps().size());
    }
    public void testUnfinishedSelectedSceneRemainsVisibleSeparatelyFromPassingCode(){
        var r=context();var scene=new TestScenario();scene.setScenarioId("pending");scene.setMethodNameEn("edge");r.setScenarios(List.of(scene));
        r.getIncrementalReport().setEnabled(true);r.getIncrementalReport().setRequested(List.of("pending"));
        assertTrue(TestQualityAnalyzer.assess(r,"class X{}").planningGaps().stream().anyMatch(s->s.contains("edge")));
    }
    public void testReflectionLifecycleHelperPreservesTheObservedReceiverIdentity(){
        var r=context();r.getMethodModel().setClassName("Score");r.getMethodModel().setReturnType("void");
        String code="""
                class X {
                    void invoke(Score po) throws Exception {
                        java.lang.reflect.Method m=Score.class.getDeclaredMethod("score");
                        m.setAccessible(true);m.invoke(po);
                    }
                    @org.junit.jupiter.api.Test void t() throws Exception {
                        Score po=new Score();invoke(po);
                        var actual=po.getUpdateTime();
                        org.junit.jupiter.api.Assertions.assertNotNull(actual);
                    }
                }
                """;
        assertEquals(1L,TestQualityAnalyzer.assess(r,code).checked());
        assertEquals(0L,TestQualityAnalyzer.assess(r,code.replace("m.invoke(po)","m.invoke(new Score())")).checked());
        assertEquals(0L,TestQualityAnalyzer.assess(r,code.replace("Score.class.getDeclaredMethod","Other.class.getDeclaredMethod")).checked());
        assertEquals(0L,TestQualityAnalyzer.assess(r,code.replace("m.setAccessible(true);m.invoke(po);","if(false){m.invoke(po);}")).checked());
        assertEquals(0L,TestQualityAnalyzer.assess(r,code.replace("m.setAccessible(true);m.invoke(po);","Runnable r=()->{m.invoke(po);};")).checked());
        assertEquals(0L,TestQualityAnalyzer.assess(r,code.replace("Score po=new Score();invoke(po);\n        var actual=po.getUpdateTime();","Score po=new Score();var actual=po.getUpdateTime();invoke(po);")).checked());
    }
    public void testAssertionBeforeActDoesNotProveAnEffectAndDeferredQueryGapStaysVisible(){
        assertEquals(0L,check("Score s=new Score();assertNotNull(s.value());s.score(true);").checked());
        var r=context();r.getMethodModel().setMethodBodyText("{ Specification<PO> spec=(root,q,cb)->cb.equal(root.get(\"deleted\"),0);return repository.findAll(spec); }");
        assertTrue(TestQualityAnalyzer.assess(r,"class X{}").planningGaps().stream().anyMatch(s->s.contains("toPredicate")));
    }
}
