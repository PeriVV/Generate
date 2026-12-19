package com.casc.unittestagent.generator;

import com.casc.unittestagent.model.*;
import com.casc.unittestagent.util.CodeFingerprint;
import com.github.javaparser.StaticJavaParser;
import junit.framework.TestCase;
import java.util.List;
import java.util.Set;

/** Synthetic construction contract checks. Java fixture strings are parsed only. */
public class SourceBackedArrangeRepairConstructionTest extends TestCase {
    private static final String ENUM_SOURCE = """
            package sample;
            enum Format {
                FULL("wire.full"), OTHER("wire.other");
                private final String code;
                Format(String code) { this.code = code; }
                public String getCode() { return code; }
                static Format fromCode(String code) {
                    if (code == null) return null;
                    for (Format value : values()) if (value.code.equals(code)) return value;
                    return null;
                }
            }
            """;
    private static final String ENUM_TARGET = """
            package sample;
            class Subject {
                static String convert(String format) {
                    Format parsed = Format.fromCode(format);
                    return parsed == null ? null : "ok";
                }
            }
            """;
    private static final String ENUM_TEST = """
            package sample;
            class SubjectTest {
                private static String codeOf(Format format) { return format.name(); }
                private static String expectedLabel() { return "ok"; }
                @Test void example() {
                    String actual = Subject.convert(codeOf(Format.FULL));
                    assertEquals("ok", actual);
                }
                @Test void alreadyPassing() { assertNull(Subject.convert(null)); }
            }
            """;
    private static final String FILTER_TARGET = """
            package sample;
            class Subject {
                Repository repository;
                Result query(Request request) {
                    java.util.List<Node> nodes = repository.findAll();
                    if (request.getLabel() != null && !request.getLabel().trim().isEmpty()) {
                        String label = request.getLabel().trim();
                        nodes = nodes.stream().filter(node -> node.getLabel() != null
                            && node.getLabel().contains(label)).collect(java.util.stream.Collectors.toList());
                    }
                    return Result.ok(nodes);
                }
            }
            """;
    private static final String FILTER_TEST = """
            package sample;
            class SubjectTest {
                @Mock Repository repository;
                @InjectMocks Subject subject;
                Request requestWith(String unused, String label) {
                    Request request = mock(Request.class);
                    when(request.getLabel()).thenReturn(label);
                    return request;
                }
                @Test void example() {
                    Request request = requestWith(null, "needle");
                    Node first = mock(Node.class);
                    when(first.getLabel()).thenReturn("has-needle");
                    Node second = mock(Node.class);
                    when(second.getLabel()).thenReturn("other-needle");
                    Node absent = mock(Node.class);
                    when(absent.getLabel()).thenReturn(null);
                    java.util.List<Node> nodes = new java.util.ArrayList<>();
                    nodes.add(first);
                    nodes.add(second);
                    nodes.add(absent);
                    when(repository.findAll()).thenReturn(nodes);
                    Result actual = subject.query(request);
                    assertEquals(1, actual.getData().size());
                }
            }
            """;


    public void testEnumHelperIsConstructedWithoutChangingOtherAstNodes() {
        String result = constructed(enumProof(ENUM_TEST), ENUM_TEST);
        assertAstEquals(ENUM_TEST.replace("return format.name();", "return format.getCode();"), result);
    }

    public void testDirectEnumDoesNotModifySameExpressionDecoy() {
        String current = ENUM_TEST.replace("codeOf(Format.FULL)", "Format.FULL.name()")
                .replace("String actual =", "String decoy = audit(Format.FULL.name()); String actual =");
        String result = constructed(enumProof(current), current);
        assertAstEquals(current.replace("Subject.convert(Format.FULL.name())", "Subject.convert(Format.FULL.getCode())"), result);
    }

    public void testHelperAndDirectConstructTogether() {
        String current = ENUM_TEST.replace("String actual =", "String direct = Subject.convert(Format.OTHER.name()); String actual =");
        assertAstEquals(current.replace("return format.name();", "return format.getCode();")
                .replace("Subject.convert(Format.OTHER.name())", "Subject.convert(Format.OTHER.getCode())"),
                constructed(enumProof(current), current));
    }

