package com.casc.unittestagent.generator;

import com.casc.unittestagent.model.CallableSymbol;
import com.casc.unittestagent.model.MethodModel;
import com.casc.unittestagent.model.ProjectSymbolSnapshot;
import com.casc.unittestagent.model.RuntimeDiagnostic;
import com.casc.unittestagent.model.TypeSymbol;
import com.casc.unittestagent.util.CodeFingerprint;
import junit.framework.TestCase;

import java.util.List;
import java.util.Set;

/** Independent negative controls for source-authorized fixture repair. No model or process calls. */
public class SourceBackedArrangeRepairIndependentTest extends TestCase {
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

    public void testEnumProofAuthorizesOnlySourceBackedGetter() {
        var proof = enumProof(ENUM_TEST);
        assertTrue(proof.evidence().toString(), proof.proven());
        assertTrue(proof.sharedHelperNames().contains("codeOf"));
        SourceBackedArrangeRepair.validate(proof, ENUM_TEST,
                ENUM_TEST.replace("return format.name();", "return format.getCode();"), Set.of("example"));
    }

    public void testInputContractsCarryExactSourceValuesRatherThanGuessedFormats() {
        var facts = SourceBackedArrangeRepair.inputContracts(method("convert", ENUM_TARGET), List.of(ENUM_TARGET, ENUM_SOURCE));
        assertTrue(facts.toString(), facts.stream().anyMatch(f -> f.contains("sample.Format.FULL.getCode() = \"wire.full\"")));
        assertTrue(facts.toString(), facts.stream().anyMatch(f -> f.contains("sample.Format.OTHER.getCode() = \"wire.other\"")));
        assertTrue(facts.stream().anyMatch(f -> f.contains("grant no Oracle correction")));
    }

    public void testInputContractsRejectChangedTargetSource() {
        var target = method("convert", ENUM_TARGET); target.setAnalyzedSourceHash("stale-source-hash");
        assertTrue(SourceBackedArrangeRepair.inputContracts(target, List.of(ENUM_TARGET, ENUM_SOURCE)).isEmpty());
    }

    public void testAnUnusedParserOverloadCannotAuthorizeStringInputRepair() {
        String overloaded = ENUM_SOURCE.replace("static Format fromCode(String code)", "static Format fromCode(Integer code)");
        int close = overloaded.lastIndexOf('}');
        overloaded = overloaded.substring(0, close) + "static Format fromCode(String code) { return null; }" + overloaded.substring(close);
        var proof = SourceBackedArrangeRepair.analyze(method("convert", ENUM_TARGET), snapshot("convert"),
                List.of(ENUM_TARGET, overloaded), ENUM_TEST, diagnostics("ok", "null"), Set.of("example"));
        assertFalse(proof.proven());
    }

    public void testJava17ProductionSyntaxDoesNotDependOnThreadLocalParserDefaults() {
        String modern = ENUM_TARGET.replace("class Subject {", "class Subject { static int tag(int i) { return switch(i) { case 0 -> 1; default -> 2; }; }");
        var proof = SourceBackedArrangeRepair.analyze(method("convert", modern), snapshot("convert"),
                List.of(modern, ENUM_SOURCE), ENUM_TEST, diagnostics("ok", "null"), Set.of("example"));
        assertTrue(proof.proven());
        SourceBackedArrangeRepair.validate(proof, ENUM_TEST,
                ENUM_TEST.replace("return format.name();", "return format.getCode();"), Set.of("example"));
    }

    public void testUnparseableUnrelatedDependencySuppliesNoProofButDoesNotEraseValidProof() {
        var proof = SourceBackedArrangeRepair.analyze(method("convert", ENUM_TARGET), snapshot("convert"),
                List.of(ENUM_TARGET, ENUM_SOURCE, "unrelated unsupported syntax {{{"), ENUM_TEST,
                diagnostics("ok", "null"), Set.of("example"));
        assertTrue(proof.proven());
        var missingContract = SourceBackedArrangeRepair.analyze(method("convert", ENUM_TARGET), snapshot("convert"),
                List.of(ENUM_TARGET, "unrelated unsupported syntax {{{"), ENUM_TEST,
                diagnostics("ok", "null"), Set.of("example"));
        assertFalse(missingContract.proven());
    }

