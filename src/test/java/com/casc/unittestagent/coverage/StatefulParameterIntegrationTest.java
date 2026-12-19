package com.casc.unittestagent.coverage;

import com.casc.unittestagent.generator.ClasspathTypeProbe;
import com.casc.unittestagent.generator.JUnitMockitoTestGenerator;
import com.casc.unittestagent.generator.MockSetupPreview;
import com.casc.unittestagent.generator.MockStrategyPlanner;
import com.casc.unittestagent.generator.TestDataGenerator;
import com.casc.unittestagent.generator.TestScenarioPlanner;
import com.casc.unittestagent.model.GenerationResult;
import com.casc.unittestagent.model.MethodModel;
import com.casc.unittestagent.model.TestStrategySelection;
import com.casc.unittestagent.parser.JavaSourceAnalyzer;
import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.NullLiteralExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import org.junit.Test;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

/** Run rule-generated tests against the real Jackson parser, including its mutable token cursor. */
public class StatefulParameterIntegrationTest {
    @Test
    public void testParseTypeWithRealTokenizer() throws Exception {
        var fixture = OpenSourceMatrixCases.all().stream()
                .filter(c -> c.repo.equals("jackson-databind")).findFirst().orElseThrow();
        assumeTrue("尚未准备 Jackson Databind 编译产物和 classpath", fixture.isPrepared());
        String source = Files.readString(fixture.sourcePathFile());
        var method = new JavaSourceAnalyzer().analyze(source, "parseType");
        var dependencies = LocalCoverageClosureSupport.dependencies(fixture.classpathFilePath());
        var classpath = new ArrayList<>(dependencies);
        classpath.add(fixture.classesPath().toFile());
        var symbols = OpenSourceRuleGenerationPipelineTest.collaboratorSymbols(method, fixture, classpath);
        new TestDataGenerator().enrich(method);
        var scenarios = new TestScenarioPlanner().plan(method, TestStrategySelection.defaults(), symbols);
        var strategy = new MockStrategyPlanner().plan(method, scenarios);
        var generator = new JUnitMockitoTestGenerator();
        generator.setTypeInstantiabilityProbe(ClasspathTypeProbe.from(classpath));
        var generated = generator.generate(method, scenarios, strategy, symbols);
        String code = generated.getContent();
        var context = new GenerationResult();
        context.setMethodModel(method);
        context.setSymbolSnapshot(symbols);
        context.setScenarios(scenarios);
        context.setMockStrategy(strategy);
        String preview = MockSetupPreview.describe(context);
        // A wildcard may be introduced by the IDE's optimize-imports action. Keep the same resolved API.
        String wildcardSource = source.replace("import com.fasterxml.jackson.databind.JavaType;",
                "import com.fasterxml.jackson.databind.*;");
        var wildcard = new JavaSourceAnalyzer().analyze(wildcardSource, "parseType");
        new TestDataGenerator().enrich(wildcard);
        var planned = new TestScenarioPlanner().plan(wildcard, TestStrategySelection.defaults(), symbols);
        var mocks = new MockStrategyPlanner().plan(wildcard, planned);
        var wildcardGenerator = new JUnitMockitoTestGenerator();
        wildcardGenerator.setTypeInstantiabilityProbe(ClasspathTypeProbe.from(classpath));
        assertEquals(code, wildcardGenerator.generate(wildcard, planned, mocks, symbols).getContent());
        String output = System.getProperty("unitmind.test.generatedSourceDirectory", "");
        if (!output.isBlank()) {
            Path directory = Files.createDirectories(Path.of(output));
            Files.writeString(directory.resolve(generated.getClassName() + ".java"), code);
            Files.writeString(directory.resolve("preview.txt"), preview);
        }

        String testClass = generated.getPackageName() + "." + generated.getClassName();
        var run = execute(fixture, source, method, dependencies, testClass, code);
        var snapshot = run.getSnapshot();
        var execution = snapshot.getExecution();
        String metric = LocalCoverageClosureSupport.metric(snapshot);
        String details = LocalCoverageClosureSupport.details(run) + "\n" + metric;
        System.out.println(testClass + " " + execution.getSucceeded() + "/" + execution.getFound() + " " + metric);
        assertFalse(details, run.isEnvironmentError());
        assertTrue(details, execution.isFullySuccessful());
        assertTrue(details, execution.getFound() >= 3);
        var factory = symbols.getTypes().stream()
                .filter(t -> t.getQualifiedName().equals(method.getPackageName() + ".TypeFactory"))
                .findFirst().orElseThrow();
        assertTrue(factory.getApiEvidence().toString(), factory.getMethods().stream().anyMatch(m ->
                m.isResolved() && "findClass".equals(m.getName())
                        && Set.of("COMPILED_CLASS", "PROJECT_SOURCE").contains(m.getEvidenceSource())
                        && Set.of(List.of("String"), List.of("java.lang.String")).contains(m.getParameterTypes())));
        assertTrue(factory.getApiEvidence().toString(), factory.getMethods().stream().anyMatch(m ->
                m.isResolved() && "_fromClass".equals(m.getName()) && "protected".equals(m.getVisibility())
                        && m.getParameterTypes().size() == 3 && "PROJECT_SOURCE".equals(m.getEvidenceSource())));
        assertTrue(preview, preview.contains("new TypeParser.MyTokenizer(") && preview.contains("IllegalArgumentException"));
        assertFalse(preview, preview.contains("mock(TypeParser.MyTokenizer.class)"));
        String negative = checkCasesAndReplaceEmptyTokenizer(code);
        assertTrue(details, snapshot.getLine().getCovered() >= 8);
        assertTrue(details, snapshot.getBranch().getCovered() >= 5);

        // Only change the generated test. Passing null forces a real NPE at tokens.hasMoreTokens().
        // A catch-all RuntimeException assertion could incorrectly accept this as a parse failure.
        var control = execute(fixture, source, method, dependencies, testClass, negative);
        var rejected = control.getSnapshot().getExecution();
        String failure = LocalCoverageClosureSupport.details(control);
        assertFalse(failure, control.isEnvironmentError());
        assertEquals(failure, execution.getFound(), rejected.getFound());
        assertEquals(failure, 1, rejected.getFailed());
        assertEquals(failure, execution.getFound() - 1, rejected.getSucceeded());
        assertTrue(failure, failure.contains("IllegalArgumentException") && failure.contains("NullPointerException"));
        System.out.println("空用例改传 null 后，IllegalArgumentException 断言拒绝了 NullPointerException。");
    }

