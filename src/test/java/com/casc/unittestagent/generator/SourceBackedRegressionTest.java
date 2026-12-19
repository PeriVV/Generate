package com.casc.unittestagent.generator;

import com.casc.unittestagent.evaluation.FixtureExecutor;
import com.casc.unittestagent.model.*;
import com.casc.unittestagent.parser.JavaSourceAnalyzer;
import com.casc.unittestagent.validation.TestQualityAnalyzer;
import junit.framework.TestCase;
import java.nio.file.Files;
import java.util.*;

public class SourceBackedRegressionTest extends TestCase {
    public void testUninvokedSupplierDoesNotProduceAnExceptionExpectation() throws Exception {
        String source = """
                class Quote {
                    static int price(int n) {
                        java.util.function.IntSupplier later = () -> {
                            if (n < 0) throw new IllegalArgumentException();
                            return n;
                        };
                        return 7;
                    }
                }
                """;
        var method = new JavaSourceAnalyzer().analyze(source, "price");
        new TestDataGenerator().enrich(method);
        var scenarios = new TestScenarioPlanner().plan(method, TestStrategySelection.defaults());
        var generator = new JUnitMockitoTestGenerator();
        generator.setMockitoAvailable(false);
        String code = generator.generate(method, scenarios, new MockStrategy()).getContent();
        assertFalse(code, code.contains("assertThrows("));
        var execution = FixtureExecutor.run(code.replace("QuoteTest", "FixtureTest") + "\n" + source,
                Files.createTempDirectory("deferred-supplier-test-"));
        assertTrue(execution.evidence(), execution.green());
    }

    public void testGeneratedChecksDetectWrongReturnsAcrossBothBooleanPaths() throws Exception {
        String source="class Eligibility { static int score(boolean premium){if(premium)return 2;return 1;} }";
        var method=new JavaSourceAnalyzer().analyze(source,"score");new TestDataGenerator().enrich(method);
        var scenes=new TestScenarioPlanner().plan(method,TestStrategySelection.defaults());var generator=new JUnitMockitoTestGenerator();generator.setMockitoAvailable(false);
        String code=generator.generate(method,scenes,new MockStrategy()).getContent();var context=new GenerationResult();context.setMethodModel(method);
        assertTrue(code,code.contains("assertEquals"));assertEquals(0L,TestQualityAnalyzer.assess(context,code).weak());
        String test=code.replace("EligibilityTest","FixtureTest");
        var original=FixtureExecutor.run(test+"\n"+source,Files.createTempDirectory("source-regression-original-"));
        var mutated=FixtureExecutor.run(test+"\n"+source.replace("return 2","return 99").replace("return 1","return -99"),Files.createTempDirectory("source-regression-mutant-"));
        assertTrue(original.evidence(),original.green());assertTrue(mutated.evidence(),mutated.failed()>0);assertEquals(original.found(),mutated.found());
    }
    public void testUnsupportedSourceNeverInventsExpectation(){
        var method=new JavaSourceAnalyzer().analyze("class C{static int score(boolean b){return external.call(b);}}","score");
        assertTrue(SourceBackedExpectedValue.expected(method,Map.of("b","true")).isEmpty());
    }
    public void testSelectedLiteralPathStringNullAndUnknownGuard(){
        var analyzer=new JavaSourceAnalyzer();
        var method=analyzer.analyze("class C{static String score(String s){if(s==null)return null;if(s.isEmpty())return \"empty\";return s.trim();}}","score");
        assertEquals(Optional.of("null"),SourceBackedExpectedValue.expected(method,Map.of("s","null")));
        assertEquals(Optional.of("\"empty\""),SourceBackedExpectedValue.expected(method,Map.of("s","\"\"")));
        assertEquals(Optional.of("\"ok\""),SourceBackedExpectedValue.expected(method,Map.of("s","\" ok \"")));
        assertTrue(SourceBackedExpectedValue.expected(method,Map.of("s","unknown()")).isEmpty());
    }
}
