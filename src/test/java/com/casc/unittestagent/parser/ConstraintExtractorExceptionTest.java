package com.casc.unittestagent.parser;

import com.casc.unittestagent.model.BranchModel;
import junit.framework.TestCase;

import java.util.List;

public class ConstraintExtractorExceptionTest extends TestCase {
    public void testTokenizerFailureDoesNotAcceptAnIncidentalNullPointerException() {
        var branch = branches("""
                class TypeParser implements java.io.Serializable {
                    static class Tokens { String remaining() { return ""; } }
                    void parse(Tokens tokens, int nesting) {
                        if (nesting < 0) throw _problem(tokens, "too deeply nested");
                    }
                    protected IllegalArgumentException _problem(Tokens tokens, String msg) {
                        return new IllegalArgumentException(String.format("%s: %s", msg, tokens.remaining()));
                    }
                }
                """).get(0);
        assertEquals("nesting < 0", branch.getCondition());
        assertTrue(branch.isExceptionTypeResolved());
        assertEquals("IllegalArgumentException", branch.getExceptionType());
    }

    public void testSwitchResolvesConstructedTypeRatherThanBroadDeclaredReturnType() {
        var branches = branches("""
                import java.util.NoSuchElementException;
                class Subject {
                    int parse(int id) {
                        return switch (id) {
                            case 1 -> throw (this.failure());
                            case 2 -> throw failure("bad");
                            default -> id;
                        };
                    }
                    RuntimeException failure() { return (new NoSuchElementException()); }
                    static RuntimeException failure(String message) { return new IllegalStateException(message); }
                }
                """);
        assertEquals(List.of("NoSuchElementException", "IllegalStateException", ""),
                branches.stream().map(BranchModel::getExceptionType).toList());
        assertTrue(branches.get(0).isExceptionTypeResolved());
        assertTrue(branches.get(1).isExceptionTypeResolved());
        assertFalse(branches.get(2).isExceptionTypeResolved());
    }

    public void testPrivateMemberIsNotAddressableFromTheTestClass() {
        String source = """
                package example;
                class Subject {
                    static class Missing extends RuntimeException {}
                    void parse(String value) { if (value == null) throw missing(); }
                    RuntimeException missing() { return new Missing(); }
                }
                """;
        assertEquals("Subject.Missing", branches(source).get(0).getExceptionType());
        assertUnknown(branches(source.replace("static class", "private static class")).get(0));
        assertUnknown(branches(source.replace("static class", "private static class")
                .replace("new Missing()", "new Subject.Missing()")).get(0));
    }

    public void testAmbiguousOverloadsInheritedDispatchAndOtherReceiversStayUnknown() {
        String source = """
                class Subject {
                    void parse(String value) { if (value == null) throw problem(value); }
                    RuntimeException problem(Object value) { return new IllegalStateException(); }
                }
                """;
        String overload = "RuntimeException problem(String text) { return new IllegalArgumentException(); }";
        assertUnknown(branches(source.replace("void parse", overload + " void parse")).get(0));
        assertUnknown(branches(source.replace("void parse", overload.replace("String text", "String... text")
                + " void parse")).get(0));
        assertUnknown(branches("class Base { " + overload + " } " + source.replace("class Subject", "class Subject extends Base")).get(0));
        assertUnknown(branches(source.replace("throw problem", "throw new Subject().problem")).get(0));
    }

    public void testUnknownAndExplicitRuntimeExceptionHaveDistinctEvidence() {
        var branches = branches("""
                class Subject {
                    void parse(int id, RuntimeException existing) {
                        if (id == 0) throw new RuntimeException();
                        if (id == 1) throw existing;
                        if (id == 2) throw failure(id);
                        if (id == 3) throw nested();
                        if (id == 4) throw anonymous();
                    }
                    RuntimeException failure(int id) {
                        if (id < 5) return new IllegalArgumentException();
                        return new IllegalStateException();
                    }
                    RuntimeException nested() {
                        class Local extends RuntimeException {}
                        return new Local();
                    }
                    RuntimeException anonymous() { return new IllegalArgumentException() {}; }
                }
                """);
        assertEquals(5, branches.size());
        assertEquals("RuntimeException", branches.get(0).getExceptionType());
        assertTrue(branches.get(0).isExceptionTypeResolved());
        for (int index = 1; index < branches.size(); index++) assertUnknown(branches.get(index));
    }

    private static List<BranchModel> branches(String source) {
        return new JavaSourceAnalyzer().analyze(source, "parse").getBranches();
    }

    private static void assertUnknown(BranchModel branch) {
        assertEquals("throw", branch.getAction());
        assertEquals("RuntimeException", branch.getExceptionType());
        assertFalse(branch.isExceptionTypeResolved());
    }
}