    public void testTwoDirectArgumentsResolveBeforeMutation() {
        String target = ENUM_TARGET.replace("String format)", "String format, String second)")
                .replace("Format parsed =", "Format another = Format.fromCode(second); Format parsed =");
        String current = ENUM_TEST.replace("codeOf(Format.FULL)", "Format.FULL.name(), Format.OTHER.name()");
        var proof = SourceBackedArrangeRepair.analyze(method("convert", target), snapshot("convert"),
                List.of(target, ENUM_SOURCE), current, diagnostics("ok", "null"), Set.of("example"));
        assertAstEquals(current.replace("Format.FULL.name(), Format.OTHER.name()", "Format.FULL.getCode(), Format.OTHER.getCode()"),
                constructed(proof, current));
    }

    public void testUnfocusedDirectInputAndOracleHelperArePreserved() {
        String current = ENUM_TEST.replace("codeOf(Format.FULL)", "Format.FULL.name()")
                .replace("assertNull(Subject.convert(null))", "assertNull(Subject.convert(Format.OTHER.name()))");
        assertAstEquals(current.replace("Subject.convert(Format.FULL.name())", "Subject.convert(Format.FULL.getCode())"),
                constructed(enumProof(current), current));
    }

    public void testContainsKeepsFirstHitAndPreservesNullAndList() {
        assertAstEquals(FILTER_TEST.replace("\"other-needle\"", "\"0\""),
                constructed(filterProof(FILTER_TEST), FILTER_TEST));
    }

    public void testContainsRepositoryOrderChoosesWhichHitToKeep() {
        String current = FILTER_TEST.replace("nodes.add(first);\n        nodes.add(second);",
                "nodes.add(second);\n        nodes.add(first);");
        // The fixture indentation is normalized by its text block; assert the intended reorder exists.
        assertTrue(current.indexOf("nodes.add(second)") < current.indexOf("nodes.add(first)"));
        assertAstEquals(current.replace("\"has-needle\"", "\"0\""), constructed(filterProof(current), current));
    }

    public void testContainsDemotesMultipleExcessHitsOnly() {
        String current = addThirdHit(FILTER_TEST);
        String result = constructed(filterProof(current, "1", "3"), current);
        assertAstEquals(current.replace("\"other-needle\"", "\"0\"").replace("\"third-needle\"", "\"0\""), result);
    }

    public void testContainsExpectedTwoRetainsFirstTwoHits() {
        String current = addThirdHit(FILTER_TEST).replace("assertEquals(1,", "assertEquals(2,");
        assertAstEquals(current.replace("\"third-needle\"", "\"0\""), constructed(filterProof(current, "2", "3"), current));
    }

    public void testExistingNonHitIsNotRepurposed() {
        String current = FILTER_TEST.replace("when(absent.getLabel()).thenReturn(null)",
                "when(absent.getLabel()).thenReturn(\"already-other\")");
        assertAstEquals(current.replace("\"other-needle\"", "\"0\""), constructed(filterProof(current), current));
    }

    public void testSingleCharacterNeedleZeroUsesOne() {
        String current = FILTER_TEST.replace("needle", "0");
        assertAstEquals(current.replace("\"other-0\"", "\"1\""), constructed(filterProof(current), current));
    }

    public void testEscapedQuoteNeedleStillGetsValidNonHit() {
        String current = FILTER_TEST.replace("needle", "\\\"");
        assertAstEquals(current.replace("\"other-\\\"\"", "\"0\""), constructed(filterProof(current), current));
    }

    public void testConstructionIsRepeatableAndDoesNotConsumeProof() {
        var proof = filterProof(FILTER_TEST);
        String first = constructed(proof, FILTER_TEST);
        assertEquals(first, constructed(proof, FILTER_TEST));
        assertEquals(CodeFingerprint.sha256(FILTER_TEST), proof.currentCodeHash());
        SourceBackedArrangeRepair.validate(proof, FILTER_TEST, first, Set.of("example"));
    }

    public void testNormalizedFocusedIdIsAccepted() {
        var result = SourceBackedArrangeRepair.construct(enumProof(ENUM_TEST), ENUM_TEST, Set.of("sample.SubjectTest#example()"));
        assertTrue(result.abstentionReason(), result.constructed());
    }

