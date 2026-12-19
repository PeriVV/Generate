package com.casc.unittestagent.coverage;

import com.casc.unittestagent.generator.JUnitMockitoTestGenerator;
import com.casc.unittestagent.generator.MockStrategyPlanner;
import com.casc.unittestagent.generator.TestDataGenerator;
import com.casc.unittestagent.generator.TestScenarioPlanner;
import com.casc.unittestagent.model.TestStrategySelection;
import com.casc.unittestagent.parser.JavaSourceAnalyzer;
import org.junit.Test;

import java.nio.file.Files;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

/** Compile and run generated tests against the locally prepared Apache Commons Codec classes. */
public class CharacterDigitCommonsCodecTest {
    @Test
    public void testHexToDigitCoversBothOutcomesEvenWithReversedRandomCandidates() throws Exception {
        var fixture = OpenSourceMatrixCases.all().stream()
                .filter(c -> c.repo.equals("commons-codec")).findFirst().orElseThrow();
        assumeTrue("尚未准备 Commons Codec 编译产物和 classpath", fixture.isPrepared());
        String source = Files.readString(fixture.sourcePathFile());
        var target = LocalCoverageClosureSupport.method(source, fixture.methodDeclaration);
        var method = new JavaSourceAnalyzer().analyze(source, target.getMethodName(), target.getSourceStartLine());
        new TestDataGenerator().enrich(method);
        var character = method.getParameters().get(0);
        character.setNormalValues(List.of("'Z'"));
        character.setBoundaryValues(List.of("'!'"));
        character.setInvalidValues(List.of("'5'"));
        var scenarios = new TestScenarioPlanner().plan(method, TestStrategySelection.defaults());
        var mocks = new MockStrategyPlanner().plan(method, scenarios);
        var generated = new JUnitMockitoTestGenerator().generate(method, scenarios, mocks);
        String code = generated.getContent();
        String testClass = generated.getPackageName() + "." + generated.getClassName();
        for (int digit : List.of(0, 10, 15))
            assertTrue(code, code.contains("assertEquals(" + digit + ", result)"));
        assertTrue(code, code.contains("assertThrows(DecoderException.class"));

        var dependencies = LocalCoverageClosureSupport.dependencies(fixture.classpathFilePath());
        var root = Files.createTempDirectory("unitmind-character-digit-");
        try {
            var classes = root.resolve("classes");
            LocalCoverageClosureSupport.copyTree(fixture.classesPath(), classes);
            var testFile = root.resolve(testClass.replace('.', '/') + ".java");
            Files.createDirectories(testFile.getParent());
            Files.writeString(testFile, code);
            LocalCoverageClosureSupport.compile(testFile, classes, dependencies);
            var run = LocalCoverageClosureSupport.execute(root, classes, dependencies, source,
                    method, testClass, fixture.targetClass);
            var result = run.getSnapshot();
            String details = LocalCoverageClosureSupport.details(run);
            assertFalse(details, run.isEnvironmentError());
            assertTrue(details, result.getExecution().isFullySuccessful());
            assertEquals(4, result.getExecution().getSucceeded());
            assertEquals(2, result.getBranch().getCovered());
            assertEquals(0, result.getBranch().getMissed());
            assertTrue(result.getLine().getTotal() > 0);
            assertEquals(0, result.getLine().getMissed());
            System.out.println(testClass + " " + LocalCoverageClosureSupport.metric(result));
        } finally {
            CompiledTestArtifact.deleteRecursively(root);
        }
    }
}
