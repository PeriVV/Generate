package com.casc.unittestagent.parser;

import com.casc.unittestagent.model.MethodModel;
import junit.framework.TestCase;

public class ConstraintExtractorBranchTest extends TestCase {
    public void testDeferredAndNestedBodiesDoNotCreateOuterTestCases() {
        MethodModel method = new JavaSourceAnalyzer().analyze("""
                class Subject {
                    int price(String label, int n) {
                        java.util.function.IntSupplier later = () -> {
                            if (n < 0) throw new IllegalArgumentException();
                            if (label == null) return 0;
                            return switch(n) { case 1 -> 1; default -> 2; };
                        };
                        class Local { int get() { if (n > 50) return 9; return 0; } }
                        if (n <= 3) return 4;
                        return 7;
                    }
                }
                """, "price");
        assertEquals(java.util.List.of("n <= 3"),
                method.getBranches().stream().map(branch -> branch.getCondition()).toList());
        assertEquals(1, method.getConstraints().size());
        assertFalse(method.getParameters().get(0).isNullable());
    }

    public void testCapturesOrdinaryIfAndNestedPathConstraint() {
        MethodModel method = new JavaSourceAnalyzer().analyze("""
                class Subject {
                    int run(Input input) {
                        if (input.ready()) {
                            if (input.value() > 0) return 1;
                        }
                        return 0;
                    }
                }
                """, "run");

        assertEquals(2, method.getBranches().size());
        assertEquals("conditional", method.getBranches().get(0).getAction());
        assertTrue(method.getBranches().get(0).getSourceStartLine() > 0);
        assertFalse(method.getBranches().get(0).getBranchId().isBlank());
        assertEquals("return", method.getBranches().get(1).getAction());
        assertTrue(method.getBranches().get(1).getPreconditions().contains("input.ready()"));
    }

    public void testNestedThrowBelongsOnlyToInnerBranch() {
        MethodModel method = new JavaSourceAnalyzer().analyze("""
                class Subject {
                    void run(Input input) {
                        if (input.ready()) {
                            if (input.invalid()) throw new IllegalArgumentException();
                        }
                    }
                }
                """, "run");

        assertEquals(2, method.getBranches().size());
        assertEquals("conditional", method.getBranches().get(0).getAction());
        assertEquals("throw", method.getBranches().get(1).getAction());
        assertEquals(java.util.List.of("input.ready()"), method.getBranches().get(1).getPreconditions());
    }
}
