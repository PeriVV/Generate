package com.casc.unittestagent.toolwindow;

import com.casc.unittestagent.batch.*;
import com.casc.unittestagent.model.*;
import com.casc.unittestagent.parser.JavaSourceAnalyzer;
import com.casc.unittestagent.service.batch.*;
import com.intellij.testFramework.PlatformTestUtil;
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase;
import com.intellij.ui.content.*;
import javax.swing.*;
import java.awt.*;
import java.util.List;

/** Exercise the actual factory/content-manager route, including close and reopen. */
public class ReviewWorkspaceIntegrationTest extends LightJavaCodeInsightFixtureTestCase {
    private ContentManager manager;
    @Override protected void tearDown() throws Exception {
        try { if (manager != null) com.intellij.openapi.util.Disposer.dispose(manager); PlatformTestUtil.dispatchAllEventsInIdeEventQueue(); }
        finally { super.tearDown(); }
    }
    public void testReviewBackCloseReopenKeepsDraftAndDoesNotCreateDuplicateViews() throws Exception {
        var source = myFixture.addFileToProject("Review.java", "class Review { static int value(int n){return n+1;} }");
        manager = ContentFactory.getInstance().createContentManager(false, getProject());
        UnitMindToolWindowFactory.createContents(getProject(), manager);
        Content batchContent = List.of(manager.getContents()).stream().filter(c -> c.getComponent() instanceof BatchToolWindowPanel).findFirst().orElseThrow();
        var batch = (BatchToolWindowPanel)batchContent.getComponent();
        var targets = new BatchTargetCollector().collect(getProject(),List.of(source.getVirtualFile()),()->false);
        var result = new GenerationResult(); result.setMethodModel(new JavaSourceAnalyzer().analyze(source.getText(),"value"));
        var file = new GeneratedTestFile(); file.setClassName("ReviewTest"); file.setFileName("ReviewTest.java"); file.setContent("class ReviewTest { void generated(){} }"); result.setGeneratedTestFile(file);
        var session = new BatchSession(targets,1,TestStrategySelection.defaults(),"",(t,g,s,c)->result,snapshot->{});
        batch.attachSession(session); session.start();
        PlatformTestUtil.waitWithEventsDispatching("queue",()->session.snapshot().status()==BatchStatus.COMPLETED,10);
        batch.showSnapshot(session.snapshot()); var table = find(batch,JTable.class); table.setRowSelectionInterval(0,0);
        button(batch,"审阅所选结果").doClick();
        var reviewContent = manager.getSelectedContent(); assertNotSame(batchContent,reviewContent);
        var review = (UnitMindToolWindowPanel)reviewContent.getComponent();
        render(review,"review-420",420); render(batch,"batch-420",420);
        var editorField = UnitMindToolWindowPanel.class.getDeclaredField("testCodeStepPanel"); editorField.setAccessible(true);
        String manual = "class ReviewTest { void selectedManualVersion(){} }";
        ((com.casc.unittestagent.ui.step.TestCodeStepPanel)editorField.get(review)).setCode(manual);
        var immediatelySelected = BatchReviewStore.get(getProject()).selected(batch.reviewKey(targets.get(0)));
        assertEquals(manual, immediatelySelected.getGeneratedTestFile().getContent());
        assertEquals(ValidationStatus.STALE, immediatelySelected.getValidationResult().getStatus());
        button(review,"分析与策略").doClick();button(review,"返回代码审阅").doClick();
        assertEquals(manual,review.snapshotForDelivery().getGeneratedTestFile().getContent());
        button(review,"← 返回批量").doClick(); assertSame(batchContent,manager.getSelectedContent());
        assertEquals(BatchStatus.COMPLETED,session.snapshot().status()); assertEquals(0,table.getSelectedRow());
        button(batch,"审阅所选结果").doClick(); assertSame(reviewContent,manager.getSelectedContent());
        assertEquals(3,manager.getContentCount()); assertEquals(manual,review.snapshotForDelivery().getGeneratedTestFile().getContent());
        var newer=com.casc.unittestagent.batch.BatchResultCopies.copy(result);newer.getGeneratedTestFile().setContent("class ReviewTest { void newBackgroundVersion(){} }");
        review.offerBatchVersion(newer);assertEquals(manual,review.snapshotForDelivery().getGeneratedTestFile().getContent());
        // The test harness uses macOS Aqua tabs outside a native window; avoid its stale tab-layout cache on removal.
        basicTabs(manager.getComponent());
        manager.removeContent(reviewContent,true); manager.setSelectedContent(batchContent);
        button(batch,"审阅所选结果").doClick();
        var reopened=(UnitMindToolWindowPanel)manager.getSelectedContent().getComponent();
        assertNotSame(review,reopened); assertEquals(manual,reopened.snapshotForDelivery().getGeneratedTestFile().getContent());
        assertEquals(manual,BatchReviewStore.get(getProject()).selected(batch.reviewKey(targets.get(0))).getGeneratedTestFile().getContent());
    }
    private JButton button(Container parent,String label) { for (Component c:parent.getComponents()) { if(c instanceof JButton b && b.getText().equals(label))return b; if(c instanceof Container p){var b=button(p,label);if(b!=null)return b;} }return null; }
    private void basicTabs(Container parent) { if(parent instanceof JTabbedPane tabs)tabs.setUI(new javax.swing.plaf.basic.BasicTabbedPaneUI()); for(Component c:parent.getComponents())if(c instanceof Container child)basicTabs(child); }
    private void render(Container component,String name,int width) throws Exception {
        component.setSize(width,850); for(int i=0;i<4;i++)layout(component);
        var image=new java.awt.image.BufferedImage(width,850,java.awt.image.BufferedImage.TYPE_INT_RGB);var graphics=image.createGraphics();
        graphics.setColor(com.intellij.util.ui.UIUtil.getPanelBackground());graphics.fillRect(0,0,width,850);component.printAll(graphics);graphics.dispose();
        var folder=java.nio.file.Path.of(System.getProperty("unitmind.test.reportRoot"),"ui-design-quality-1.0.68");java.nio.file.Files.createDirectories(folder);
        javax.imageio.ImageIO.write(image,"png",folder.resolve(name+".png").toFile());
    }
    private void layout(Container component){component.doLayout();for(Component child:component.getComponents())if(child instanceof Container nested)layout(nested);}
    private <T> T find(Container parent,Class<T> type) { for(Component c:parent.getComponents()){if(type.isInstance(c))return type.cast(c);if(c instanceof Container p){var found=find(p,type);if(found!=null)return found;}}return null; }
}
