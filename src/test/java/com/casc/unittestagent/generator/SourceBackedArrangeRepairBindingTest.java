package com.casc.unittestagent.generator;

import com.casc.unittestagent.model.MethodModel;
import com.casc.unittestagent.model.RuntimeDiagnostic;
import com.casc.unittestagent.util.CodeFingerprint;
import junit.framework.TestCase;

import java.util.List;
import java.util.Set;

/** Synthetic AST contract checks; fixture strings are parsed, never compiled or executed. */
public class SourceBackedArrangeRepairBindingTest extends TestCase {
    private static final String ENUM = """
            package sample;
            enum Format {
                FULL("wire.full"), OTHER("wire.other");
                private final String code;
                Format(String code) { this.code = code; }
                public String getCode() { return code; }
                static Format fromCode(String code) {
                    for (Format value : values()) if (value.code.equals(code)) return value;
                    return null;
                }
            }
            """;
    private static final String TARGET = """
            package sample;
            class Subject {
                static String convert(String format) {
                    Format parsed = Format.fromCode(format);
                    return parsed == null ? null : "ok";
                }
            }
            """;
    private static final String TEST = """
            package sample;
            class SubjectTest {
                private static String audit(String value) { return value; }
                @Test void example() {
                    String decoy = audit(Format.FULL.name());
                    String actual = Subject.convert(Format.FULL.name());
                    assertEquals("ok", actual);
                }
            }
            """;

    public void testOnlyBoundSutArgumentMayChangeBesideSameExpression() {
        accepted(TARGET, ENUM, TEST, repairSut(TEST));
    }

    public void testChangingBothSutAndUnrelatedSameExpressionIsRejected() {
        rejected(TARGET, ENUM, TEST, TEST.replace("Format.FULL.name()", "Format.FULL.getCode()"));
    }

    public void testChangingOnlyUnrelatedSameExpressionIsRejected() {
        rejected(TARGET, ENUM, TEST,
                TEST.replace("audit(Format.FULL.name())", "audit(Format.FULL.getCode())"));
    }

    public void testEachOfTwoIdenticalSutCallsIsIndependentlyBound() {
        String current = TEST.replace("audit(Format.FULL.name())", "Subject.convert(Format.FULL.name())");
        accepted(TARGET, ENUM, current, repairSut(current));
    }

    public void testOmittingOneOfTwoBoundSutCallsIsRejected() {
        String current = TEST.replace("audit(Format.FULL.name())", "Subject.convert(Format.FULL.name())");
        rejected(TARGET, ENUM, current, current.replace("String actual = Subject.convert(Format.FULL.name())",
                "String actual = Subject.convert(Format.FULL.getCode())"));
    }

    public void testSharedHelperAndDirectSiteCanBeRepairedTogether() {
        String current = TEST.replace("@Test void example()", """
                private static String codeOf(Format format) { return format.name(); }
                @Test void example()
                """).replace("String actual =", "String helperResult = Subject.convert(codeOf(Format.OTHER)); String actual =");
        String proposed = repairSut(current).replace("return format.name();", "return format.getCode();");
        accepted(TARGET, ENUM, current, proposed);
    }

    public void testProposedFormattingDoesNotHaveToPreserveOriginalRanges() {
        String proposed = repairSut(TEST).replace("class SubjectTest {", "class SubjectTest\n{\n")
                .replace("String actual =", "\n\nString actual =");
        accepted(TARGET, ENUM, TEST, proposed);
    }

    public void testTwoArgumentsOfOneSutCallAreResolvedBeforeEitherChanges() {
        String target = """
                package sample;
                class Subject {
                    static String convert(String first, String second) {
                        Format left = Format.fromCode(first);
                        Format right = Format.fromCode(second);
                        return left == null || right == null ? null : "ok";
                    }
                }
                """;
        String current = TEST.replace("Subject.convert(Format.FULL.name())",
                "Subject.convert(Format.FULL.name(), Format.OTHER.name())");
        String proposed = current.replace("Subject.convert(Format.FULL.name(), Format.OTHER.name())",
                "Subject.convert(Format.FULL.getCode(), Format.OTHER.getCode())");
        accepted(target, ENUM, current, proposed);
    }

    public void testUnfocusedTestWithIdenticalSutExpressionIsPreserved() {
        String current = TEST.replace("private static String audit", """
                @Test void untouched() { assertNull(Subject.convert(Format.FULL.name())); }
                private static String audit
                """);
        String proposed = current.replace("String actual = Subject.convert(Format.FULL.name())",
                "String actual = Subject.convert(Format.FULL.getCode())");
        accepted(TARGET, ENUM, current, proposed);
    }

    public void testConflictingMappingsCannotAuthorizeOneInputSite() {
        String enumeration = """
                package sample;
                enum Format {
                    FULL("wire.full", "alias.full"), OTHER("wire.other", "alias.other");
                    private final String code;
                    private final String alias;
                    Format(String code, String alias) { this.code = code; this.alias = alias; }
                    public String getCode() { return code; }
                    public String getAlias() { return alias; }
                    static Format fromCode(String value) {
                        for (Format item : values()) {
                            if (item.code.equals(value)) return item;
                            if (item.alias.equals(value)) return item;
                        }
                        return null;
                    }
                }
                """;
        rejected(TARGET, enumeration, TEST, repairSut(TEST));
    }

    private static String repairSut(String code) {
        return code.replace("Subject.convert(Format.FULL.name())", "Subject.convert(Format.FULL.getCode())");
    }

    private static SourceBackedArrangeRepair.Proof proof(String target, String enumeration, String current) {
        MethodModel method = new MethodModel();
        method.setPackageName("sample"); method.setClassName("Subject"); method.setMethodName("convert");
        method.setAnalyzedSourceHash(CodeFingerprint.sha256(target));
        RuntimeDiagnostic diagnostic = new RuntimeDiagnostic();
        diagnostic.setTestId("sample.SubjectTest#example()"); diagnostic.setCategory("ASSERTION_VALUE_MISMATCH");
        diagnostic.setExpectedValue("ok"); diagnostic.setActualValue("null");
        var proof = SourceBackedArrangeRepair.analyze(method, null, List.of(target, enumeration),
                current, List.of(diagnostic), Set.of("example"));
        assertTrue("The control must start with an applicable record", proof.proven());
        return proof;
    }

    private static void accepted(String target, String enumeration, String current, String proposed) {
        SourceBackedArrangeRepair.validate(proof(target, enumeration, current), current, proposed, Set.of("example"));
    }

    private static void rejected(String target, String enumeration, String current, String proposed) {
        var proof = proof(target, enumeration, current);
        try {
            SourceBackedArrangeRepair.validate(proof, current, proposed, Set.of("example"));
            fail("An edit outside the bound input contract was accepted");
        } catch (RepairCandidateRejectedException expected) {
            assertFalse(expected.getMessage().isBlank());
        }
    }
}
