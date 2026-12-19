package com.casc.unittestagent.model;

import java.util.ArrayList;
import java.util.List;

/** Scenario completion is explicit; a passing subset is never presented as the entire request. */
public class IncrementalGenerationReport {
    private boolean enabled;
    private List<String> requested = new ArrayList<>(), completed = new ArrayList<>(), deferred = new ArrayList<>();
    private List<CandidateRevision> revisions = new ArrayList<>();
    private CandidateRevision rejectedCandidate;
    private List<CandidateRevision> rejectedCandidates=new ArrayList<>();
    private String stopReason = "";
    private List<String> blocked=new ArrayList<>();
    private java.util.Map<String,List<String>> caseMappings=new java.util.LinkedHashMap<>();
    public List<String> getBlocked(){return List.copyOf(blocked);}
    public void setBlocked(List<String> value){blocked=new ArrayList<>(value);}
    public java.util.Map<String,List<String>> getCaseMappings(){var copy=new java.util.LinkedHashMap<String,List<String>>();caseMappings.forEach((k,v)->copy.put(k,List.copyOf(v)));return java.util.Map.copyOf(copy);}
    public void setCaseMappings(java.util.Map<String,List<String>> value){caseMappings=new java.util.LinkedHashMap<>(value);}
    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean value) { enabled = value; }
    public List<String> getRequested() { return List.copyOf(requested); }
    public void setRequested(List<String> value) { requested = new ArrayList<>(value); }
    public List<String> getCompleted() { return List.copyOf(completed); }
    public void setCompleted(List<String> value) { completed = new ArrayList<>(value); }
    public List<String> getDeferred() { return List.copyOf(deferred); }
    public void setDeferred(List<String> value) { deferred = new ArrayList<>(value); }
    public List<String> getPending() { return requested.stream().filter(id -> !completed.contains(id) && !deferred.contains(id)).toList(); }
    public List<CandidateRevision> getRevisions() { return List.copyOf(revisions); }
    public void setRevisions(List<CandidateRevision> value) { revisions = new ArrayList<>(value); }
    public CandidateRevision getRejectedCandidate() { return rejectedCandidate; }
    public void setRejectedCandidate(CandidateRevision value) {
        rejectedCandidate = value;
        if(value!=null && rejectedCandidates.stream().noneMatch(old->old.codeHash().equals(value.codeHash())))rejectedCandidates.add(value);
    }
    public List<CandidateRevision> getRejectedCandidates(){return rejectedCandidates.isEmpty()&&rejectedCandidate!=null?List.of(rejectedCandidate):List.copyOf(rejectedCandidates);}
    public String getStopReason() { return stopReason; }
    public void setStopReason(String value) { stopReason = value == null ? "" : value; }
}
