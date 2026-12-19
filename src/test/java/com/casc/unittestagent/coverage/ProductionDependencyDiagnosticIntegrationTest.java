package com.casc.unittestagent.coverage;

import com.casc.unittestagent.model.GeneratedTestFile;
import com.casc.unittestagent.model.ValidationStatus;
import com.casc.unittestagent.validation.ProjectCompileVerifier;
import com.intellij.pom.java.LanguageLevel;
import com.intellij.testFramework.builders.JavaModuleFixtureBuilder;
import com.intellij.testFramework.fixtures.JavaCodeInsightFixtureTestCase;

/** Real CompilerManager diagnostics must retain implicit production dependency ownership. */
public class ProductionDependencyDiagnosticIntegrationTest extends JavaCodeInsightFixtureTestCase {
    @Override protected void tuneFixture(JavaModuleFixtureBuilder<?> builder) throws Exception {
        super.tuneFixture(builder);
        builder.setLanguageLevel(LanguageLevel.JDK_17);
        builder.addJdk(System.getProperty("java.home"));
    }

    public void testMissingProductionDependencyDoesNotRequestRepairOfEmptyCandidate() {
        myFixture.addFileToProject("sample/Dependency.java", """
                package sample;
                class Dependency {
                    missing.library.Type value;
                }
                """);
        var source = myFixture.addFileToProject("sample/Subject.java",
                "package sample; public class Subject { Dependency dependency; }");
        var file = new GeneratedTestFile();
        file.setClassName("SubjectTest"); file.setPackageName("sample"); file.setFileName("SubjectTest.java");
        var result = new ProjectCompileVerifier().validate(getProject(), source, file,
                "package sample; class SubjectTest {}");

        assertEquals(result.getDiagnostics().toString(), ValidationStatus.ENVIRONMENT_ERROR, result.getStatus());
        assertFalse(result.getDiagnostics().isEmpty());
        assertTrue(result.getDiagnostics().stream().allMatch(d -> !d.isRepairable()));
        assertTrue(result.getDiagnostics().stream().noneMatch(d -> "TEST_SOURCE".equals(d.getSourceOrigin())));
        var dependencyError = result.getDiagnostics().stream()
                .filter(d -> "Dependency.java".equals(d.getSourcePath())).findFirst().orElseThrow();
        assertEquals("TARGET_SOURCE", dependencyError.getSourceOrigin());
        assertEquals(3, dependencyError.getLine());
        assertEquals("missing.library.Type value;", dependencyError.getSnippet());
    }
}
