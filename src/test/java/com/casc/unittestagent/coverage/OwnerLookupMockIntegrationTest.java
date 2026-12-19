package com.casc.unittestagent.coverage;

import com.casc.unittestagent.generator.ClasspathTypeProbe;
import com.casc.unittestagent.generator.JUnitMockitoTestGenerator;
import com.casc.unittestagent.generator.MockStrategyPlanner;
import com.casc.unittestagent.generator.TestDataGenerator;
import com.casc.unittestagent.generator.TestScenarioPlanner;
import com.casc.unittestagent.model.CallableSymbol;
import com.casc.unittestagent.model.MethodModel;
import com.casc.unittestagent.model.ProjectSymbolSnapshot;
import com.casc.unittestagent.model.TestStrategySelection;
import com.casc.unittestagent.model.TypeSymbol;
import com.casc.unittestagent.parser.CompiledApiSnapshotEnricher;
import com.casc.unittestagent.parser.JavaSourceAnalyzer;
import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.body.MethodDeclaration;
import org.junit.Test;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

/** 使用已准备的 PetClinic 源码、编译产物和 Maven 依赖，离线验证三条查询路径。 */
public class OwnerLookupMockIntegrationTest {
    @Test
    public void testFindOwnerWithRealRepositorySignature() throws Exception {
        var fixture = OpenSourceMatrixCases.all().stream()
                .filter(item -> "spring-petclinic".equals(item.repo)).findFirst().orElseThrow();
        assumeTrue("尚未准备 Spring PetClinic 编译产物和 classpath", fixture.isPrepared());

        Path controller = fixture.sourcePathFile().resolveSibling("OwnerController.java");
        String source = Files.readString(controller);
        MethodModel method = new JavaSourceAnalyzer().analyze(source, "findOwner");
        assertNotNull(method);
        new TestDataGenerator().enrich(method);
        var dependencies = LocalCoverageClosureSupport.dependencies(fixture.classpathFilePath());
        var classpath = new ArrayList<>(dependencies);
        classpath.add(fixture.classesPath().toFile());
        var symbols = repositorySymbols(method, fixture.repoPath().resolve("src/main/java"), classpath);

        var scenarios = new TestScenarioPlanner().plan(method, TestStrategySelection.defaults(), symbols);
        var strategy = new MockStrategyPlanner().plan(method, scenarios);
        var generator = new JUnitMockitoTestGenerator();
        generator.setTypeInstantiabilityProbe(ClasspathTypeProbe.from(classpath));
        var generated = generator.generate(method, scenarios, strategy, symbols);
        String code = generated.getContent();
        assertLookupScenarios(code);

        String testClass = generated.getPackageName() + "." + generated.getClassName();
        Path root = Files.createTempDirectory("unitmind-owner-lookup-");
        try {
            Path classes = root.resolve("classes");
            LocalCoverageClosureSupport.copyTree(fixture.classesPath(), classes);
            Path testFile = root.resolve("source").resolve(testClass.replace('.', '/') + ".java");
            Files.createDirectories(testFile.getParent());
            Files.writeString(testFile, code);
            LocalCoverageClosureSupport.compile(testFile, classes, dependencies);
            var run = LocalCoverageClosureSupport.execute(root, classes, dependencies, source, method,
                    testClass, symbols.getTargetType());
            String details = LocalCoverageClosureSupport.details(run);
            assertFalse(details, run.isEnvironmentError());
            var snapshot = run.getSnapshot();
            System.out.println(method.getMethodId() + " " + snapshot.getExecution().getSucceeded()
                    + "/" + snapshot.getExecution().getFound() + " " + LocalCoverageClosureSupport.metric(snapshot));
            assertEquals(details, 3, snapshot.getExecution().getFound());
            assertTrue(details, snapshot.getExecution().isFullySuccessful());
            assertEquals(details, 2, snapshot.getBranch().getCovered());
            assertEquals(details, 2, snapshot.getBranch().getTotal());
            assertTrue(details, snapshot.getLine().getTotal() > 0);
            assertEquals(details, snapshot.getLine().getTotal(), snapshot.getLine().getCovered());
        } finally {
            CompiledTestArtifact.deleteRecursively(root);
        }
    }

    private ProjectSymbolSnapshot repositorySymbols(MethodModel method, Path sourceRoot, List<File> classpath) {
        var snapshot = new ProjectSymbolSnapshot();
        snapshot.setTargetType(method.getPackageName() + "." + method.getClassName());
        var target = new CallableSymbol();
        target.setId(method.getMethodId());
        target.setName(method.getMethodName());
        target.setOwnerQualifiedName(snapshot.getTargetType());
        snapshot.setTargetMethod(target);
        var repository = new TypeSymbol();
        repository.setQualifiedName(method.getPackageName() + ".OwnerRepository");
        snapshot.getTypes().add(repository);
        CompiledApiSnapshotEnricher.enrich(snapshot, classpath, name -> {
            Path path = sourceRoot.resolve(name.replace('.', '/') + ".java");
            return Files.isRegularFile(path) ? new CompiledApiSnapshotEnricher.SourceState(path, false) : null;
        }, () -> false);
        assertTrue(repository.getApiEvidence().toString(), repository.getMethods().stream().anyMatch(member ->
                "COMPILED_CLASS".equals(member.getEvidenceSource()) && "findById".equals(member.getName())
                && List.of("java.lang.Integer").equals(member.getParameterTypes())
                && ("java.util.Optional<" + method.getPackageName() + ".Owner>").equals(member.getReturnType())));
        return snapshot;
    }

    private void assertLookupScenarios(String code) {
        var bodies = StaticJavaParser.parse(code).findAll(MethodDeclaration.class).stream()
                .filter(method -> method.getAnnotationByName("Test").isPresent())
                .map(method -> method.getBody().orElseThrow().toString()).toList();
        assertEquals(code, 3, bodies.size());
        String stub = "when(owners.findById(ownerId))";
        assertTrue(code, bodies.stream().anyMatch(body -> body.contains(stub)
                && body.contains("Optional.of(") && body.contains("assertSame(")));
        assertTrue(code, bodies.stream().anyMatch(body -> body.contains(stub)
                && body.contains("Optional.empty()") && body.contains("assertThrows(IllegalArgumentException.class")));
        assertTrue(code, bodies.stream().anyMatch(body -> body.contains("ownerId = null")
                && body.contains("assertNotNull(") && !body.contains("when(")));
    }
}
