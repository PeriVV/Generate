package com.casc.unittestagent.coverage;

import com.casc.unittestagent.model.CoverageMetric;
import com.casc.unittestagent.model.CoverageSnapshot;
import junit.framework.TestCase;

import java.util.List;

public class CoverageLoopPolicyTest extends TestCase {
    public void testRequiresBothConfiguredThresholds() {
        CoverageConfig config = new CoverageConfig();
        CoverageSnapshot snapshot = snapshot(9, 1, 7, 3);
        assertFalse(CoverageLoopPolicy.reached(snapshot, config));

        snapshot.setBranch(new CoverageMetric(8, 2));
        assertTrue(CoverageLoopPolicy.reached(snapshot, config));
    }

    public void testNoBranchMethodUsesLineThresholdOnly() {
        assertTrue(CoverageLoopPolicy.reached(snapshot(9, 1, 0, 0), new CoverageConfig()));
    }

    public void testReachedThresholdStillContinuesWhileCoverageCanImprove() {
        CoverageSnapshot reachedButIncomplete = snapshot(9, 1, 8, 2);

        assertTrue(CoverageLoopPolicy.reached(reachedButIncomplete, new CoverageConfig()));
        assertFalse(CoverageLoopPolicy.perfect(reachedButIncomplete));
        assertTrue(CoverageLoopPolicy.shouldContinueImproving(
                reachedButIncomplete, true, true));
    }

    public void testStopsImprovingAtPerfectCoverageOrWithoutActionableBudget() {
        CoverageSnapshot perfect = snapshot(10, 0, 4, 0);
        CoverageSnapshot incomplete = snapshot(9, 1, 8, 2);

        assertTrue(CoverageLoopPolicy.perfect(perfect));
        assertFalse(CoverageLoopPolicy.shouldContinueImproving(perfect, true, true));
        assertFalse(CoverageLoopPolicy.shouldContinueImproving(incomplete, false, true));
        assertFalse(CoverageLoopPolicy.shouldContinueImproving(incomplete, true, false));
    }

    public void testDetectsBranchOrLineGainAndRejectsNoProgress() {
        CoverageSnapshot previous = snapshot(5, 5, 1, 3);
        assertTrue(CoverageLoopPolicy.improved(previous, snapshot(6, 4, 1, 3)));
        assertTrue(CoverageLoopPolicy.improved(previous, snapshot(5, 5, 2, 2)));
        assertFalse(CoverageLoopPolicy.improved(previous, snapshot(5, 5, 1, 3)));
        assertFalse(CoverageLoopPolicy.improved(previous, snapshot(6, 4, 0, 4)));
        assertFalse(CoverageLoopPolicy.improved(previous, snapshot(4, 6, 2, 2)));
    }

    public void testGainsMustReferToTheSameAvailableMeasurement() {
        var previous = snapshot(5, 5, 1, 3);
        assertFalse(CoverageLoopPolicy.improved(previous, snapshot(6, 7, 1, 3)));
        assertFalse(CoverageLoopPolicy.improved(previous, snapshot(6, 4, 2, 7)));
        var current = snapshot(6, 4, 2, 2);
        current.setAvailable(false);
        assertFalse(CoverageLoopPolicy.improved(previous, current));
        current.setAvailable(true);
        previous.setMeasurementScope("SELECTED_METHOD_WITH_CALLBACKS");
        current.setMeasurementScope("SELECTED_BUSINESS_CLASS");
        assertFalse(CoverageLoopPolicy.improved(previous, current));
        current.setMeasurementScope(previous.getMeasurementScope());
        previous.setMeasuredMethods(List.of("S#run()V", "S#lambda$run$0()V"));
        current.setMeasuredMethods(List.of("S#run()V"));
        assertFalse(CoverageLoopPolicy.improved(previous, current));
        current.setMeasuredMethods(List.of("S#lambda$run$0()V", "S#run()V"));
        assertTrue(CoverageLoopPolicy.improved(previous, current));
    }

    private CoverageSnapshot snapshot(int lineCovered, int lineMissed, int branchCovered, int branchMissed) {
        CoverageSnapshot snapshot = new CoverageSnapshot();
        snapshot.setAvailable(true);
        snapshot.setLine(new CoverageMetric(lineCovered, lineMissed));
        snapshot.setBranch(new CoverageMetric(branchCovered, branchMissed));
        return snapshot;
    }
}