    public void testStaleCurrentCodeAbstainsWithNoCandidate() {
        abstained(enumProof(ENUM_TEST), ENUM_TEST + "\n// new snapshot", Set.of("example"), "CURRENT_CODE_MISMATCH");
    }

    public void testEmptyOrDifferentFocusAbstainsEvenForSharedHelper() {
        abstained(enumProof(ENUM_TEST), ENUM_TEST, Set.of(), "FOCUS_MISMATCH");
        abstained(enumProof(ENUM_TEST), ENUM_TEST, Set.of("alreadyPassing"), "FOCUS_MISMATCH");
    }

    public void testNoProofAndNullProofAbstain() {
        abstained(null, ENUM_TEST, Set.of("example"), "NO_APPLICABLE_PROOF");
        String unsupported = ENUM_TARGET.replace("Format.fromCode(format)", "Format.valueOf(format)");
        var proof = SourceBackedArrangeRepair.analyze(method("convert", unsupported), snapshot("convert"),
                List.of(unsupported, ENUM_SOURCE), ENUM_TEST, diagnostics("ok", "null"), Set.of("example"));
        abstained(proof, ENUM_TEST, Set.of("example"), "NO_APPLICABLE_PROOF");
    }

    public void testObservedCountMismatchDoesNotProduceCandidate() {
        abstained(filterProof(FILTER_TEST, "1", "99"), FILTER_TEST, Set.of("example"), "NO_APPLICABLE_PROOF");
    }

    public void testUnsupportedPredicateDoesNotProduceCandidate() {
        String target = FILTER_TARGET.replace(".contains(label)", ".startsWith(label)");
        var proof = SourceBackedArrangeRepair.analyze(method("query", target), snapshot("query"),
                List.of(target), FILTER_TEST, diagnostics("1", "2"), Set.of("example"));
        abstained(proof, FILTER_TEST, Set.of("example"), "NO_APPLICABLE_PROOF");
    }

    public void testConflictingEnumMappingsAbstainRatherThanChooseOne() {
        String enumeration = ENUM_SOURCE.replace("private final String code;", "private final String code; private final String alias;")
                .replace("this.code = code;", "this.code = code; this.alias = code;")
                .replace("public String getCode()", "public String getAlias() { return alias; } public String getCode()")
                .replace("if (value.code.equals(code)) return value;", "{ if (value.code.equals(code)) return value; if (value.alias.equals(code)) return value; }");
        String current = ENUM_TEST.replace("codeOf(Format.FULL)", "Format.FULL.name()");
        var proof = SourceBackedArrangeRepair.analyze(method("convert", ENUM_TARGET), snapshot("convert"),
                List.of(ENUM_TARGET, enumeration), current, diagnostics("ok", "null"), Set.of("example"));
        assertTrue(proof.proven());
        abstained(proof, current, Set.of("example"), "CONSTRAINT_REJECTED:");
    }

    public void testPreexistingBlankNonHitAbstainsWithoutChangingIt() {
        String current = FILTER_TEST.replace("when(absent.getLabel()).thenReturn(null)", "when(absent.getLabel()).thenReturn(\" \")");
        var proof = filterProof(current);
        assertTrue(proof.proven());
        abstained(proof, current, Set.of("example"), "CONSTRAINT_REJECTED:");
    }

    public void testOverlappingDuplicateContainsConstraintsAbstain() {
        String target = FILTER_TARGET.replace(".contains(label)", ".contains(label) && node.getLabel().contains(label)");
        var proof = SourceBackedArrangeRepair.analyze(method("query", target), snapshot("query"),
                List.of(target), FILTER_TEST, diagnostics("1", "2"), Set.of("example"));
        assertTrue(proof.proven());
        abstained(proof, FILTER_TEST, Set.of("example"), "CONSTRAINT_REJECTED:");
    }

    private static String addThirdHit(String current) {
        return current.replace("Node absent =", "Node third = mock(Node.class); when(third.getLabel()).thenReturn(\"third-needle\"); Node absent =")
                .replace("nodes.add(absent);", "nodes.add(third); nodes.add(absent);");
    }

