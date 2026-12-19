package com.casc.unittestagent.parser;

import com.casc.unittestagent.model.CoverageGap;
import com.casc.unittestagent.model.MethodModel;
import com.intellij.openapi.progress.ProcessCanceledException;
import com.intellij.psi.PsiClass;
import com.intellij.psi.PsiDocumentManager;
import com.intellij.psi.PsiJavaFile;
import com.intellij.psi.PsiModifier;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** Matches executable source gaps to generation-supported entry points in the same business class. */
public final class ClassCoverageGapRouter {
    private record Candidate(String methodId, boolean publicEntry, SourceExecutionPathAnalyzer.CoverageRoute route) { }
    private static final Comparator<Candidate> PREFERENCE = Comparator
            .comparing(Candidate::publicEntry).reversed()
            .thenComparingInt(candidate -> candidate.route().callDepth())
            .thenComparingInt(candidate -> candidate.route().conditions().size())
            .thenComparing(Candidate::methodId);

    private ClassCoverageGapRouter() { }

    /** Enriches gaps from this exact source snapshot. The caller owns the gaps and holds a read action. */
    public static void assign(PsiJavaFile file, MethodModel measuredMethod, List<CoverageGap> gaps) {
        if (gaps.isEmpty()) return;
        var builder = new ProjectSymbolSnapshotBuilder();
        var target = builder.locateTargetMethod(file, -1, measuredMethod);
        if (target == null || target.getContainingClass() == null || target.getContainingClass().getContainingClass() != null) return;
        var owner = target.getContainingClass();
        List<MethodModel> methods;
        try {
            methods = new JavaSourceAnalyzer().analyzeClass(file.getText(), owner.getName(), measuredMethod.getSourceStartLine()).getMethods();
        } catch (ProcessCanceledException cancelled) {
            throw cancelled;
        } catch (RuntimeException unsupported) {
            return;
        }
        var lines = gaps.stream().map(CoverageGap::getLineNumber).collect(Collectors.toSet());
        removeAmbiguousLines(file, owner, lines);
        if (lines.isEmpty()) return;
        Map<Integer, Candidate> best = new HashMap<>();
        for (MethodModel entry : methods) {
            var psi = builder.locateTargetMethod(file, -1, entry);
            if (psi == null || !owner.equals(psi.getContainingClass())) continue;
            boolean publicEntry = psi.hasModifierProperty(PsiModifier.PUBLIC);
            SourceExecutionPathAnalyzer.coverageRoutes(psi, lines).forEach((line, route) -> {
                var candidate = new Candidate(entry.getMethodId(), publicEntry, route);
                best.merge(line, candidate, (first, second) -> PREFERENCE.compare(first, second) <= 0 ? first : second);
            });
        }
        for (CoverageGap gap : gaps) {
            Candidate entry = best.get(gap.getLineNumber());
            if (entry == null) continue;
            gap.setEntryPoint(new CoverageGap.EntryPoint(entry.methodId(), entry.route().location()));
            gap.setPathConstraints(entry.route().conditions());
            if (gap.getKind() == CoverageGap.Kind.BRANCH) gap.setBranchAlternatives(entry.route().branchAlternatives());
        }
    }

    private static void removeAmbiguousLines(PsiJavaFile file, PsiClass owner, Set<Integer> lines) {
        var document = PsiDocumentManager.getInstance(file.getProject()).getDocument(file);
        if (document == null) return;
        Map<Integer, Integer> declarations = new HashMap<>();
        for (var method : owner.getMethods()) {
            if (method.getBody() == null) continue;
            var range = method.getBody().getTextRange();
            int first = document.getLineNumber(range.getStartOffset()) + 1;
            int last = document.getLineNumber(range.getEndOffset() - 1) + 1;
            for (int line = first; line <= last; line++) {
                if (lines.contains(line)) declarations.merge(line, 1, Integer::sum);
            }
        }
        // A JaCoCo line counter shared by two source bodies cannot identify either one on its own.
        lines.removeIf(line -> declarations.getOrDefault(line, 0) > 1);
    }
}
