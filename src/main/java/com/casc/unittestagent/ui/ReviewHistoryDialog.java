package com.casc.unittestagent.ui;

import com.casc.unittestagent.service.batch.BatchReviewStore.SavedReview;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.DialogWrapper;
import com.intellij.ui.DocumentAdapter;
import com.intellij.ui.components.JBList;
import com.intellij.ui.components.JBScrollPane;
import com.intellij.ui.components.JBTextField;
import com.intellij.util.ui.JBUI;
import org.jetbrains.annotations.NotNull;

import javax.swing.*;
import javax.swing.event.DocumentEvent;
import java.awt.*;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/** Pages an already loaded catalog without reading draft files on the event thread. */
public final class ReviewHistoryDialog extends DialogWrapper {
    private static final int PAGE_SIZE = 50;
    private final List<SavedReview> reviews;
    private final JBTextField search = new JBTextField();
    private final DefaultListModel<SavedReview> rows = new DefaultListModel<>();
    private final JBList<SavedReview> list = new JBList<>(rows);
    private final JButton previous = new JButton("上一页");
    private final JButton next = new JButton("下一页");
    private final JLabel count = new JLabel();
    private List<SavedReview> matches = List.of();
    private int page;

    public ReviewHistoryDialog(Project project, List<SavedReview> reviews) {
        super(project);
        this.reviews = List.copyOf(reviews);
        setTitle("恢复审阅草稿");
        setOKButtonText("恢复");
        search.getEmptyText().setText("搜索批次、类名或方法");
        search.getAccessibleContext().setAccessibleName("搜索草稿");
        list.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        list.getEmptyText().setText("没有匹配的草稿");
        list.addListSelectionListener(event -> setOKActionEnabled(selected() != null));
        list.addMouseListener(new MouseAdapter() {
            @Override public void mouseClicked(MouseEvent event) {
                int index = list.locationToIndex(event.getPoint());
                if (event.getClickCount() == 2 && SwingUtilities.isLeftMouseButton(event)
                        && index >= 0 && list.getCellBounds(index, index).contains(event.getPoint())) doOKAction();
            }
        });
        previous.addActionListener(event -> showPage(page - 1));
        next.addActionListener(event -> showPage(page + 1));
        search.getDocument().addDocumentListener(new DocumentAdapter() {
            @Override protected void textChanged(@NotNull DocumentEvent event) { filter(); }
        });
        init();
        filter();
    }

    public SavedReview selected() { return list.getSelectedValue(); }

    @Override public JComponent getPreferredFocusedComponent() { return search; }

    @Override protected JComponent createCenterPanel() {
        var panel = new JPanel(new BorderLayout(0, JBUI.scale(8)));
        panel.setPreferredSize(JBUI.size(640, 430));
        panel.add(search, BorderLayout.NORTH);
        panel.add(new JBScrollPane(list), BorderLayout.CENTER);
        var bottom = new JPanel(new BorderLayout());
        bottom.add(new JLabel("恢复后需要重新核验运行结果。"), BorderLayout.CENTER);
        var pagination = new JPanel(new FlowLayout(FlowLayout.TRAILING));
        pagination.add(previous);
        pagination.add(count);
        pagination.add(next);
        bottom.add(pagination, BorderLayout.EAST);
        panel.add(bottom, BorderLayout.SOUTH);
        return panel;
    }

    private void filter() {
        String query = search.getText().strip().toLowerCase(Locale.ROOT);
        if (query.isEmpty()) {
            matches = reviews;
        } else {
            var terms = query.split("\\s+");
            matches = reviews.stream().filter(review -> {
                var target = review.target();
                String value = String.join(" ", review.key().batchId(), target.sourcePath(),
                        target.methodSignature(), target.displayName()).toLowerCase(Locale.ROOT);
                return Arrays.stream(terms).allMatch(value::contains);
            }).toList();
        }
        showPage(0);
    }

    private void showPage(int requested) {
        int pageCount = (matches.size() + PAGE_SIZE - 1) / PAGE_SIZE;
        page = Math.max(0, Math.min(requested, pageCount - 1));
        int start = page * PAGE_SIZE;
        rows.clear();
        rows.addAll(matches.subList(start, Math.min(start + PAGE_SIZE, matches.size())));
        if (!rows.isEmpty()) {
            list.setSelectedIndex(0);
            list.ensureIndexIsVisible(0);
        }
        setOKActionEnabled(selected() != null);
        previous.setEnabled(page > 0);
        next.setEnabled(page + 1 < pageCount);
        count.setText((pageCount == 0 ? 0 : page + 1) + " / " + pageCount + " 页 · " + matches.size() + " 项");
    }
}
