package com.casc.unittestagent.coverage;

import com.casc.unittestagent.generator.ClasspathTypeProbe;
import com.casc.unittestagent.generator.JUnitMockitoTestGenerator;
import com.casc.unittestagent.generator.MockStrategyPlanner;
import com.casc.unittestagent.generator.TestDataGenerator;
import com.casc.unittestagent.generator.TestScenarioPlanner;
import com.casc.unittestagent.model.TestStrategySelection;
import com.casc.unittestagent.parser.JavaSourceAnalyzer;
import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

/** Exercise real MyBatis parsing with a Mockito callback resolved from the project's compiled API. */
public class DelimitedCallbackIntegrationTest {
    @Test
    public void testGenericTokenParserWithCompiledTokenHandler() throws Exception {
        var fixture = OpenSourceMatrixCases.all().stream()
                .filter(c -> c.repo.equals("mybatis-3")).findFirst().orElseThrow();
        assumeTrue("尚未准备 MyBatis 编译产物和 classpath", fixture.isPrepared());
        String source = Files.readString(fixture.sourcePathFile());
        var method = new JavaSourceAnalyzer().analyze(source, "parse");
        var dependencies = LocalCoverageClosureSupport.dependencies(fixture.classpathFilePath());
        var classpath = new ArrayList<>(dependencies);
        classpath.add(fixture.classesPath().toFile());
        var symbols = OpenSourceRuleGenerationPipelineTest.collaboratorSymbols(method, fixture, classpath);
        var handler = symbols.getTypes().stream()
                .filter(t -> t.getQualifiedName().equals(method.getPackageName() + ".TokenHandler"))
                .findFirst().orElseThrow();
        assertTrue(handler.getApiEvidence().toString(), handler.getMethods().stream().anyMatch(m ->
                "COMPILED_CLASS".equals(m.getEvidenceSource()) && "handleToken".equals(m.getName())
                        && List.of("java.lang.String").equals(m.getParameterTypes())
                        && "java.lang.String".equals(m.getReturnType())));

        new TestDataGenerator().enrich(method);
        var scenarios = new TestScenarioPlanner().plan(method, TestStrategySelection.defaults(), symbols);
        var strategy = new MockStrategyPlanner().plan(method, scenarios);
        var generator = new JUnitMockitoTestGenerator();
        generator.setTypeInstantiabilityProbe(ClasspathTypeProbe.from(classpath));
        var generated = generator.generate(method, scenarios, strategy, symbols);
        String code = generated.getContent();
        assertTokenCases(code);

        String testClass = generated.getPackageName() + "." + generated.getClassName();
        Path root = Files.createTempDirectory("unitmind-delimited-callback-");
        try {
            Path classes = root.resolve("classes");
            LocalCoverageClosureSupport.copyTree(fixture.classesPath(), classes);
            Path testFile = root.resolve("source").resolve(testClass.replace('.', '/') + ".java");
            Files.createDirectories(testFile.getParent());
            Files.writeString(testFile, code);
            LocalCoverageClosureSupport.compile(testFile, classes, dependencies);
            var run = LocalCoverageClosureSupport.execute(root, classes, dependencies, source, method,
                    testClass, fixture.targetClass);
            var snapshot = run.getSnapshot();
            var execution = snapshot.getExecution();
            String details = LocalCoverageClosureSupport.details(run) + "\n" + LocalCoverageClosureSupport.metric(snapshot);
            System.out.println(testClass + " " + execution.getSucceeded() + "/" + execution.getFound()
                    + " " + LocalCoverageClosureSupport.metric(snapshot));
            assertFalse(details, run.isEnvironmentError());
            assertTrue(details, execution.getFound() >= 7);
            assertTrue(details, execution.isFullySuccessful());
            assertTrue(details, snapshot.getLine().getCovered() >= 29);
            assertTrue(details, snapshot.getBranch().getCovered() >= 20);
            String output = System.getProperty("unitmind.test.generatedSourceDirectory", "");
            if (!output.isBlank()) Files.writeString(Files.createDirectories(Path.of(output))
                    .resolve(generated.getClassName() + ".java"), code);
        } finally {
            CompiledTestArtifact.deleteRecursively(root);
        }
    }

    private void assertTokenCases(String code) {
        var unit = StaticJavaParser.parse(code);
        var constructor = unit.findFirst(ObjectCreationExpr.class,
                c -> c.getType().getNameAsString().equals("GenericTokenParser")).orElseThrow();
        String open = constructor.getArgument(0).asStringLiteralExpr().asString();
        String close = constructor.getArgument(1).asStringLiteralExpr().asString();
        assertNotEquals(open, close);
        assertEquals("handler", constructor.getArgument(2).toString());
        Map<String, BlockStmt> cases = new HashMap<>();
        for (var test : unit.findAll(MethodDeclaration.class)) {
            if (test.getAnnotationByName("Test").isEmpty()) {
                assertFalse(test.toString(), test.toString().contains("handler.handleToken("));
                continue;
            }
            var body = test.getBody().orElseThrow();
            assertTrue(body.toString(), body.findAll(MethodCallExpr.class).stream()
                    .anyMatch(c -> c.getNameAsString().equals("assertEquals")));
            body.findFirst(VariableDeclarator.class, v -> v.getNameAsString().equals("text"))
                    .flatMap(VariableDeclarator::getInitializer).filter(e -> e.isStringLiteralExpr())
                    .ifPresent(e -> cases.put(e.asStringLiteralExpr().asString(), body));
        }
        String token = open + "alpha" + close;
        String alpha = "when(handler.handleToken(\"alpha\")).thenReturn(\"resolvedA\")";
        String beta = "when(handler.handleToken(\"beta\")).thenReturn(\"resolvedB\")";
        assertCase(cases, token, "resolvedA", List.of(alpha));
        assertCase(cases, token + open + "beta" + close, "resolvedAresolvedB", List.of(alpha, beta));
        assertCase(cases, open + "alpha", open + "alpha", List.of());
        assertCase(cases, "\\" + token, token, List.of());
        assertCase(cases, open + "alpha\\" + close + "beta" + close, "resolvedA",
                List.of("when(handler.handleToken(\"alpha" + close + "beta\")).thenReturn(\"resolvedA\")"));
        assertCase(cases, open + close, "resolvedEmpty",
                List.of("when(handler.handleToken(\"\")).thenReturn(\"resolvedEmpty\")"));
        assertCase(cases, "text", "text", List.of());
    }

    private void assertCase(Map<String, BlockStmt> cases, String input, String expected, List<String> stubs) {
        var body = cases.get(input);
        assertNotNull("Missing " + input + " in " + cases.keySet(), body);
        var calls = body.findAll(MethodCallExpr.class);
        assertEquals(body.toString(), stubs, calls.stream().filter(c -> c.getNameAsString().equals("thenReturn"))
                .map(Object::toString).toList());
        assertEquals(body.toString(), stubs.size(), calls.stream().filter(c -> c.getNameAsString().equals("when")).count());
        assertTrue(body.toString(), calls.stream().anyMatch(c -> c.getNameAsString().equals("assertEquals")
                && c.getArgument(0).isStringLiteralExpr() && c.getArgument(0).asStringLiteralExpr().asString().equals(expected)));
    }
}
