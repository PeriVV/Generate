package com.casc.unittestagent.coverage;

import com.casc.unittestagent.model.CoverageGap;
import com.casc.unittestagent.model.CoverageReport;
import com.casc.unittestagent.model.CoverageSnapshot;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/** 覆盖率达标和增益判断，独立于执行器便于验证终止策略。 */
public final class CoverageLoopPolicy {
    private CoverageLoopPolicy() {}

    public static boolean reached(CoverageSnapshot snapshot, CoverageConfig config) {
        return snapshot != null && snapshot.isAvailable() && snapshot.getLine().isApplicable()
                && snapshot.getLine().getRate() >= config.getLineThreshold()
                && (!snapshot.getBranch().isApplicable()
                || snapshot.getBranch().getRate() >= config.getBranchThreshold());
    }

    /** 达到配置阈值不是探索终点；只有所有适用计数器都没有遗漏时才算满覆盖。 */
    public static boolean perfect(CoverageSnapshot snapshot) {
        return snapshot != null && snapshot.isAvailable() && snapshot.getLine().isApplicable()
                && snapshot.getLine().getMissed() == 0
                && (!snapshot.getBranch().isApplicable()
                || snapshot.getBranch().getMissed() == 0);
    }

    /**
     * 只要还有可行动缺口和探索预算，就继续提升覆盖率；该判断有意不依赖“是否已达阈值”。
     */
    public static boolean shouldContinueImproving(CoverageSnapshot snapshot,
                                                  boolean hasActionableGaps,
                                                  boolean explorationAvailable) {
        return snapshot != null && snapshot.isAvailable() && snapshot.getLine().isApplicable()
                && !perfect(snapshot)
                && hasActionableGaps
                && explorationAvailable;
    }

    public static boolean improved(CoverageSnapshot previous, CoverageSnapshot current) {
        if (previous == null || current == null || !previous.isAvailable() || !current.isAvailable()
                || previous.getLine().getTotal() != current.getLine().getTotal()
                || previous.getBranch().getTotal() != current.getBranch().getTotal()
                || !previous.getMeasurementScope().equals(current.getMeasurementScope())
                || !Set.copyOf(previous.getMeasuredMethods()).equals(Set.copyOf(current.getMeasuredMethods()))) return false;
        int previousLines = previous.getLine().getCovered();
        int currentLines = current.getLine().getCovered();
        int previousBranches = previous.getBranch().getCovered();
        int currentBranches = current.getBranch().getCovered();
        // A "best" checkpoint must be Pareto-monotonic. A candidate that gains one line by
        // deleting a test which covered several branches is a regression, not an improvement.
        return currentLines >= previousLines && currentBranches >= previousBranches
                && (currentLines > previousLines || currentBranches > previousBranches);
    }

    /** JaCoCo aggregates outcomes per line. Net gains elsewhere must not hide a new or larger gap. */
    public static boolean improved(CoverageSnapshot previous, List<CoverageGap> previousGaps,
                                   CoverageSnapshot current, List<CoverageGap> currentGaps) {
        if (!improved(previous, current) || previousGaps == null || currentGaps == null) return false;
        var previousMisses = new HashMap<String, Integer>();
        for (var gap : previousGaps) previousMisses.put(gapKey(gap), gap.getMissedCount());
        return currentGaps.stream().allMatch(gap ->
                gap.getMissedCount() <= previousMisses.getOrDefault(gapKey(gap), 0));
    }

    /** Branches with the most missed outcomes take priority. A no-gain attempt rotates the primary target. */
    public static List<CoverageGap> focusedGaps(CoverageReport report, int limit) {
        if (report == null || report.getGaps().isEmpty() || limit <= 0) return List.of();
        List<CoverageGap> ordered = new ArrayList<>(report.getGaps());
        ordered.sort(Comparator.comparing((CoverageGap gap) -> gap.getKind() == CoverageGap.Kind.BRANCH ? 0 : 1)
                .thenComparing(Comparator.comparingInt(CoverageGap::getMissedCount).reversed())
                .thenComparingInt(CoverageGap::getLineNumber));
        if (!report.getPreferredGaps().isEmpty()) {
            var preferred = report.getPreferredGaps().stream().map(CoverageLoopPolicy::gapKey).collect(Collectors.toSet());
            var remaining = ordered.stream().filter(gap -> preferred.contains(gapKey(gap))).toList();
            if (!remaining.isEmpty()) ordered = remaining;
        }
        int start = Math.floorMod(report.getNoProgressCandidates(), ordered.size());
        var selected = new ArrayList<CoverageGap>();
        var seen = new LinkedHashSet<String>();
        for (int offset = 0; offset < ordered.size() && selected.size() < limit; offset++) {
            CoverageGap gap = ordered.get((start + offset) % ordered.size());
            if (seen.add(gapKey(gap))) selected.add(gap);
        }
        return selected;
    }

    public static String gapKey(CoverageGap gap) {
        return gap.getKind() + ":" + gap.getLineNumber();
    }
}
