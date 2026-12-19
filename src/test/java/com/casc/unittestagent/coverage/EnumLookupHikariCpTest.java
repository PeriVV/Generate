package com.casc.unittestagent.coverage;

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

import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

/** Exercise name, numeric, null and both rejection paths using the actual enum from HikariCP's classpath. */
public class EnumLookupHikariCpTest {
    @Test
    public void coversTransactionIsolationWithoutHardcodedIds() throws Exception {
        var fixture = OpenSourceMatrixCases.all().stream().filter(c -> c.repo.equals("HikariCP")).findFirst().orElseThrow();
        assumeTrue("尚未准备 HikariCP 编译产物和 classpath", fixture.isPrepared());
        String source = Files.readString(fixture.sourcePathFile());
        var target = LocalCoverageClosureSupport.method(source, fixture.methodDeclaration);
        var method = new JavaSourceAnalyzer().analyze(source, target.getMethodName(), target.getSourceStartLine());
        var dependencies = LocalCoverageClosureSupport.dependencies(fixture.classpathFilePath());
        var classpath = new ArrayList<>(dependencies);
        classpath.add(fixture.classesPath().toFile());
        var symbols = OpenSourceRuleGenerationPipelineTest.collaboratorSymbols(method, fixture, classpath);
        new TestDataGenerator().enrich(method);
        var scenarios = new TestScenarioPlanner().plan(method, TestStrategySelection.defaults(), symbols);
        var mocks = new MockStrategyPlanner().plan(method, scenarios);
        var file = new JUnitMockitoTestGenerator().generate(method, scenarios, mocks, symbols);
        String code = file.getContent();
        assertTrue(code, code.contains("assertEquals(IsolationLevel.") && code.contains(".getLevelId(), result)"));
        assertTrue(code, code.contains("Integer.toString(IsolationLevel.") && code.contains("IsolationLevel.values()"));
        assertTrue(code, code.contains("assertEquals(-1, result)"));
        assertEquals(code, 2, code.split("assertThrows\\(IllegalArgumentException.class", -1).length - 1);

        String testClass = file.getPackageName() + "." + file.getClassName();
        var root = Files.createTempDirectory("unitmind-hikari-enum-");
        try {
            var classes = root.resolve("classes");
            LocalCoverageClosureSupport.copyTree(fixture.classesPath(), classes);
            var testFile = root.resolve(testClass.replace('.', '/') + ".java");
            Files.createDirectories(testFile.getParent());
            Files.writeString(testFile, code);
            LocalCoverageClosureSupport.compile(testFile, classes, dependencies);
            var run = LocalCoverageClosureSupport.execute(root, classes, dependencies, source, method, testClass, fixture.targetClass);
            String details = LocalCoverageClosureSupport.details(run);
            var snapshot = run.getSnapshot();
            assertFalse(details, run.isEnvironmentError());
            assertTrue(details, snapshot.getExecution().isFullySuccessful());
            assertEquals(details, 5, snapshot.getExecution().getSucceeded());
            assertEquals(details, 6, snapshot.getBranch().getCovered());
            assertEquals(details, 0, snapshot.getBranch().getMissed());
            assertTrue(details, snapshot.getLine().getTotal() > 0);
            assertEquals(details, 0, snapshot.getLine().getMissed());
            System.out.println(testClass + " " + LocalCoverageClosureSupport.metric(snapshot));
            String output = System.getProperty("unitmind.test.generatedSourceDirectory", "");
            if (!output.isBlank()) Files.writeString(Files.createDirectories(Path.of(output))
                    .resolve(file.getClassName() + ".java"), code);
        } finally {
            CompiledTestArtifact.deleteRecursively(root);
        }
    }
}
