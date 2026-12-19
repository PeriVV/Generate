package com.casc.unittestagent.model;

import java.util.List;

/** Source-derived paths and interaction sites, before execution or coverage validation. */
public record SourceExecutionPaths(List<Path> paths, List<String> interactionFacts, List<ParameterMinimum> parameterMinimums) {
    public static final SourceExecutionPaths EMPTY = new SourceExecutionPaths(List.of(), List.of(), List.of());

    public SourceExecutionPaths {
        paths = List.copyOf(paths);
        interactionFacts = List.copyOf(interactionFacts);
        parameterMinimums = List.copyOf(parameterMinimums);
    }

    public enum Kind { EXCEPTION, BRANCH }

    public record Path(Kind kind, int sourceLine, String location, List<String> conditions, String effect) {
        public Path {
            conditions = List.copyOf(conditions);
        }
    }

    /** A minimum imposed by a resolved call on the entry point's normal path. */
    public record ParameterMinimum(String parameterName, int minimum, String evidence) { }
}