    private CoverageRunResult execute(OpenSourceMatrixCases.Case fixture, String source, MethodModel method,
                                      List<File> dependencies, String testClass, String code) throws Exception {
        Path root = Files.createTempDirectory("unitmind-jackson-stateful-");
        try {
            Path classes = root.resolve("classes");
            LocalCoverageClosureSupport.copyTree(fixture.classesPath(), classes);
            Path testFile = root.resolve("source").resolve(testClass.replace('.', '/') + ".java");
            Files.createDirectories(testFile.getParent());
            Files.writeString(testFile, code);
            LocalCoverageClosureSupport.compile(testFile, classes, dependencies);
            return LocalCoverageClosureSupport.execute(root, classes, dependencies, source, method,
                    testClass, fixture.targetClass);
        } finally {
            CompiledTestArtifact.deleteRecursively(root);
        }
    }

    private String checkCasesAndReplaceEmptyTokenizer(String code) {
        var unit = StaticJavaParser.parse(code);
        boolean simple = false, separator = false, strong = false;
        MethodCallExpr empty = null;
        for (var test : unit.findAll(MethodDeclaration.class)) {
            if (test.getAnnotationByName("Test").isEmpty()) continue;
            var body = test.getBody().orElseThrow();
            var target = body.findFirst(MethodCallExpr.class, call -> call.getNameAsString().equals("parseType"))
                    .orElseThrow(() -> new AssertionError(body.toString()));
            var tokenizer = initializer(body, target.getArgument(0));
            assertTrue(body.toString(), tokenizer.isObjectCreationExpr());
            var constructor = tokenizer.asObjectCreationExpr();
            assertEquals(body.toString(), "MyTokenizer", constructor.getType().getNameAsString());
            var text = initializer(body, constructor.getArgument(0));
            assertTrue(body.toString(), text.isStringLiteralExpr());
            String input = text.asStringLiteralExpr().asString();
            if (input.isEmpty()) {
                var assertion = body.findFirst(MethodCallExpr.class, call ->
                        Set.of("assertThrows", "assertThrowsExactly").contains(call.getNameAsString())
                                && call.getArgument(1).findAll(MethodCallExpr.class).contains(target))
                        .orElseThrow(() -> new AssertionError(body.toString()));
                var type = assertion.getArgument(0).asClassExpr().getType().asString();
                assertTrue(body.toString(), Set.of("IllegalArgumentException", "java.lang.IllegalArgumentException").contains(type));
                empty = target;
                continue;
            }
            strong |= checksResult(body, target);
            if (!input.contains(",") && !input.contains(">") && !input.contains("<")) {
                simple = true;
                assertTrue(body.toString(), body.findAll(MethodCallExpr.class).stream().anyMatch(assertion ->
                        assertion.getNameAsString().equals("assertFalse")
                                && assertion.getArgument(0).toString().equals(target.getArgument(0) + ".hasMoreTokens()")));
            }
            if (input.contains(",") && !input.contains("<")) {
                separator = true;
                var remaining = body.findAll(MethodCallExpr.class).stream().filter(assertion ->
                                assertion.getNameAsString().equals("assertEquals") && assertion.getArguments().size() >= 2
                                && assertion.getArgument(0).isStringLiteralExpr()
                                && initializer(body, assertion.getArgument(1)).toString().equals(target.getArgument(0) + ".nextToken()"))
                        .map(assertion -> assertion.getArgument(0).asStringLiteralExpr().asString()).toList();
                assertEquals(body.toString(), List.of(",", input.substring(input.indexOf(',') + 1)), remaining);
            }
        }
        assertTrue("缺少单个标记输入\n" + code, simple);
        assertTrue("缺少目标方法返回值断言\n" + code, strong);
        assertTrue("缺少分隔符回退用例\n" + code, separator);
        assertNotNull(code, empty);
        empty.setArgument(0, new NullLiteralExpr());
        return unit.toString();
    }

    private Expression initializer(BlockStmt body, Expression value) {
        if (!value.isNameExpr()) return value;
        return body.findFirst(VariableDeclarator.class, v -> v.getNameAsString().equals(value.asNameExpr().getNameAsString()))
                .flatMap(VariableDeclarator::getInitializer).orElse(value);
    }

    private boolean checksResult(BlockStmt body, MethodCallExpr target) {
        var result = body.findFirst(VariableDeclarator.class, local ->
                local.findAll(MethodCallExpr.class).contains(target)).map(VariableDeclarator::getNameAsString);
        return body.findAll(MethodCallExpr.class).stream().filter(call ->
                Set.of("assertSame", "assertEquals").contains(call.getNameAsString()) && call.getArguments().size() >= 2
                        && !call.getArgument(0).isNullLiteralExpr() && !call.getArgument(0).equals(call.getArgument(1)))
                .anyMatch(call -> call.getArgument(1).findAll(MethodCallExpr.class).contains(target)
                        || result.isPresent() && call.getArgument(1).findAll(NameExpr.class).stream()
                        .anyMatch(name -> name.getNameAsString().equals(result.get())));
    }
}
