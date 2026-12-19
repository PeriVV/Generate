package com.casc.unittestagent.model;

import java.util.List;

/** Evidence-oriented review hints. A static check cannot prove a business contract. */
public record TestQualityReport(String codeHash, List<Finding> findings, List<String> planningGaps) {
    public enum Kind { BEHAVIOR_CHECK, NO_THROW_ONLY, NO_BEHAVIOR_CHECK, NEEDS_CONFIRMATION }
    public record Finding(String method, Kind kind, int line, String message) { }
    public TestQualityReport { findings=List.copyOf(findings); planningGaps=List.copyOf(planningGaps); }
    public static TestQualityReport empty(){return new TestQualityReport("",List.of(),List.of());}
    public long checked(){return findings.stream().filter(f->f.kind()==Kind.BEHAVIOR_CHECK).count();}
    public long weak(){return findings.stream().filter(f->f.kind()==Kind.NO_THROW_ONLY||f.kind()==Kind.NO_BEHAVIOR_CHECK).count();}
    public long uncertain(){return findings.stream().filter(f->f.kind()==Kind.NEEDS_CONFIRMATION).count();}
}
