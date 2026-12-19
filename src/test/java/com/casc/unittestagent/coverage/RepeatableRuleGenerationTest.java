package com.casc.unittestagent.coverage;

import com.casc.unittestagent.generator.ClasspathTypeProbe;
import com.casc.unittestagent.generator.JUnitMockitoTestGenerator;
import com.casc.unittestagent.generator.MockSetupPreview;
import com.casc.unittestagent.generator.MockStrategyPlanner;
import com.casc.unittestagent.generator.TestDataGenerator;
import com.casc.unittestagent.generator.TestDataRangeConfigManager;
import com.casc.unittestagent.generator.TestScenarioPlanner;
import com.casc.unittestagent.model.GenerationResult;
import com.casc.unittestagent.model.MethodModel;
import com.casc.unittestagent.model.ProjectSymbolSnapshot;
import com.casc.unittestagent.model.TestStrategySelection;
import com.casc.unittestagent.parser.JavaSourceAnalyzer;
import com.casc.unittestagent.util.CodeFingerprint;
import org.junit.Test;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;
import static org.junit.Assume.assumeFalse;

/** Compare the full default planning path without compiling or executing the generated tests. */
public class RepeatableRuleGenerationTest {
    @Test
    public void sameSourceAndConfigurationProduceTheSameInputsCodeAndPreview() throws Exception {
        var cases = prepared();
        assumeFalse("尚未准备开源矩阵编译产物和 classpath", cases.isEmpty());
        var saved = TestDataRangeConfigManager.getConfigs();
        var worker = Executors.newSingleThreadExecutor();
        try {
            TestDataRangeConfigManager.resetToDefault();
            var shared = new Pipeline();
            var models = new TreeMap<String, Inputs>();
            var baseline = new TreeMap<String, Snapshot>();
            for (var fixture : cases) {
                var inputs = load(fixture);
                String name = key(fixture);
                models.put(name, inputs);
                baseline.put(name, shared.generate(inputs));
            }
            var reverse = new ArrayList<>(cases);
            Collections.reverse(reverse);
            var fresh = worker.submit(() -> generateFresh(reverse));
            for (var fixture : reverse) {
                String name = key(fixture);
                compare(name + " 重用模型", baseline.get(name), shared.generate(models.get(name)));
            }
            var otherThread = fresh.get(90, TimeUnit.SECONDS);
            for (String name : baseline.keySet())
                compare(name + " 新线程与新对象", baseline.get(name), otherThread.get(name));
            assertEquals("独立 JVM 的参数、场景、代码或预览发生变化", manifest(baseline), otherProcess());
            System.out.println("跨调用顺序、线程、独立 JVM 复核 " + cases.size() + " 个开源方法的默认规则输出。");
        } finally {
            worker.shutdownNow();
            TestDataRangeConfigManager.updateConfigs(saved);
        }
    }

    private static void compare(String label, Snapshot expected, Snapshot actual) {
        assertEquals(label + " 参数", expected.parameters(), actual.parameters());
        assertEquals(label + " 场景", expected.scenarios(), actual.scenarios());
        assertEquals(label + " 代码", expected.code(), actual.code());
        assertEquals(label + " 预览", expected.preview(), actual.preview());
    }

    private static List<OpenSourceMatrixCases.Case> prepared() {
        return OpenSourceMatrixCases.all().stream().filter(OpenSourceMatrixCases.Case::isPrepared).toList();
    }

    private static String key(OpenSourceMatrixCases.Case fixture) {
        return fixture.repo + " " + fixture.targetClass + "#" + fixture.methodDeclaration;
    }

    private static Map<String, Snapshot> generateFresh(List<OpenSourceMatrixCases.Case> cases) throws Exception {
        var results = new TreeMap<String, Snapshot>();
        for (var fixture : cases) results.put(key(fixture), new Pipeline().generate(load(fixture)));
        return results;
    }

    private record Inputs(MethodModel method, ProjectSymbolSnapshot symbols, List<File> classpath) {}
    private record Snapshot(String parameters, String scenarios, String code, String preview) {}

    private static Inputs load(OpenSourceMatrixCases.Case fixture) throws Exception {
        String source = Files.readString(fixture.sourcePathFile());
        var target = LocalCoverageClosureSupport.method(source, fixture.methodDeclaration);
        var method = new JavaSourceAnalyzer().analyze(source, target.getMethodName(), target.getSourceStartLine());
        var classpath = LocalCoverageClosureSupport.dependencies(fixture.classpathFilePath());
        classpath.add(fixture.classesPath().toFile());
        var symbols = OpenSourceRuleGenerationPipelineTest.collaboratorSymbols(method, fixture, classpath);
        return new Inputs(method, symbols, classpath);
    }