    public void testLombokDataWildcardImportProvidesSourceBackedStringGetterType() {
        String entity = "package sample; import lombok.*; @Data class Node { private String label; }";
        var proof = SourceBackedArrangeRepair.analyze(method("query", FILTER_TARGET), new ProjectSymbolSnapshot(),
                List.of(FILTER_TARGET, entity), FILTER_TEST, diagnostics("1", "2"), Set.of("example"));
        assertTrue(proof.proven());
        SourceBackedArrangeRepair.validate(proof, FILTER_TEST,
                FILTER_TEST.replace("\"other-needle\"", "\"unrelated\""), Set.of("example"));
    }

    public void testNonStringOrExplicitlyOverriddenLombokGetterDoesNotAuthorizeFixtureRepair() {
        for (String entity : List.of(
                "package sample; import lombok.*; @Data class Node { private Integer label; }",
                "package sample; import lombok.*; @Getter(AccessLevel.NONE) class Node { private String label; }",
                "package sample; import lombok.*; @Data class Node { @Getter(AccessLevel.NONE) private String label; }",
                "package sample; import lombok.*; @interface Data {} @Data class Node { private String label; }",
                "package sample; import lombok.*; @Data class Node { private String label; public Integer getLabel() { return 0; } }")) {
            var proof = SourceBackedArrangeRepair.analyze(method("query", FILTER_TARGET), new ProjectSymbolSnapshot(),
                    List.of(FILTER_TARGET, entity), FILTER_TEST, diagnostics("1", "2"), Set.of("example"));
            assertFalse(proof.proven());
        }
    }

    public void testEnumRepairCannotChangeOracleHelperOrPassingTest() {
        String good = ENUM_TEST.replace("return format.name();", "return format.getCode();");
        assertRejected(enumProof(ENUM_TEST), ENUM_TEST, good.replace("return \"ok\";", "return \"other\";"));
        assertRejected(enumProof(ENUM_TEST), ENUM_TEST, good.replace("assertNull(Subject.convert(null))", "assertNull(null)"));
    }

    public void testEnumRepairCannotChangeActualSourceExpectedOrExecution() {
        String good = ENUM_TEST.replace("return format.name();", "return format.getCode();");
        for (String attack : List.of(
                good.replace("String actual = Subject.convert(codeOf(Format.FULL));", "String actual = \"ok\";"),
                good.replace("Subject.convert(codeOf", "OtherSubject.convert(codeOf"),
                good.replace("assertEquals(\"ok\", actual)", "assertEquals(actual, actual)"),
                good.replace("@Test void example()", "@Disabled @Test void example()"),
                good.replace("String actual =", "assumeTrue(false); String actual ="))) {
            assertRejected(enumProof(ENUM_TEST), ENUM_TEST, attack);
        }
    }

    public void testEnumProofCannotBeAppliedToDifferentSourceSnapshot() {
        String good = ENUM_TEST.replace("return format.name();", "return format.getCode();");
        assertRejected(enumProof(ENUM_TEST), ENUM_TEST + "\n// changed snapshot", good);
    }

    public void testContainsRepairPreservesNeedleRowsAndNullWitness() {
        var proof = filterProof(FILTER_TEST);
        assertTrue(proof.evidence().toString(), proof.proven());
        SourceBackedArrangeRepair.validate(proof, FILTER_TEST,
                FILTER_TEST.replace("\"other-needle\"", "\"unrelated\""), Set.of("example"));
    }

