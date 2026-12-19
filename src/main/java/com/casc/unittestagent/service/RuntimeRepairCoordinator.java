package com.casc.unittestagent.service;

import com.casc.unittestagent.coverage.*;
import com.casc.unittestagent.generator.ClassRuntimeRepairStabilizer;
import com.casc.unittestagent.model.*;
import java.util.*;

/** A diagnostic branch never replaces the best executed candidate until failures decrease. */
final class RuntimeRepairCoordinator {
    private String code;
    private ValidationResult validation;
    private TestExecutionSummary execution;
    private final Set<String> traversedRoots = new HashSet<>();
    private int intermediateCount;

    RuntimeRepairCoordinator(String code, ValidationResult validation, TestExecutionSummary execution) {
        this.code = code; this.validation = validation; this.execution = execution;
    }

    void accept(String next, ValidationResult compiled, TestExecutionSummary run) {
        if (run.isFullySuccessful() || run.getFailed() < execution.getFailed()) {
            code = next; validation = compiled; execution = run;
        }
    }

    /** Only the deterministic unused-stub transform, after full regression and Oracle checks.
     * Removing a reported stub can expose a real assertion failure in the same test.
     */
    void acceptMechanicalCleanup(String next, ValidationResult compiled, TestExecutionSummary run) {
        code = next; validation = compiled; execution = run;
    }

    static boolean preservesPassedInvocations(TestExecutionSummary before,TestExecutionSummary after) {
        Map<String,Integer> previous=new HashMap<>(), current=new HashMap<>();
        for(var test:before.getTestCases())if(test!=null&&test.isSuccessful()&&!test.isSkipped())previous.merge(test.getTestId(),1,Integer::sum);
        for(var test:after.getTestCases())if(test!=null&&test.isSuccessful()&&!test.isSkipped())current.merge(test.getTestId(),1,Integer::sum);
        return previous.entrySet().stream().allMatch(e->current.getOrDefault(e.getKey(),0)>=e.getValue());
    }

    /** Existing scope/Oracle/inventory/regression gates must already have passed. */
    boolean advanceDiagnostic(String before, String after, List<RuntimeDiagnostic> focused,
                              TestExecutionSummary previous, TestExecutionSummary candidate) {
        if (intermediateCount >= 2 || candidate.isTimedOut() || candidate.getSkipped() > previous.getSkipped()
                || candidate.getFailed() != previous.getFailed() || candidate.getFound() != previous.getFound()) return false;
        Set<String> roots = mechanicalRoots(focused);
        if (roots.isEmpty() || !Collections.disjoint(roots, traversedRoots)) return false;
        // Only a change proven by the existing mechanical analyzers can cross the failure-count plateau.
        if (SpringFixtureAnalyzer.allowsPropertyRepair(focused)) {
            SpringFixtureAnalyzer.validatePropertyRepair(before, after, focused);
        } else if (FixtureLifecycleAnalyzer.allowsSharedFixtureRepair(focused)) {
            new ClassRuntimeRepairStabilizer().validateInitializationRepair(before, after);
        } else if (MockWiringAnalyzer.allowsWiringRepair(focused, before)) {
            MockWiringAnalyzer.validateWiringRepair(before, after, focused);
        } else return false;
        Set<String> remaining = mechanicalRoots(candidate.getDiagnostics());
        // Old roots must disappear in a fresh full run, and another concrete fixture failure must be visible.
        if (remaining.isEmpty() || !Collections.disjoint(roots, remaining)
                || !Collections.disjoint(remaining, traversedRoots)) return false;
        traversedRoots.addAll(roots); intermediateCount++;
        return true;
    }

    private static Set<String> mechanicalRoots(List<RuntimeDiagnostic> diagnostics) {
        var result = new HashSet<String>();
        for (var d : diagnostics) {
            if (d == null || d.isContextFailureSecondary() || d.getFixtureField().isBlank()) continue;
            boolean proven = SpringFixtureAnalyzer.allowsPropertyRepair(List.of(d))
                    || FixtureLifecycleAnalyzer.allowsSharedFixtureRepair(List.of(d))
                    || !d.getMockWiringEvidence().isEmpty();
            if (proven) result.add(d.getCategory() + "|" + d.getFixtureField());
        }
        return result;
    }

    void restore(GenerationResult result, ClassJUnitRepairReport report) {
        result.getGeneratedTestFile().setContent(code);
        result.setValidationResult(validation); report.setFinalExecution(execution);
    }
}