    private static SourceBackedArrangeRepair.Proof filterProof(String current, String expected, String actual) {
        return SourceBackedArrangeRepair.analyze(method("query", FILTER_TARGET), snapshot("query"),
                List.of(FILTER_TARGET), current, diagnostics(expected, actual), Set.of("example"));
    }

    private static String constructed(SourceBackedArrangeRepair.Proof proof, String current) {
        assertTrue("The synthetic fixture must qualify before construction", proof.proven());
        var result = SourceBackedArrangeRepair.construct(proof, current, Set.of("example"));
        assertTrue(result.abstentionReason(), result.constructed());
        assertEquals("", result.abstentionReason());
        SourceBackedArrangeRepair.validate(proof, current, result.code(), Set.of("example"));
        return result.code();
    }

    private static void abstained(SourceBackedArrangeRepair.Proof proof, String current, Set<String> focus, String prefix) {
        var result = SourceBackedArrangeRepair.construct(proof, current, focus);
        assertFalse(result.constructed()); assertEquals("", result.code());
        assertTrue(result.abstentionReason(), result.abstentionReason().startsWith(prefix));
    }

    private static void assertAstEquals(String expected, String actual) {
        assertEquals(StaticJavaParser.parse(expected).toString(), StaticJavaParser.parse(actual).toString());
    }
    private static SourceBackedArrangeRepair.Proof enumProof(String current) {
        return SourceBackedArrangeRepair.analyze(method("convert", ENUM_TARGET), snapshot("convert"),
                List.of(ENUM_TARGET, ENUM_SOURCE), current, diagnostics("ok", "null"), Set.of("example"));
    }

    private static SourceBackedArrangeRepair.Proof filterProof(String current) {
        return SourceBackedArrangeRepair.analyze(method("query", FILTER_TARGET), snapshot("query"),
                List.of(FILTER_TARGET), current, diagnostics("1", "2"), Set.of("example"));
    }

    private static MethodModel method(String name, String source) {
        var method = new MethodModel(); method.setPackageName("sample"); method.setClassName("Subject");
        method.setMethodName(name); method.setMethodId("sample.Subject#" + name + (name.equals("query") ? "(Request)" : "(String)"));
        method.setStaticMethod(name.equals("convert"));
        method.setMethodBodyText(new com.github.javaparser.JavaParser(new com.github.javaparser.ParserConfiguration()
                .setLanguageLevel(com.github.javaparser.ParserConfiguration.LanguageLevel.JAVA_17))
                .parse(source).getResult().orElseThrow()
                .findAll(com.github.javaparser.ast.body.MethodDeclaration.class).stream()
                .filter(declaration -> declaration.getNameAsString().equals(name)).findFirst().orElseThrow()
                .getBody().orElseThrow().toString());
        method.setAnalyzedSourceHash(CodeFingerprint.sha256(source));
        return method;
    }

    private static ProjectSymbolSnapshot snapshot(String name) {
        var snapshot = new ProjectSymbolSnapshot(); snapshot.setTargetType("sample.Subject");
        var target = new CallableSymbol(); target.setName(name); target.setOwnerQualifiedName("sample.Subject");
        target.setResolved(true); snapshot.setTargetMethod(target);
        if (name.equals("query")) {
            var node = new TypeSymbol(); node.setQualifiedName("sample.Node");
            var getter = new CallableSymbol(); getter.setOwnerQualifiedName("sample.Node");
            getter.setName("getLabel"); getter.setReturnType("java.lang.String"); getter.setResolved(true);
            node.setMethods(List.of(getter)); snapshot.setTypes(List.of(node));
        }
        return snapshot;
    }

    private static List<RuntimeDiagnostic> diagnostics(String expected, String actual) {
        var failure = new RuntimeDiagnostic(); failure.setTestId("sample.SubjectTest#example()");
        failure.setCategory("ASSERTION_VALUE_MISMATCH"); failure.setExceptionType("org.opentest4j.AssertionFailedError");
        failure.setExpectedValue(expected); failure.setActualValue(actual); return List.of(failure);
    }

}
