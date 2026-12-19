package com.casc.unittestagent.model;

import java.util.List;

/** Source evidence for a validator whose only writes are calls to the supplied Errors argument. */
public record ValidationRules(String body, String beanType, String errorsType, List<Rule> rules) {
    public ValidationRules { rules = List.copyOf(rules); }

    /** Arguments retain their Java string literals, including escaping, after constant resolution. */
    public record Rule(String getter, String gate, boolean text, List<String> missing,
                       int maximum, List<String> tooLong) {
        public Rule {
            missing = List.copyOf(missing);
            tooLong = List.copyOf(tooLong);
        }
    }
}
