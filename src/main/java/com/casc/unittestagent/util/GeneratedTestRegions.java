package com.casc.unittestagent.util;

import com.github.javaparser.Range;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.comments.Comment;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** UnitMind owns whole members between markers written directly in the same class body. */
public final class GeneratedTestRegions {
    private static final String PREFIX = "region UnitMind generated tests for ";

    public record Region(ClassOrInterfaceDeclaration owner, String label, Range opening, Range closing) {
        public void requireClosing() {
            if (closing == null) throw new IllegalStateException(
                    "UnitMind 生成区域缺少结束标记，无法确认人工测试边界：" + label);
        }

        boolean contains(Range member) {
            return closing != null && member.begin.isAfter(opening.end) && member.end.isBefore(closing.begin);
        }
    }

    private final boolean hasMarkers;
    private final List<Region> regions = new ArrayList<>();

    public GeneratedTestRegions(CompilationUnit unit) {
        var comments = unit.getAllComments().stream().filter(Comment::isLineComment)
                .filter(c -> c.getContent().strip().startsWith("region ") || c.getContent().strip().equals("endregion"))
                .sorted(Comparator.comparing(c -> c.getBegin().orElseThrow())).toList();
        hasMarkers = comments.stream().anyMatch(c -> c.getContent().strip().startsWith(PREFIX));
        if (!hasMarkers) return;
        for (var owner : unit.findAll(ClassOrInterfaceDeclaration.class)) {
            var inType = comments.stream().filter(owner::containsWithinRange).toList();
            if (inType.isEmpty()) continue;
            var boundary = owner.getMembers().isEmpty() ? owner.getTokenRange().orElseThrow().getEnd()
                    : owner.getMember(0).getTokenRange().orElseThrow().getBegin();
            do {
                boundary = boundary.getPreviousToken().orElseThrow();
            } while (boundary.getKind() != com.github.javaparser.GeneratedJavaParserConstants.LBRACE);
            var bodyStart = boundary.getRange().orElseThrow().end;
            var stack = new ArrayDeque<Comment>();
            int member = 0;
            for (var comment : inType) {
                var range = comment.getRange().orElseThrow();
                if (!range.begin.isAfter(bodyStart)) continue;
                while (member < owner.getMembers().size() && owner.getMember(member).getRange().orElseThrow().isBefore(range)) {
                    member++;
                }
                if (member < owner.getMembers().size() && owner.getMember(member).containsWithinRange(comment)) continue;
                if (comment.getContent().strip().startsWith("region ")) stack.push(comment);
                else if (!stack.isEmpty()) add(owner, stack.pop(), range);
            }
            stack.forEach(start -> add(owner, start, null));
        }
        regions.sort(Comparator.comparing(region -> region.opening.begin));
    }

    private void add(ClassOrInterfaceDeclaration owner, Comment start, Range closing) {
        String marker = start.getContent().strip();
        if (marker.startsWith(PREFIX)) regions.add(new Region(owner, marker.substring(PREFIX.length()),
                start.getRange().orElseThrow(), closing));
    }

    public List<Region> matching(ClassOrInterfaceDeclaration owner, String label) {
        return regions.stream().filter(r -> r.owner == owner && r.label.equals(label)).toList();
    }

    public void requirePaired() {
        regions.forEach(Region::requireClosing);
    }

    public boolean contains(Node member) {
        Range range = member.getRange().orElseThrow();
        return regions.stream().anyMatch(r -> r.contains(range));
    }

    /** Files without any UnitMind markers are legacy standalone generation candidates. */
    public boolean mayRemove(Node member) {
        return !hasMarkers || contains(member);
    }
}
