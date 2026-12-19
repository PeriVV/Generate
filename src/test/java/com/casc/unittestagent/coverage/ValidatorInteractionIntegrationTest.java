package com.casc.unittestagent.coverage;

import com.casc.unittestagent.generator.ClasspathTypeProbe;
import com.casc.unittestagent.generator.JUnitMockitoTestGenerator;
import com.casc.unittestagent.generator.MockSetupPreview;
import com.casc.unittestagent.generator.MockStrategyPlanner;
import com.casc.unittestagent.generator.TestDataGenerator;
import com.casc.unittestagent.generator.TestScenarioPlanner;
import com.casc.unittestagent.model.GeneratedTestFile;
import com.casc.unittestagent.model.GenerationResult;
import com.casc.unittestagent.model.TestStrategySelection;
import com.casc.unittestagent.parser.JavaSourceAnalyzer;
import com.casc.unittestagent.validation.TestQualityAnalyzer;
import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;

import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

/** PetClinic's void validator can finish normally even when a required rejection is missing. */
public class ValidatorInteractionIntegrationTest {
    @Test
    public void generatedTestsDetectMissingBirthDateRejection() throws Exception {
        var fixture = OpenSourceMatrixCases.all().stream()
                .filter(c -> c.repo.equals("spring-petclinic")).findFirst().orElseThrow();
        assumeTrue("尚未准备 Spring PetClinic 编译产物和 classpath", fixture.isPrepared());
        String source = Files.readString(fixture.sourcePathFile());
        var target = LocalCoverageClosureSupport.method(source, fixture.methodDeclaration);
        var method = new JavaSourceAnalyzer().analyze(source, target.getMethodName(), target.getSourceStartLine());
        var dependencies = LocalCoverageClosureSupport.dependencies(fixture.classpathFilePath());
        var classpath = new ArrayList<>(dependencies);
        classpath.add(fixture.classesPath().toFile());
        var symbols = OpenSourceRuleGenerationPipelineTest.collaboratorSymbols(method, fixture, classpath);
        new TestDataGenerator().enrich(method);
        var scenarios = new TestScenarioPlanner().plan(method, TestStrategySelection.defaults(), symbols);
        var executable = scenarios.stream().filter(s -> s.isEnabled() && !s.isRequiresModelPlanning())
                .filter(s -> s.getType() != null && !s.getType().endsWith("_REASON")).toList();
        var strategy = new MockStrategyPlanner().plan(method, executable);
        var generator = new JUnitMockitoTestGenerator();
        generator.setTypeInstantiabilityProbe(ClasspathTypeProbe.from(classpath));
        var generated = generator.generate(method, scenarios, strategy, symbols);
        var context = new GenerationResult();
        context.setMethodModel(method);
        context.setSymbolSnapshot(symbols);
        context.setMockStrategy(strategy);
        context.setScenarios(scenarios);
        String preview = MockSetupPreview.describe(context);
        export(generated, preview);
        assertTrue(preview, preview.contains("rejectValue") && preview.contains("birthDate"));
        assertInteractionChecks(generated.getContent());
        var quality = TestQualityAnalyzer.assess(context, generated.getContent());
        assertEquals(quality.findings().toString(), executable.size(), quality.checked());

        String testClass = generated.getPackageName() + "." + generated.getClassName();
        Path root = Files.createTempDirectory("unitmind-validator-");
        try {
            Path original = root.resolve("original");
            Path classes = original.resolve("classes");
            LocalCoverageClosureSupport.copyTree(fixture.classesPath(), classes);
            Path testFile = root.resolve("source").resolve(testClass.replace('.', '/') + ".java");
            Files.createDirectories(testFile.getParent());
            Files.writeString(testFile, generated.getContent());
            LocalCoverageClosureSupport.compile(testFile, classes, dependencies);

            // Reuse the exact same compiled tests. The runner removes its own sandbox after each run.
            Path mutant = root.resolve("mutant");
            Path mutantClasses = mutant.resolve("classes");
            LocalCoverageClosureSupport.copyTree(classes, mutantClasses);
            var run = LocalCoverageClosureSupport.execute(original, classes, dependencies, source, method,
                    testClass, fixture.targetClass);
            var snapshot = run.getSnapshot();
            var execution = snapshot.getExecution();
            String details = LocalCoverageClosureSupport.details(run) + "\n" + LocalCoverageClosureSupport.metric(snapshot);
            System.out.println(testClass + " " + execution.getSucceeded() + "/" + execution.getFound()
                    + " " + LocalCoverageClosureSupport.metric(snapshot));
            assertFalse(details, run.isEnvironmentError());
            assertTrue(details, execution.getFound() >= 6);
            assertEquals(details, executable.size(), execution.getFound());
            assertTrue(details, execution.isFullySuccessful());
            assertEquals(details, 10, snapshot.getBranch().getCovered());
            assertEquals(details, 0, snapshot.getBranch().getMissed());
            assertEquals(details, 0, snapshot.getLine().getMissed());

            String changed = source.replace("errors.rejectValue(\"birthDate\", REQUIRED, REQUIRED);", "");
            assertNotEquals("PetValidator 的出生日期校验已变化，请核对变异位置", source, changed);
            var changedTarget = new JavaSourceAnalyzer().analyze(changed, method.getMethodName(), method.getSourceStartLine());
            Path validator = Files.writeString(mutant.resolve(fixture.sourcePathFile().getFileName()), changed);
            LocalCoverageClosureSupport.compile(validator, mutantClasses, dependencies);
            var control = LocalCoverageClosureSupport.execute(mutant, mutantClasses, dependencies, changed, changedTarget,
                    testClass, fixture.targetClass);
            var rejected = control.getSnapshot().getExecution();
            String evidence = LocalCoverageClosureSupport.details(control);
            assertFalse(evidence, control.isEnvironmentError());
            assertEquals(evidence, execution.getFound(), rejected.getFound());
            assertTrue(evidence, rejected.getFailed() > 0);
            assertTrue(evidence, rejected.getSucceeded() > 0);
            assertEquals(evidence, rejected.getFound(), rejected.getFailed() + rejected.getSucceeded());
            assertTrue(evidence, evidence.contains("birthDate") && evidence.contains("rejectValue")
                    && (evidence.contains("Wanted but not invoked") || evidence.contains("WantedButNotInvoked")));
            System.out.println("仅去掉出生日期错误登记后，" + rejected.getFailed() + " 个测试检测到缺少 rejectValue 调用。");
        } finally {
            CompiledTestArtifact.deleteRecursively(root);
        }
    }

