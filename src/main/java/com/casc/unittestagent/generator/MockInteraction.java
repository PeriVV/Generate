package com.casc.unittestagent.generator;

import java.util.List;

/** The preview and the test renderer consume the same before/after statements. */
record MockInteraction(List<String> stubs, List<String> checks, String exceptionType,
                       String expectedValue, boolean identity) {
    MockInteraction(List<String> stubs, List<String> checks, String exceptionType) {
        this(stubs, checks, exceptionType, "", false);
    }

    MockInteraction {
        stubs = List.copyOf(stubs);
        checks = List.copyOf(checks);
        if (identity && expectedValue.isEmpty() || !exceptionType.isEmpty() && !expectedValue.isEmpty() && !identity)
            throw new IllegalArgumentException("异常实例断言需要明确的引用");
    }
}
