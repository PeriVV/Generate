package com.casc.unittestagent.generator;

import junit.framework.TestCase;
import java.util.List;

public class IncrementalCandidateGuardTest extends TestCase {
    private static final String BASE = """
            import org.junit.jupiter.api.*;
            import static org.junit.jupiter.api.Assertions.*;
            class ExampleTest {
                int fixture;
                @BeforeEach void setup() { fixture = 1; }
                @Test void first() { assertEquals(1, fixture); }
            }
            """;
    private String add(String member) { return BASE.substring(0, BASE.lastIndexOf('}')) + member + "\n}"; }
    public void testAppendLocatesOuterClassAndPreservesOriginalText() {
        String baseline = BASE.replace("int fixture;", "static class Nested { }\n    int fixture;")
                .replace("\n", "\r\n") + "// trailing } comment\r\n";
        String test = "@Test void second() { assertEquals(2, twice()); }";
        String helper = "private int twice() { return fixture * 2; }";
        String candidate = IncrementalCandidateGuard.appendMethods(baseline, List.of(test, helper));
        String block = "\r\n" + test + "\r\n\r\n" + helper + "\r\n";
        assertTrue(candidate.contains(block + "}\r\n// trailing } comment"));
        assertEquals(baseline, candidate.replace(block, ""));
        assertEquals(baseline, IncrementalCandidateGuard.appendMethods(baseline, List.of()));
    }

    public void testAppendRejectsDuplicateNamesFixtureChangesAndNonTests() {
        for (var additions : List.of(
                List.of("@Test void first() {}"),
                List.of("@Test void second() {}", "@Test void second() {}"),
                List.of("private int helper() { return 1; }"),
                List.of("@BeforeEach @Test void second() {}"),
                List.of("@Test void second() {}", "private void assertEquals(int a, int b) {}"),
                List.of("@Test void second() {} @Test void third() {}"))) {
            try {
                IncrementalCandidateGuard.appendMethods(BASE, additions);
                fail("Unsafe additions accepted: " + additions);
            } catch (IllegalArgumentException expected) {
                assertFalse(expected.getMessage().isBlank());
            }
        }
    }
    public void testAddsTestsAndPrivateHelpersWithoutRewritingExistingMembers() {
        IncrementalCandidateGuard.validate(BASE, add("@Test void second(){ assertEquals(2, plusOne()); } private int plusOne(){ return fixture+1; }"));
    }
    public void testChangedAssertionFixtureAndNewLifecycleAreRejected() {
        rejected(add("@Test void second(){} ").replace("assertEquals(1, fixture)", "assertEquals(fixture, fixture)"));
        rejected(add("@Test void second(){} ").replace("fixture = 1", "fixture = 2"));
        rejected(add("@BeforeEach @Test void second(){ fixture=2; }"));
    }
    public void testARepairCannotReorderExistingFixtureInitialization() {
        String before = BASE.replace("int fixture;", "int fixture; { fixture = 1; } { fixture *= 2; }");
        String reordered = before.substring(0, before.lastIndexOf('}')).replace("{ fixture = 1; } { fixture *= 2; }",
                "{ fixture *= 2; } { fixture = 1; }") + "@Test void second(){} }";
        try { IncrementalCandidateGuard.validate(before, reordered); fail("Fixture order changed"); }
        catch (IllegalArgumentException expected) { assertTrue(expected.getMessage().contains("重排")); }
    }
    public void testHelperCannotShadowAssertionAndImportsCannotRebindExistingNames() {
        rejected(add("@Test void second(){} private void assertEquals(int a,int b){}"));
        rejected(add("@Test void second(){}").replace("class ExampleTest", "import bad.Assertions.*; class ExampleTest"));
    }
    public void testQualifiedCallsAndMethodReferencesCannotBeReboundByNewHelpers() {
        String baseline=BASE.replace("assertEquals(1, fixture)","assertEquals(1, this.value())");
        String changed=baseline.substring(0,baseline.lastIndexOf('}'))+"@Test void second(){} private int value(){return 1;} }";
        try { IncrementalCandidateGuard.validate(baseline,changed);fail("this.value was rebound"); }
        catch(IllegalArgumentException expected){assertTrue(expected.getMessage().contains("遮蔽"));}
    }
    private void rejected(String code) {
        try { IncrementalCandidateGuard.validate(BASE, code); fail("Unsafe extension accepted"); }
        catch (IllegalArgumentException expected) { assertFalse(expected.getMessage().isBlank()); }
    }
}