    private void assertInteractionChecks(String code) {
        var checks = new HashSet<String>();
        boolean acceptsValidInput = false;
        for (var test : StaticJavaParser.parse(code).findAll(MethodDeclaration.class)) {
            if (test.getAnnotationByName("Test").isEmpty()) continue;
            var calls = test.findAll(MethodCallExpr.class);
            var validate = calls.stream().filter(c -> c.getNameAsString().equals("validate")).findFirst().orElseThrow();
            String errors = validate.getArgument(1).toString();
            var end = calls.stream().filter(c -> c.getNameAsString().equals("verifyNoMoreInteractions")
                    && c.getArguments().size() == 1 && c.getArgument(0).toString().equals(errors)).findFirst().orElseThrow();
            assertTrue(test.toString(), validate.getBegin().orElseThrow().isBefore(end.getBegin().orElseThrow()));
            int expectedCalls = 0;
            for (var call : calls) {
                if (!call.getNameAsString().equals("rejectValue")) continue;
                assertEquals(test.toString(), "verify(" + errors + ")", call.getScope().orElseThrow().toString());
                assertTrue(test.toString(), call.getArguments().size() == 2 || call.getArguments().size() == 3);
                assertTrue(test.toString(), validate.getBegin().orElseThrow().isBefore(call.getBegin().orElseThrow()));
                assertTrue(test.toString(), call.getBegin().orElseThrow().isBefore(end.getBegin().orElseThrow()));
                checks.add(call.getArgument(0).asStringLiteralExpr().asString() + "/"
                        + call.getArgument(1).asStringLiteralExpr().asString());
                expectedCalls++;
            }
            if (expectedCalls == 0) acceptsValidInput = true;
        }
        assertTrue(code, acceptsValidInput);
        assertEquals(code, Set.of("name/required", "name/size", "type/required", "birthDate/required"), checks);
    }

    private void export(GeneratedTestFile generated, String preview) throws Exception {
        String output = System.getProperty("unitmind.test.generatedSourceDirectory", "");
        if (output.isBlank()) return;
        var directory = Files.createDirectories(Path.of(output));
        Files.writeString(directory.resolve(generated.getClassName() + ".java"), generated.getContent());
        Files.writeString(directory.resolve("validator-preview.txt"), preview);
    }
}