    private static final class Pipeline {
        private final TestDataGenerator data = new TestDataGenerator();
        private final TestScenarioPlanner planner = new TestScenarioPlanner();
        private final MockStrategyPlanner mocks = new MockStrategyPlanner();
        private final JUnitMockitoTestGenerator generator = new JUnitMockitoTestGenerator();

        Snapshot generate(Inputs inputs) {
            var method = inputs.method();
            data.enrich(method);
            var parameters = new StringBuilder();
            for (var p : method.getParameters()) parameters.append(p.getName()).append(" ")
                    .append(p.getNormalValues()).append(" ").append(p.getBoundaryValues()).append(" ")
                    .append(p.getInvalidValues()).append("\n");
            var scenarios = planner.plan(method, TestStrategySelection.defaults(), inputs.symbols());
            var executable = scenarios.stream().filter(s -> s.isEnabled() && !s.isRequiresModelPlanning())
                    .filter(s -> s.getType() != null && !s.getType().endsWith("_REASON")).toList();
            assertFalse(method.getMethodId(), executable.isEmpty());
            var strategy = mocks.plan(method, executable);
            generator.setTypeInstantiabilityProbe(ClasspathTypeProbe.from(inputs.classpath()));
            String code = generator.generate(method, scenarios, strategy, inputs.symbols()).getContent();
            assertTrue(method.getMethodId(), code.contains("@Test"));
            var context = new GenerationResult();
            context.setMethodModel(method);
            context.setSymbolSnapshot(inputs.symbols());
            context.setMockStrategy(strategy);
            context.setScenarios(scenarios);
            var planned = new StringBuilder();
            // Input maps and strategy sets have no contractual iteration order. Scenario order matters.
            for (var s : scenarios) planned.append(s.getType()).append(" ").append(s.getMethodNameEn())
                    .append(" ").append(s.isEnabled()).append(" ").append(s.isRequiresModelPlanning())
                    .append(" ").append(s.getStrategies().stream().sorted().toList())
                    .append(" ").append(new TreeMap<>(s.getInputValues())).append(" ").append(s.getInputExpressions())
                    .append(" ").append(s.getTargetConditions()).append(" ").append(s.getCoveredBranches())
                    .append(" ").append(s.getOracleEvidence()).append(" ").append(s.getExpectedAssertions()).append("\n");
            return new Snapshot(parameters.toString(), planned.toString(), code, MockSetupPreview.describe(context));
        }
    }

    /** A fresh JVM also changes the randomized iteration order of immutable sets and maps. */
    public static void main(String[] args) throws Exception {
        Files.writeString(Path.of(args[0]), manifest(generateFresh(prepared())));
    }

    private static String manifest(Map<String, Snapshot> results) {
        var lines = new StringBuilder();
        results.forEach((name, sample) -> lines.append(name).append(" ")
                .append(CodeFingerprint.sha256(sample.parameters())).append(" ")
                .append(CodeFingerprint.sha256(sample.scenarios())).append(" ")
                .append(CodeFingerprint.sha256(sample.code())).append(" ")
                .append(CodeFingerprint.sha256(sample.preview())).append("\n"));
        return lines.toString();
    }

    private static String otherProcess() throws Exception {
        Path root = Files.createTempDirectory("unitmind-repeatability-");
        try {
            Path manifest = root.resolve("results.txt"), log = root.resolve("child.log");
            String java = Path.of(System.getProperty("java.home"), "bin",
                    LocalCoverageClosureSupport.isWindows() ? "java.exe" : "java").toString();
            var command = new ProcessBuilder(java, "-cp", System.getProperty("java.class.path"),
                    RepeatableRuleGenerationTest.class.getName(), manifest.toString());
            var child = LongCommandLineLauncher.start(command.redirectErrorStream(true).redirectOutput(log.toFile()), root);
            try {
                assertTrue("独立 JVM 生成超时", child.waitFor(90, TimeUnit.SECONDS));
                assertEquals(Files.readString(log), 0, child.exitValue());
                return Files.readString(manifest);
            } finally {
                if (child.isAlive()) child.destroyForcibly();
            }
        } finally {
            CompiledTestArtifact.deleteRecursively(root);
        }
    }
}
