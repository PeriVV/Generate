package com.casc.unittestagent.service.batch;

import com.intellij.ide.util.PropertiesComponent;
import com.intellij.openapi.project.Project;

/** Project-local policy. Zero disables a limit; cleanup is always explicitly previewed. */
public record HistoryRetentionPolicy(int keepDays, int keepBatches) {
    public HistoryRetentionPolicy {
        if (keepDays < 0 || keepDays > 36500 || keepBatches < 0 || keepBatches > 100000)
            throw new IllegalArgumentException("历史保留范围无效");
    }
    public static HistoryRetentionPolicy load(Project project) {
        var properties = PropertiesComponent.getInstance(project);
        return new HistoryRetentionPolicy(value(properties, "days", 90, 36500), value(properties, "batches", 50, 100000));
    }
    public void save(Project project) {
        var properties = PropertiesComponent.getInstance(project);
        properties.setValue("unitmind.history.days", Integer.toString(keepDays));
        properties.setValue("unitmind.history.batches", Integer.toString(keepBatches));
    }
    private static int value(PropertiesComponent properties, String name, int fallback, int maximum) {
        try {
            int value = Integer.parseInt(properties.getValue("unitmind.history." + name, Integer.toString(fallback)));
            return value >= 0 && value <= maximum ? value : fallback;
        } catch (NumberFormatException invalid) { return fallback; }
    }
}