    public void testContainsRepairCannotChangeNeedleOrDropListMember() {
        String good = FILTER_TEST.replace("\"other-needle\"", "\"unrelated\"");
        for (String attack : List.of(
                good.replace("requestWith(null, \"needle\")", "requestWith(null, \"has\")"),
                good.replace("nodes.add(second);", ""),
                good.replace("nodes.add(absent);", ""),
                good.replace("when(absent.getLabel()).thenReturn(null)", "when(absent.getLabel()).thenReturn(\"nothing\")"))) {
            assertRejected(filterProof(FILTER_TEST), FILTER_TEST, attack);
        }
    }

    public void testContainsRepairCannotReplaceSubjectOrStubActResult() {
        String good = FILTER_TEST.replace("\"other-needle\"", "\"unrelated\"");
        for (String attack : List.of(
                good.replace("Result actual = subject.query(request);", "Result actual = Result.ok(java.util.List.of(first));"),
                good.replace("subject.query(request)", "otherSubject.query(request)"),
                good.replace("assertEquals(1, actual.getData().size())", "assertEquals(2, actual.getData().size())"),
                good.replace("Result actual = subject.query(request);", "when(subject.query(request)).thenReturn(Result.ok(java.util.List.of(first))); Result actual = subject.query(request);"))) {
            assertRejected(filterProof(FILTER_TEST), FILTER_TEST, attack);
        }
    }

    public void testUnsupportedProductionPredicateDoesNotAuthorizeContainsRepair() {
        var source = FILTER_TARGET.replace(".contains(label)", ".startsWith(label)");
        var proof = SourceBackedArrangeRepair.analyze(method("query", source), snapshot("query"),
                List.of(source), FILTER_TEST, diagnostics("1", "2"), Set.of("example"));
        assertFalse(proof.proven());
    }

    public void testContainsInUnrelatedMethodDoesNotAuthorizeSelectedMethodRepair() {
        String source = FILTER_TARGET.replace(".contains(label)", ".startsWith(label)")
                .replace("Repository repository;", "Repository repository; boolean unrelated(String a, String b) { return a.contains(b); }");
        var proof = SourceBackedArrangeRepair.analyze(method("query", source), snapshot("query"),
                List.of(source), FILTER_TEST, diagnostics("1", "2"), Set.of("example"));
        assertFalse(proof.proven());
    }

    public void testUnusedDecoderDoesNotAuthorizeEnumEncodingChange() {
        String source = ENUM_TARGET.replace("Format.fromCode(format)", "Format.valueOf(format)");
        var proof = SourceBackedArrangeRepair.analyze(method("convert", source), snapshot("convert"),
                List.of(source, ENUM_SOURCE), ENUM_TEST, diagnostics("ok", "null"), Set.of("example"));
        assertFalse(proof.proven());
    }

    public void testFixtureCountAndObservedFailureMustAgree() {
        var proof = SourceBackedArrangeRepair.analyze(method("query", FILTER_TARGET), snapshot("query"),
                List.of(FILTER_TARGET), FILTER_TEST, diagnostics("1", "999"), Set.of("example"));
        assertFalse(proof.proven());
    }

    public void testUnresolvedGetterCannotBeAssumedToHaveStringContainsSemantics() {
        var unresolved = snapshot("query"); unresolved.setTypes(List.of());
        var proof = SourceBackedArrangeRepair.analyze(method("query", FILTER_TARGET), unresolved,
                List.of(FILTER_TARGET), FILTER_TEST, diagnostics("1", "2"), Set.of("example"));
        assertFalse(proof.proven());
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

    private static void assertRejected(SourceBackedArrangeRepair.Proof proof, String current, String proposed) {
        assertTrue("Negative controls require an initially applicable proof", proof.proven());
        try {
            SourceBackedArrangeRepair.validate(proof, current, proposed, Set.of("example"));
            fail("Unauthorized fixture change was accepted");
        } catch (RepairCandidateRejectedException expected) {
            assertFalse(expected.getMessage().isBlank());
        }
    }
}
