package com.casc.unittestagent.parser;

import com.intellij.openapi.application.ReadAction;
import com.intellij.psi.PsiJavaFile;
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase;

public class RelevantTestContextTest extends LightJavaCodeInsightFixtureTestCase {
    public void testExternalMethodSourceAndFieldInitializerHelpersKeepTheirSourceBindings() {
        myFixture.addClass("package org.junit.jupiter.params.provider; public @interface MethodSource { String[] value() default {}; }");
        myFixture.addClass("package data; import java.util.List; public class Cases { public static Object rows(){ return helper(); } static Object helper(){return List.of(\"bound\");} }");
        var file=(PsiJavaFile)myFixture.configureByText("ProviderTest.java", """
                import org.junit.jupiter.params.provider.MethodSource;
                class ProviderTest {
                    String expected = expectedValue();
                    String expectedValue() { return "initialized expectation"; }
                    @MethodSource("data.Cases#rows") void focalTest(String input) { if(!expected.equals(input)) throw new AssertionError(); }
                }
                """);
        String context=ReadAction.compute(() -> RelevantTestContext.capture(file.getClasses()[0].findMethodsByName("focalTest",false)[0]));
        assertTrue(context,context.contains("Object rows()")); assertTrue(context,context.contains("Object helper()"));
        assertTrue(context,context.contains("import java.util.List;"));assertTrue(context,context.contains("String expectedValue()"));
        assertFalse(context,context.contains("Context incomplete:"));
    }
    public void testRelevantMethodAtEndIncludesInheritedSetupAndReachableHelper() {
        myFixture.addClass("package org.junit.jupiter.api; public @interface BeforeEach {}");
        var file = (PsiJavaFile)myFixture.configureByText("RelevantTest.java", """
                import org.junit.jupiter.api.BeforeEach;
                class BaseFixture {
                    String expected;
                    @BeforeEach void setup() { expected = fixtureValue(); }
                    String fixtureValue() { return "from inherited fixture"; }
                }
                class RelevantTest extends BaseFixture {
                """ + "void irrelevant(){ String text = \"" + "x".repeat(9000) + "\"; }\n" + """
                    void focalTest() { assertValue(expected, fixtureValue()); }
                    void assertValue(String expected, String actual) { if (!expected.equals(actual)) throw new AssertionError(); }
                }
                """);
        var focal = file.getClasses()[1].findMethodsByName("focalTest", false)[0];
        String context = ReadAction.compute(() -> RelevantTestContext.capture(focal));
        assertTrue(context, context.contains("void focalTest()"));
        assertTrue(context, context.contains("@BeforeEach void setup()"));
        assertTrue(context, context.contains("String fixtureValue()"));
        assertTrue(context, context.contains("String expected;"));
        assertTrue(context, context.contains("sha256="));
        assertFalse(context.contains("void irrelevant()")); assertTrue(context.length() < 8000);
    }
}
