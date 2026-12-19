package com.casc.unittestagent.toolwindow;

import com.casc.unittestagent.coverage.CoverageConfig;
import com.casc.unittestagent.model.CoverageMetric;
import com.casc.unittestagent.model.CoverageSnapshot;
import com.casc.unittestagent.service.batch.ClassDeliveryService;
import java.util.Optional;
import java.util.Set;
import junit.framework.TestCase;

public class ClassDeliveryPanelTest extends TestCase {
    public void testDeliveryOnlyAcknowledgesDraftGroupsPresentInTheWrittenFile() {
        String preview = "import a.Subject; class SampleTest { class Method_a { void a(){} } class Method_b { void b(){} } }";
        assertEquals(Set.of("Method_a", "Method_b"), ClassDeliveryService.compareGroups(preview, preview, "SampleTest").retained());
        String edited = preview.replace("void a(){}", "void a(){ new Subject(); }");
        assertEquals(Set.of("Method_b"), ClassDeliveryService.compareGroups(preview, edited, "SampleTest").retained());
        String removed = preview.replace("class Method_a { void a(){} }", "");
        assertEquals(Set.of("Method_b"), ClassDeliveryService.compareGroups(preview, removed, "SampleTest").retained());
        assertEquals(Set.of(), ClassDeliveryService.compareGroups(preview, preview.replace("import a.", "import b."), "SampleTest").retained());
    }

    public void testUnselectedFlatReceiptSurvivesAnotherMethodsClassDelivery() {
        String preview = """
                class SampleTest {
                    // region UnitMind generated tests for Sample#flat()
                    void singleMethodTest() {}
                    // endregion
                    class Method_previous { void previousTest() {} }
                    class Method_selected { void selectedTest() {} }
                }""";
        var intact = ClassDeliveryService.compareGroups(preview, preview, "SampleTest");
        assertEquals(Optional.empty(), intact.receiptUpdate("Method_flat", null));
        assertEquals(Optional.empty(), intact.receiptUpdate("Method_previous", null));
        assertEquals(Optional.of("newHash"), intact.receiptUpdate("Method_selected", "newHash"));
        String edited = preview.replace("class Method_previous { void previousTest() {} }", "")
                .replace("void selectedTest() {}", "void modifiedTest() {}");
        var partial = ClassDeliveryService.compareGroups(preview, edited, "SampleTest");
        assertEquals(Optional.empty(), partial.receiptUpdate("Method_flat", null));
        assertEquals(Optional.of(""), partial.receiptUpdate("Method_previous", null));
        assertEquals(Optional.of(""), partial.receiptUpdate("Method_selected", "newHash"));
    }

    public void testClassDeliveryCoverageUsesMeasuredThresholdsAndApplicableCounters() {
        var config = new CoverageConfig();
        config.setLineThreshold(0.90);
        config.setBranchThreshold(0.80);
        var measured = new CoverageSnapshot();
        measured.setLine(new CoverageMetric(9, 1));
        measured.setBranch(new CoverageMetric(4, 1));

        assertEquals(ClassDeliveryPanel.CoverageOutcome.UNAVAILABLE, ClassDeliveryPanel.coverageOutcome(measured, config));
        measured.setAvailable(true);
        assertEquals(ClassDeliveryPanel.CoverageOutcome.REACHED, ClassDeliveryPanel.coverageOutcome(measured, config));
        measured.setBranch(new CoverageMetric(3, 2));
        assertEquals(ClassDeliveryPanel.CoverageOutcome.BELOW_TARGET, ClassDeliveryPanel.coverageOutcome(measured, config));
        measured.setBranch(new CoverageMetric());
        assertEquals(ClassDeliveryPanel.CoverageOutcome.REACHED, ClassDeliveryPanel.coverageOutcome(measured, config));
        measured.setLine(new CoverageMetric());
        assertEquals(ClassDeliveryPanel.CoverageOutcome.NOT_APPLICABLE, ClassDeliveryPanel.coverageOutcome(measured, config));
    }
}
