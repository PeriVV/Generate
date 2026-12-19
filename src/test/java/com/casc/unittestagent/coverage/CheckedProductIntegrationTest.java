package com.casc.unittestagent.coverage;

import com.casc.unittestagent.generator.ClasspathTypeProbe;
import com.casc.unittestagent.generator.JUnitMockitoTestGenerator;
import com.casc.unittestagent.generator.MockStrategyPlanner;
import com.casc.unittestagent.generator.TestDataGenerator;
import com.casc.unittestagent.generator.TestScenarioPlanner;
import com.casc.unittestagent.model.TestStrategySelection;
import com.casc.unittestagent.parser.JavaSourceAnalyzer;
import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

/** Compile and execute the generated tests against the locally built OSS artifacts. */
public class CheckedProductIntegrationTest {
    @Test
    public void bothSignedLimitsInJodaTime() throws Exception {
        verify("joda-time", 6, List.of("assertEquals(-42, result)", "assertEquals(-2147483648, result)",
                "assertEquals(2147483647, result)", "assertThrows(ArithmeticException.class"));
    }

    @Test
    public void guavaDistinguishesArgumentChecksFromArraySizeOverflow() throws Exception {
        verify("guava", 8, List.of("assertEquals(\"ababab\", result)", "assertEquals(\"ab\", result)",
                "assertEquals(\"\", result)", "assertThrows(IllegalArgumentException.class",
                "assertThrows(NullPointerException.class", "assertThrows(ArrayIndexOutOfBoundsException.class"));
    }

    private void verify(String repo, int minimum, List<String> expectedCode) throws Exception {
        var fixture = OpenSourceMatrixCases.all().stream().filter(c -> c.repo.equals(repo)).findFirst().orElseThrow();
        assumeTrue("尚未准备 " + repo + " 编译产物和 classpath", fixture.isPrepared());
        String source = Files.readString(fixture.sourcePathFile());
        var target = LocalCoverageClosureSupport.method(source, fixture.methodDeclaration);
        var method = new JavaSourceAnalyzer().analyze(source, target.getMethodName(), target.getSourceStartLine());
        var dependencies = LocalCoverageClosureSupport.dependencies(fixture.classpathFilePath());
        var classpath = new ArrayList<>(dependencies);
        classpath.add(fixture.classesPath().toFile());
        var symbols = OpenSourceRuleGenerationPipelineTest.collaboratorSymbols(method, fixture, classpath);
        new TestDataGenerator().enrich(method);
        method.getParameters().get(1).setNormalValues(List.of("-100"));
        method.getParameters().get(1).setBoundaryValues(List.of("-100"));
        var scenarios = new TestScenarioPlanner().plan(method, TestStrategySelection.defaults(), symbols);
        var generator = new JUnitMockitoTestGenerator();
        generator.setMockitoAvailable(false);
        generator.setTypeInstantiabilityProbe(ClasspathTypeProbe.from(classpath));
        var strategy = new MockStrategyPlanner().plan(method, scenarios);
        var generated = generator.generate(method, scenarios, strategy, symbols);
        String code = generated.getContent();
        for (var expected : expectedCode) assertTrue(code, code.contains(expected));
        assertFalse(code, code.contains("= -100;"));

        String testClass = generated.getPackageName() + "." + generated.getClassName();
        Path root = Files.createTempDirectory("unitmind-checked-product-");
        try {
            Path classes = root.resolve("classes");
            LocalCoverageClosureSupport.copyTree(fixture.classesPath(), classes);
            Path testFile = root.resolve("source").resolve(testClass.replace('.', '/') + ".java");
            Files.createDirectories(testFile.getParent());
            Files.writeString(testFile, code);
            LocalCoverageClosureSupport.compile(testFile, classes, dependencies);
            var run = LocalCoverageClosureSupport.execute(root, classes, dependencies, source, method, testClass, fixture.targetClass);
            var snapshot = run.getSnapshot();
            var execution = snapshot.getExecution();
            String details = LocalCoverageClosureSupport.details(run) + "\n" + LocalCoverageClosureSupport.metric(snapshot);
            System.out.println(testClass + " " + execution.getSucceeded() + "/" + execution.getFound()
                    + " " + LocalCoverageClosureSupport.metric(snapshot));
            assertFalse(details, run.isEnvironmentError());
            assertTrue(details, execution.getFound() >= minimum);
            assertEquals(details, scenarios.size(), execution.getFound());
            assertTrue(details, execution.isFullySuccessful());
            assertTrue(details, snapshot.getLine().getCovered() > 0 && snapshot.getBranch().getCovered() > 0);
            assertEquals(details, 0, snapshot.getLine().getMissed());
            assertEquals(details, 0, snapshot.getBranch().getMissed());
            String output = System.getProperty("unitmind.test.generatedSourceDirectory", "");
            if (!output.isBlank()) Files.writeString(Files.createDirectories(Path.of(output))
                    .resolve(generated.getClassName() + ".java"), code);
        } finally {
            CompiledTestArtifact.deleteRecursively(root);
        }
    }
}
