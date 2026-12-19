package com.casc.unittestagent.model;

import java.util.List;

/** Immutable class preparation plan. Descriptions may be shared; live test instances never are. */
public record FixturePlan(String owner, String sourceHash, String environmentHash, String policyHash,
                          List<String> constructors, List<String> dependencyFields, List<String> propertyBindings,
                          String verifiedFixtureCode, String verifiedFixtureHash, List<String> verifiedMethods) {
    public FixturePlan {
        constructors = List.copyOf(constructors); dependencyFields = List.copyOf(dependencyFields);
        propertyBindings = List.copyOf(propertyBindings);
        verifiedMethods = List.copyOf(verifiedMethods);
    }
    public FixturePlan(String owner, String sourceHash, String environmentHash, String policyHash,
                       List<String> constructors, List<String> dependencyFields, List<String> propertyBindings,
                       String verifiedFixtureCode, String verifiedFixtureHash) {
        this(owner, sourceHash, environmentHash, policyHash, constructors, dependencyFields, propertyBindings,
                verifiedFixtureCode, verifiedFixtureHash, List.of());
    }
    public FixturePlan verified(String code, String hash) {
        return new FixturePlan(owner, sourceHash, environmentHash, policyHash, constructors, dependencyFields,
                propertyBindings, code, hash, verifiedMethods);
    }
    public FixturePlan verified(String code, String hash, String method) {
        return new FixturePlan(owner, sourceHash, environmentHash, policyHash, constructors, dependencyFields,
                propertyBindings, code, hash, List.of(method));
    }
}
