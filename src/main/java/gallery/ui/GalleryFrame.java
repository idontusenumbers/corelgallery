package gallery.ui;

import gallery.catalog.Catalog;
import gallery.catalog.ClipartItem;
import gallery.catalog.DrawingLoader;
import gallery.codec.CcxDecoder;
import gallery.drawing.AnimatedImage;
import gallery.drawing.Drawing;
import gallery.export.Exporter;
import gallery.update.Updater;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import javax.swing.event.TreeSelectionEvent;
import javax.swing.tree.*;
import java.awt.*;
import java.awt.datatransfer.DataFlavor;
import java.awt.datatransfer.SystemFlavorMap;
import java.awt.datatransfer.Transferable;
import java.awt.datatransfer.UnsupportedFlavorException;
import java.awt.event.*;
import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.List;

public final class GalleryFrame extends JFrame {
    private static final int THUMB_MIN = 64, THUMB_MAX = 256, THUMB_DEFAULT = 128;
    /** Pages of thumbnails prepared (decoded) ahead of the visible page, in the direction of scrolling. */
    private static final int PRELOAD_PAGES = 40;
    /** Pages just scrolled past whose decoded art stays cached (never more than the pages ahead). */
    private static final int KEEP_PAST_PAGES = 40;
    /** Of those, the pages nearest the visible one (ahead, and behind) that are also kept drawn, ready to show. */
    private static final int RASTER_AHEAD_PAGES = 2, RASTER_BEHIND_PAGES = 2;
    /** Remembers the folder last chosen in "Add discs…" so the chooser opens there next time. */
    private static final java.util.prefs.Preferences PREFS = java.util.prefs.Preferences.userNodeForPackage(GalleryFrame.class);

    private final Catalog catalog;
    private final ThumbnailCache thumbs;
    private final JTextField searchField = new JTextField(30);
    private final JButton clearBtn = new JButton("Clear");
    private final JComboBox<Catalog.Filter> filterBox = new JComboBox<>(Catalog.Filter.values());
    private final JList<ClipartItem> grid = new JList<>();
    private final JLabel status = new JLabel(" ");
    private final PreviewPanel preview = new PreviewPanel();
    /** The selected item's details, a table with a row per field (see {@link #showInfo}). */
    private final JEditorPane info = new JEditorPane("text/html", "");
    private final List<String[]> infoRows = new ArrayList<>();
    private final JComboBox<Exporter.Format> formatBox = new JComboBox<>(Exporter.Format.values());
    private final JTree tree = new JTree(new DefaultTreeModel(new DefaultMutableTreeNode("No discs added")));
    private final JSlider sizeSlider = new JSlider(THUMB_MIN, THUMB_MAX, THUMB_DEFAULT);
    private final QuickLook quickLook = new QuickLook();
    private volatile int thumb = THUMB_DEFAULT;
    /** Device pixels per logical pixel where the grid was last painted (2 on Retina screens). */
    private double screenScale = 1;
    private String category = "";
    /** The keyword chosen in the tree's Keywords branch (a search scope like a folder), or null. */
    private String keyword;
    private boolean updatingTree;
    private final JCheckBoxMenuItem dupBox = new JCheckBoxMenuItem("Hide Duplicates", true);
    /** The status bar's right side: progress bars of background tasks, then the thumbnail size slider. */
    private final JPanel east = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 2));
    /** The kinds of keyword searches match (see the Search In button). */
    private final EnumSet<Catalog.KeywordSource> sources = savedSources();
    private final JButton sourcesBtn = new JButton();
    private final JMenuItem visualItem = new JMenuItem("Pause Visual Keywords");
    /** Set while the visual keyword scan runs; set to true to stop it. */
    private volatile java.util.concurrent.atomic.AtomicBoolean visualCancel;
    private int hiddenDupes;
    private final JCheckBox scopeBox = new JCheckBox("Only in selected category", true);
    private final JCheckBox wholeBox = new JCheckBox("Whole words", PREFS.getBoolean("wholeWords", false));
    private int pngSize = 1024;
    private final JButton exportBtn = new JButton("Export…");
    private final Timer searchTimer;
    private volatile int loadSerial;
    private List<ClipartItem> results = List.of();
    /** Which way the grid was last scrolled (down until the user scrolls up), and where it was. */
    private boolean scrollingDown = true;
    private int lastFirst = -1;
    /** Reused by updateWanted, which runs on every scroll step. */
    private final List<ClipartItem> todo = new ArrayList<>(), past = new ArrayList<>();

    public GalleryFrame(Catalog catalog) {
        super("Corel Gallery");
        this.catalog = catalog;
        CcxDecoder.setCmykLook(savedCmykLook());
        this.thumbs = new ThumbnailCache(catalog, THUMB_DEFAULT, SwingUtilities::invokeLater, this::repaintCell);
        setDefaultCloseOperation(EXIT_ON_CLOSE);
        setSize(1200, 800);
        AppIcon.apply(this);
        setLocationRelativeTo(null);

        filterBox.setSelectedItem(Catalog.Filter.VECTOR);

        JPanel top = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 6));
        top.add(new JLabel("Search:"));
        top.add(searchField);
        top.add(clearBtn);
        top.add(filterBox);
        top.add(sourcesBtn);
        sourcesBtn.addActionListener(e -> showSourcesMenu());
        updateSourcesButton();
        scopeBox.setToolTipText("Checked: search only inside the folder selected in the tree. Unchecked: search everything.");
        top.add(scopeBox);
        wholeBox.setToolTipText("Checked: each search word matches whole words only (\"man\" finds man and men, not manuscript). "
                + "Unchecked: it also matches the start of longer words.");
        wholeBox.addActionListener(e -> {
            PREFS.putBoolean("wholeWords", wholeBox.isSelected());
            runSearch();
        });
        top.add(wholeBox);
        dupBox.setEnabled(false);
        dupBox.setToolTipText("Hide files whose preview image is identical to another file's, keeping the copy with the smoothest geometry. "
                + "Becomes available once the previews have been compared (first run only).");
        add(top, BorderLayout.NORTH);

        JMenuBar bar = new JMenuBar();
        JMenu catMenu = new JMenu("Catalog");
        JMenuItem addItem = new JMenuItem("Add Discs…");
        addItem.addActionListener(e -> addSources());
        catMenu.add(addItem);
        JMenuItem rebuildItem = new JMenuItem("Rebuild Indexes…");
        rebuildItem.addActionListener(e -> rebuildIndexes());
        catMenu.add(rebuildItem);
        catMenu.addSeparator();
        JMenuItem reportItem = new JMenuItem("Disc Report…");
        reportItem.addActionListener(e -> showReport());
        catMenu.add(reportItem);
        catMenu.addSeparator();
        visualItem.addActionListener(e -> toggleVisualKeywords());
        visualItem.setToolTipText("Finds what each picture shows with an image model (on the Neural Engine, GPU or CPU, whichever this computer has), as extra keywords (Search In: Visual); runs in the background");
        visualItem.setEnabled(false);
        catMenu.add(visualItem);
        JMenuItem resetVisual = new JMenuItem("Reset Visual Keywords…");
        resetVisual.setToolTipText("Forgets every visual keyword and starts the scan again from the beginning");
        resetVisual.addActionListener(e -> resetVisualKeywords());
        catMenu.add(resetVisual);
        bar.add(catMenu);
        JMenu viewMenu = new JMenu("View");
        JMenu cmykMenu = new JMenu("CMYK Colours");
        ButtonGroup cmykGroup = new ButtonGroup();
        for (CcxDecoder.CmykLook look : CcxDecoder.CmykLook.values()) {
            JRadioButtonMenuItem mi = new JRadioButtonMenuItem(look == CcxDecoder.CmykLook.VIEWER
                    ? "As in the Gallery Viewer (Bright)" : "As in CorelDRAW (Print Simulation)", look == CcxDecoder.cmykLook());
            mi.setToolTipText(look == CcxDecoder.CmykLook.VIEWER
                    ? "CMYK colours converted simply, as Corel's own Gallery viewer showed them"
                    : "CMYK colours as CorelDRAW showed them on screen, simulating print: more muted");
            mi.addActionListener(e -> setCmykLook(look));
            cmykGroup.add(mi);
            cmykMenu.add(mi);
        }
        viewMenu.add(dupBox);
        viewMenu.add(cmykMenu);
        bar.add(viewMenu);
        JMenu helpMenu = new JMenu("Help");
        JMenuItem updateItem = new JMenuItem("Check for Updates…");
        updateItem.addActionListener(e -> checkForUpdates(true));
        helpMenu.add(updateItem);
        JCheckBoxMenuItem autoUpdate = new JCheckBoxMenuItem("Check for Updates at Startup", PREFS.getBoolean("updateCheck", true));
        autoUpdate.setToolTipText("Looks for a new release on GitHub once a day when the app starts");
        autoUpdate.addActionListener(e -> PREFS.putBoolean("updateCheck", autoUpdate.isSelected()));
        helpMenu.add(autoUpdate);
        bar.add(helpMenu);
        setJMenuBar(bar);

        grid.setLayoutOrientation(JList.HORIZONTAL_WRAP);
        grid.setVisibleRowCount(-1);
        applyCellSize();
        grid.setCellRenderer(new Cell());
        grid.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        grid.setTransferHandler(new DragOut());
        grid.setDragEnabled(true);
        grid.addListSelectionListener(e -> { if (!e.getValueIsAdjusting()) showSelected(); });

        info.setEditable(false);
        info.putClientProperty(JEditorPane.HONOR_DISPLAY_PROPERTIES, true);   // the UI's font, not HTML's default
        Font label = UIManager.getFont("Label.font");
        info.setFont(label.deriveFont(Math.max(9f, label.getSize2D() - 2)));   // a size below the rest of the UI
        info.setBorder(new EmptyBorder(6, 6, 6, 6));
        info.addHyperlinkListener(e -> {
            if (e.getEventType() != javax.swing.event.HyperlinkEvent.EventType.ACTIVATED) return;
            String d = e.getDescription();
            if (d == null || !d.startsWith("#")) return;
            int n = Integer.parseInt(d.substring(1));
            if (n < infoLinks.size()) infoLinks.get(n).run();
        });
        JPanel exp = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 4));
        exp.add(formatBox);
        exp.add(exportBtn);
        JPanel right = new JPanel(new BorderLayout());
        // the picture and its details share one framed container, styled like the category tree's frame
        JPanel card = new JPanel(new BorderLayout());
        card.setBorder(UIManager.getBorder("ScrollPane.border"));
        card.add(preview, BorderLayout.CENTER);
        // the details grow to fit their text, up to half of the preview pane; only beyond that do they scroll
        JScrollPane infoScroll = new JScrollPane(info, ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
                ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER) {
            @Override public Dimension getPreferredSize() {
                Insets si = getInsets(), ti = info.getInsets();
                Insets ci = card.getInsets();
                int w = card.getWidth() - ci.left - ci.right - si.left - si.right - ti.left - ti.right;
                if (w <= 0) return super.getPreferredSize();
                javax.swing.text.View v = info.getUI().getRootView(info);
                v.setSize(w, Integer.MAX_VALUE);
                int h = (int) Math.ceil(v.getPreferredSpan(javax.swing.text.View.Y_AXIS)) + ti.top + ti.bottom + si.top + si.bottom;
                return new Dimension(super.getPreferredSize().width, Math.min(h, (card.getHeight() - ci.top - ci.bottom) / 2));
            }
        };
        onEdit(info.getDocument(), () -> { card.revalidate(); card.repaint(); });
        infoScroll.setBorder(null);
        card.add(infoScroll, BorderLayout.SOUTH);
        right.add(card, BorderLayout.CENTER);
        right.add(exp, BorderLayout.SOUTH);
        right.setPreferredSize(new Dimension(300, 340));

        DefaultTreeCellRenderer rend = new DefaultTreeCellRenderer() {
            // keywords show a tag, or an eye when some picture has the keyword as a visual keyword
            @Override public Component getTreeCellRendererComponent(JTree t, Object value, boolean sel, boolean exp, boolean leaf, int row, boolean focus) {
                Component c = super.getTreeCellRendererComponent(t, value, sel, exp, leaf, row, focus);
                if (value instanceof DefaultMutableTreeNode n && n.getUserObject() instanceof KeywordNode kn)
                    setIcon(kn.visual() > 0 ? EYE_ICON : TAG_ICON);
                return c;
            }
        };
        rend.setLeafIcon(rend.getClosedIcon());   // leaf folders look like folders too
        tree.setCellRenderer(rend);
        tree.setRootVisible(false);   // two roots: Categories and Keywords
        tree.setShowsRootHandles(true);
        tree.getSelectionModel().setSelectionMode(TreeSelectionModel.SINGLE_TREE_SELECTION);
        tree.addTreeSelectionListener(this::categoryChosen);
        // clicking the node that is already highlighted (e.g. after it followed the grid selection) sends no
        // selection event, so apply it here
        tree.addMouseListener(new MouseAdapter() {
            @Override public void mouseReleased(MouseEvent e) {
                TreePath tp = tree.getPathForLocation(e.getX(), e.getY());
                if (tp != null && tp.getLastPathComponent() instanceof DefaultMutableTreeNode n
                        && n.getUserObject() instanceof CatNode cn) chooseCategory(cn.cat.prefix);
                else if (tp != null && tp.getLastPathComponent() instanceof DefaultMutableTreeNode n
                        && n.getUserObject() instanceof KeywordNode kn) chooseKeyword(kn.word);
            }
        });
        JScrollPane treeScroll = new JScrollPane(tree);
        treeScroll.setPreferredSize(new Dimension(300, 400));
        treeScroll.setMinimumSize(new Dimension(150, 100));
        right.setMinimumSize(new Dimension(150, 150));
        // left column: category tree on top; preview, details and export underneath
        JSplitPane left = new JSplitPane(JSplitPane.VERTICAL_SPLIT, treeScroll, right);
        left.setResizeWeight(0.55);
        left.setDividerLocation(400);
        left.setBorder(null);   // the outer split pane already frames it
        JScrollPane gridScroll = new JScrollPane(grid);
        gridScroll.getViewport().addChangeListener(e -> updateWanted());   // scrolled or resized
        JSplitPane outer = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, left, gridScroll);
        outer.setResizeWeight(0.0);
        outer.setDividerLocation(300);
        outer.setBorder(null);
        add(outer, BorderLayout.CENTER);

        sizeSlider.setPreferredSize(new Dimension(140, sizeSlider.getPreferredSize().height));
        sizeSlider.setFocusable(false);
        sizeSlider.setToolTipText("Thumbnail size");
        sizeSlider.addChangeListener(e -> {
            thumb = sizeSlider.getValue();
            thumbs.setSize(thumb, screenScale);
            lastFirst = -1;   // the first visible index moves with the cell size; that isn't a scroll
            applyCellSize();
            grid.repaint();
            SwingUtilities.invokeLater(this::updateWanted);
        });
        JPanel sizeBox = new JPanel(new FlowLayout(FlowLayout.RIGHT, 4, 0));
        sizeBox.add(new JLabel("▫"));
        sizeBox.add(sizeSlider);
        sizeBox.add(new JLabel("▣"));
        JPanel bottom = new JPanel(new BorderLayout());
        bottom.add(status, BorderLayout.CENTER);
        east.add(sizeBox);
        bottom.add(east, BorderLayout.EAST);
        add(bottom, BorderLayout.SOUTH);
        status.setBorder(new EmptyBorder(3, 8, 3, 8));

        setGlassPane(quickLook);
        quickLook.setVisible(false);
        grid.getInputMap(JComponent.WHEN_FOCUSED).put(KeyStroke.getKeyStroke(KeyEvent.VK_SPACE, 0), "quicklook");
        grid.getActionMap().put("quicklook", new AbstractAction() {
            public void actionPerformed(ActionEvent e) { quickLook.open(); }
        });
        int menuMask = Toolkit.getDefaultToolkit().getMenuShortcutKeyMaskEx();
        grid.getInputMap(JComponent.WHEN_FOCUSED).put(KeyStroke.getKeyStroke(KeyEvent.VK_C, menuMask), "copyImage");
        grid.getActionMap().put("copyImage", new AbstractAction() {
            public void actionPerformed(ActionEvent e) { copySelected(); }
        });
        JPopupMenu popup = buildGridMenu();
        grid.addMouseListener(new MouseAdapter() {
            @Override public void mousePressed(MouseEvent e) { maybePopup(e, popup); }
            @Override public void mouseReleased(MouseEvent e) { maybePopup(e, popup); }
            @Override public void mouseClicked(MouseEvent e) {
                if (e.getClickCount() == 2 && grid.getSelectedValue() != null) quickLook.open();
            }
        });

        searchTimer = new Timer(250, e -> runSearch());
        searchTimer.setRepeats(false);
        onEdit(searchField.getDocument(), () -> { searchTimer.restart(); clearBtn.setEnabled(!searchField.getText().isEmpty()); });
        clearBtn.setEnabled(false);
        clearBtn.setToolTipText("Clear the search (Esc)");
        clearBtn.setFocusable(false);
        clearBtn.addActionListener(e -> clearSearch());
        searchField.getInputMap(JComponent.WHEN_FOCUSED).put(KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0), "clearSearch");
        searchField.getActionMap().put("clearSearch", new AbstractAction() {
            public void actionPerformed(ActionEvent e) { clearSearch(); }
        });
        searchField.addActionListener(e -> runSearch());
        filterBox.addActionListener(e -> { rebuildTree(); runSearch(); });
        scopeBox.addActionListener(e -> runSearch());
        dupBox.addActionListener(e -> { rebuildTreeForCurrentState(); runSearch(); });
        formatBox.setSelectedItem(Exporter.Format.SVG);
        exportBtn.addActionListener(e -> doExport());
        exportBtn.setEnabled(false);

        if (catalog.isEmpty()) {
            status.setText("No discs added yet. Click “Add discs…” and choose your CorelGallery folder (or a single ISO).");
        } else {
            rebuildTree();
            runSearch();
            startDuplicateScan();
        }
        SwingUtilities.invokeLater(() -> checkForUpdates(false));   // once the window is showing
    }

    /** What each link in the details pane does: href "#n" runs the n-th. */
    private final List<Runnable> infoLinks = new ArrayList<>();

    /** A link in the details pane that runs {@code action}. */
    private String link(String text, Runnable action) {
        infoLinks.add(action);
        return "<a href=\"#" + (infoLinks.size() - 1) + "\">" + html(text) + "</a>";
    }

    /** {@code folder} ("Clipart/Animals/Birds") as " › "-separated links, each to its folder in the tree. */
    private String folderLinks(String folder) {
        StringBuilder h = new StringBuilder();
        int from = 0;
        for (String part : folder.split("/")) {
            String prefix = folder.substring(0, from + part.length()) + "/";
            if (from > 0) h.append(" › ");
            h.append(link(part, () -> goToFolder(prefix)));
            from += part.length() + 1;
        }
        return h.toString();
    }

    /** {@code words} as comma-separated links, each to its keyword in the tree. */
    private String keywordLinks(List<String> words) {
        StringBuilder h = new StringBuilder();
        for (String w : words) h.append(h.length() > 0 ? ", " : "").append(link(w, () -> goToKeyword(w)));
        return h.toString();
    }

    /** Shows {@code rows} ({label, value as HTML}) in the details pane as a two-column table. */
    private void showInfo(List<String[]> rows) {
        if (rows != infoRows) { infoRows.clear(); infoRows.addAll(rows); }
        StringBuilder h = new StringBuilder("<html><body><table width=100% cellspacing=0 cellpadding=2>");
        for (String[] r : infoRows)
            h.append("<tr><td valign=top nowrap><b>").append(html(r[0])).append("</b></td><td valign=top>").append(r[1]).append("</td></tr>");
        info.setText(h.append("</table></body></html>").toString());
        info.setCaretPosition(0);
    }

    private static String html(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    /** Runs {@code r} after every change to {@code doc}. */
    private static void onEdit(javax.swing.text.Document doc, Runnable r) {
        doc.addDocumentListener(new javax.swing.event.DocumentListener() {
            public void insertUpdate(javax.swing.event.DocumentEvent e) { r.run(); }
            public void removeUpdate(javax.swing.event.DocumentEvent e) { r.run(); }
            public void changedUpdate(javax.swing.event.DocumentEvent e) { r.run(); }
        });
    }

    private boolean hidingDupes() { return dupBox.isSelected() && catalog.duplicatesReady(); }

    private void clearSearch() {
        if (searchField.getText().isEmpty()) return;
        searchField.setText("");
        searchTimer.stop();
        runSearch();
        searchField.requestFocusInWindow();
    }

    private void rebuildTreeForCurrentState() {
        if (searchField.getText().isBlank()) rebuildTree();   // a search rebuilds the tree itself
    }

    /** Compares the previews of all CCX files in the background (cached after the first run), with a progress bar. */
    private void startDuplicateScan() {
        if (catalog.isEmpty()) return;
        dupBox.setEnabled(false);
        TaskBar bar = new TaskBar("Checking for duplicates…");
        new SwingWorker<Void, Void>() {
            protected Void doInBackground() { catalog.computeDuplicates(bar); return null; }
            protected void done() {
                bar.close();
                try { get(); } catch (Exception e) { status.setText("Duplicate check failed: " + reason(e)); return; }
                dupBox.setEnabled(true);
                dupBox.setText("Hide Duplicates (" + String.format("%,d", catalog.duplicateCount()) + ")");
                if (dupBox.isSelected()) { rebuildTreeForCurrentState(); runSearch(); }
                startPictureKeywordScan();
            }
        }.execute();
    }

    /** Reads the text, colours and style of every drawing in the background (cached after the first run). */
    private void startPictureKeywordScan() {
        TaskBar bar = new TaskBar("Reading drawings for keywords…");
        new SwingWorker<Void, Void>() {
            protected Void doInBackground() throws Exception { catalog.computePictureKeywords(bar); return null; }
            protected void done() {
                bar.close();
                try { get(); } catch (Exception e) { status.setText("Keyword scan failed: " + reason(e)); return; }
                if (!searchField.getText().isBlank()) runSearch();
                visualItem.setEnabled(true);
                if (!PREFS.getBoolean("visualPaused", false)) startVisualKeywords();
                else visualItem.setText("Resume Visual Keywords");
            }
        }.execute();
    }

    /** Every picture has its visual keywords: nothing to pause or resume until the next start finds more to do. */
    private void visualDone() {
        visualItem.setText("Visual Keywords Complete");
        visualItem.setEnabled(false);
    }

    /** Set while a running scan stops so that it can be reset. */
    private boolean resetWhenStopped;

    /** Catalog > Reset Visual Keywords: after confirming, forgets them all and scans again (stopping a running scan first). */
    private void resetVisualKeywords() {
        if (JOptionPane.showConfirmDialog(this, "Forget every visual keyword and look at every picture again?\n"
                + "This takes about ten minutes in the background.", "Reset Visual Keywords", JOptionPane.OK_CANCEL_OPTION) != JOptionPane.OK_OPTION) return;
        if (visualCancel != null) { resetWhenStopped = true; visualCancel.set(true); visualItem.setEnabled(false); return; }
        restartVisualKeywords();
    }

    private void restartVisualKeywords() {
        catalog.resetVisualKeywords();
        if (searchField.getText().isBlank()) refreshKeywordsBranch();
        PREFS.putBoolean("visualPaused", false);
        startVisualKeywords();
    }

    /** Catalog > Pause / Resume Visual Keywords: a pause lasts across restarts until resumed. */
    private void toggleVisualKeywords() {
        boolean pause = visualCancel != null;
        PREFS.putBoolean("visualPaused", pause);
        if (pause) { visualCancel.set(true); visualItem.setEnabled(false); }
        else startVisualKeywords();
    }

    /**
     * The visual keyword scan, in the background from startup (after the text, colour and style pass): downloads the
     * visual model the first time (see VisualModel), then does every picture not done yet, about ten minutes for the whole
     * library.  Resumable: a paused or interrupted scan carries on from where it was.
     */
    private void startVisualKeywords() {
        if (catalog.isEmpty() || visualCancel != null) return;
        int[] cov = catalog.visualCoverage();
        if (cov[0] >= cov[1]) { visualDone(); return; }   // every picture done: nothing to load the model for
        visualItem.setText("Pause Visual Keywords");
        visualItem.setEnabled(true);
        java.util.concurrent.atomic.AtomicBoolean cancel = new java.util.concurrent.atomic.AtomicBoolean();
        visualCancel = cancel;
        TaskBar bar = new TaskBar("Visually tagging images…");
        // while it runs, the tree's Keywords branch takes in the new keywords (when there is no search to disturb)
        Timer live = new Timer(1_000, e -> { if (searchField.getText().isBlank()) refreshKeywordsBranch(); });
        live.start();
        new SwingWorker<Void, Void>() {
            protected Void doInBackground() throws Exception {
                catalog.computeVisualKeywords(bar, cancel::get);
                return null;
            }
            protected void done() {
                live.stop();
                bar.close();
                visualCancel = null;
                if (searchField.getText().isBlank()) refreshKeywordsBranch();
                visualItem.setText("Resume Visual Keywords");
                visualItem.setEnabled(true);
                int[] c = catalog.visualCoverage();
                try {
                    get();
                    status.setText((cancel.get() ? "Visual tagging paused: " : "Visual tagging done: ")
                            + String.format("%,d of %,d pictures", c[0], c[1]));
                    if (!cancel.get()) visualDone();
                } catch (Exception e) {
                    status.setText("Visual tagging failed: " + reason(e));
                }
                if (!searchField.getText().isBlank()) runSearch();
                if (resetWhenStopped) { resetWhenStopped = false; restartVisualKeywords(); }
            }
        }.execute();
    }

    /** A progress bar in the status bar for one background task, fed as a {@link Catalog.Progress} from any thread. */
    private final class TaskBar implements Catalog.Progress {
        private final JProgressBar bar = new JProgressBar();
        private volatile long last;

        TaskBar(String text) {
            bar.setStringPainted(true);
            bar.setPreferredSize(new Dimension(320, 18));
            bar.setIndeterminate(true);
            bar.setString(text);
            east.add(bar, 0);
            east.revalidate();
        }

        @Override public void update(String phase, int done, int total) {
            long now = System.currentTimeMillis();
            if (done != total && now - last < 120) return;   // at most ~8 updates a second
            last = now;
            SwingUtilities.invokeLater(() -> {
                bar.setIndeterminate(false);
                bar.setMaximum(Math.max(1, total));
                bar.setValue(done);
                bar.setString(phase + "  " + String.format("%,d / %,d", done, total));
            });
        }

        void close() {
            east.remove(bar);
            east.revalidate();
            east.repaint();
        }
    }

    private static EnumSet<Catalog.KeywordSource> savedSources() {
        EnumSet<Catalog.KeywordSource> s = EnumSet.noneOf(Catalog.KeywordSource.class);
        for (String n : PREFS.get("keywordSources", "").split(","))
            try { s.add(Catalog.KeywordSource.valueOf(n)); } catch (IllegalArgumentException ignored) { }
        if (s.isEmpty()) return EnumSet.allOf(Catalog.KeywordSource.class);
        for (Catalog.KeywordSource k : Catalog.KeywordSource.values()) if (!k.optional()) s.add(k);   // always searched
        return s;
    }

    /** The Search In menu: which kinds of keyword a search term may match (colours and style always). */
    private void showSourcesMenu() {
        JPopupMenu m = new JPopupMenu();
        for (Catalog.KeywordSource src : Catalog.KeywordSource.values()) {
            if (!src.optional()) continue;
            JCheckBoxMenuItem mi = new JCheckBoxMenuItem(src.label, sources.contains(src));
            mi.addActionListener(e -> {
                if (mi.isSelected()) sources.add(src);
                else if (sources.stream().filter(Catalog.KeywordSource::optional).count() > 1) sources.remove(src);
                else mi.setSelected(true);   // keep at least one
                PREFS.put("keywordSources", String.join(",", sources.stream().map(Enum::name).toList()));
                updateSourcesButton();
                runSearch();
            });
            m.add(mi);
        }
        m.show(sourcesBtn, 0, sourcesBtn.getHeight());
    }

    private void updateSourcesButton() {
        List<Catalog.KeywordSource> chosen = sources.stream().filter(Catalog.KeywordSource::optional).toList();
        long n = java.util.Arrays.stream(Catalog.KeywordSource.values()).filter(Catalog.KeywordSource::optional).count();
        sourcesBtn.setText(chosen.size() == n ? "Search in: all ▾" : "Search in: " + chosen.size() + " of " + n + " ▾");
        sourcesBtn.setToolTipText("Search in: " + String.join(", ", chosen.stream().map(s -> s.label).toList())
                + " (colours and style always)");
    }

    /**
     * Moves the thumbnail window: prepare the visible page, then {@link #PRELOAD_PAGES} pages ahead in the direction
     * of scrolling; keep up to {@link #KEEP_PAST_PAGES} pages just scrolled past, never more than there are ahead.
     * The nearest {@link #RASTER_AHEAD_PAGES} / {@link #RASTER_BEHIND_PAGES} pages are kept drawn; the rest as art.
     */
    private void updateWanted() {
        ListModel<ClipartItem> m = grid.getModel();
        int n = m.getSize();
        int first = grid.getFirstVisibleIndex(), last = Math.min(grid.getLastVisibleIndex(), n - 1);
        if (first < 0 || last < first) { thumbs.clearQueue(); return; }
        if (lastFirst >= 0 && first != lastFirst) scrollingDown = first > lastFirst;
        lastFirst = first;

        int page = last - first + 1;
        todo.clear();
        past.clear();
        for (int i = first; i <= last; i++) todo.add(m.getElementAt(i));
        int ahead = 0;
        for (int d = 1; d <= page * PRELOAD_PAGES; d++, ahead++) {   // nearest first
            int i = scrollingDown ? last + d : first - d;
            if (i < 0 || i >= n) break;
            todo.add(m.getElementAt(i));
        }
        int pastCount = Math.min(page * KEEP_PAST_PAGES, ahead);
        for (int d = 1; d <= pastCount; d++) {
            int i = scrollingDown ? first - d : last + d;
            if (i < 0 || i >= n) break;
            past.add(m.getElementAt(i));
        }
        thumbs.setWindow(todo, page + Math.min(ahead, page * RASTER_AHEAD_PAGES), past, Math.min(past.size(), page * RASTER_BEHIND_PAGES));
    }

    /** Repaints the cell showing {@code it}, if it is on screen (finished prefetches cause no repaint). */
    private void repaintCell(ClipartItem it) {
        ListModel<ClipartItem> m = grid.getModel();
        int first = grid.getFirstVisibleIndex(), last = Math.min(grid.getLastVisibleIndex(), m.getSize() - 1);
        for (int i = Math.max(first, 0); i <= last; i++) {
            if (m.getElementAt(i) == it) {
                Rectangle r = grid.getCellBounds(i, i);
                if (r != null) grid.repaint(r);
            }
        }
    }

    private void applyCellSize() {
        grid.setFixedCellWidth(thumb + 24);
        grid.setFixedCellHeight(thumb + 40);
    }

    // ------------------------------------------------------------ category tree

    /** A keyword from Corel's index only: an outline tag in the text colour. */
    private static final Icon TAG_ICON = new KeywordIcon(false);
    /** A keyword some picture has as a visual keyword (found by the visual model): an eye, in an accent blue. */
    private static final Icon EYE_ICON = new KeywordIcon(true);

    /**
     * The keyword icons, drawn as shapes so they are sharp at any screen scale.  In the tree's text colour, not the
     * label's: the selection highlight covers only the text, so a selected label's white would vanish beside it.
     */
    private record KeywordIcon(boolean eye) implements Icon {
        @Override public int getIconWidth() { return 16; }
        @Override public int getIconHeight() { return 16; }

        @Override public void paintIcon(Component c, Graphics g0, int x, int y) {
            Graphics2D g = (Graphics2D) g0.create();
            try {
                g.translate(x, y);
                g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
                g.setStroke(new BasicStroke(1.3f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                Component tree = SwingUtilities.getAncestorOfClass(JTree.class, c);
                Color fg = (tree != null ? tree : c).getForeground();
                if (eye) {
                    g.setColor(new Color(0x3D7BD9));
                    java.awt.geom.Path2D lid = new java.awt.geom.Path2D.Double();
                    lid.moveTo(1.5, 8);
                    lid.quadTo(8, 1, 14.5, 8);
                    lid.quadTo(8, 15, 1.5, 8);
                    lid.closePath();
                    g.draw(lid);
                    g.fill(new java.awt.geom.Ellipse2D.Double(5.4, 5.4, 5.2, 5.2));
                } else {
                    g.setColor(new Color(fg.getRed(), fg.getGreen(), fg.getBlue(), 170));
                    java.awt.geom.Path2D tag = new java.awt.geom.Path2D.Double();   // a luggage tag, point to the left
                    tag.moveTo(1.5, 8);
                    tag.lineTo(6, 3.5);
                    tag.lineTo(14.5, 3.5);
                    tag.lineTo(14.5, 12.5);
                    tag.lineTo(6, 12.5);
                    tag.closePath();
                    g.draw(tag);
                    g.draw(new java.awt.geom.Ellipse2D.Double(5.2, 6.7, 2.6, 2.6));
                }
            } finally {
                g.dispose();
            }
        }
    }

    private static final class CatNode {
        final Catalog.Category cat;
        CatNode(Catalog.Category c) { cat = c; }
        @Override public String toString() { return cat.name + "  (" + cat.count + ")"; }
    }

    /** A keyword in the tree's Keywords branch, with how many shown items have it. */
    /** {@code visual}: how many of them have it as a visual keyword (such keywords show an eye). */
    private record KeywordNode(String word, int count, int visual) {
        @Override public String toString() { return word + "  (" + count + ")"; }
    }

    private static DefaultMutableTreeNode toNode(Catalog.Category c) {
        DefaultMutableTreeNode n = new DefaultMutableTreeNode(new CatNode(c));
        for (Catalog.Category k : c.children) n.add(toNode(k));
        return n;
    }

    /** The Keywords branch: Corel's and the visual keywords of {@code items}, in folders by first letter. */
    private DefaultMutableTreeNode keywordsNode(List<ClipartItem> items) {
        SortedMap<String, int[]> counts = catalog.keywordCounts(items);
        DefaultMutableTreeNode root = new DefaultMutableTreeNode("Keywords  (" + String.format("%,d", counts.size()) + ")");
        Map<String, DefaultMutableTreeNode> letters = new TreeMap<>();
        counts.forEach((word, n) -> {
            char c = Character.toUpperCase(word.charAt(0));
            String letter = c >= 'A' && c <= 'Z' ? String.valueOf(c) : "#";
            letters.computeIfAbsent(letter, k -> new DefaultMutableTreeNode(k)).add(new DefaultMutableTreeNode(new KeywordNode(word, n[0], n[1]), false));
        });
        letters.values().forEach(l -> { l.setUserObject(l.getUserObject() + "  (" + String.format("%,d", l.getChildCount()) + ")"); root.add(l); });
        return root;
    }

    /** The items the tree counts without a search: everything the type filter shows. */
    private List<ClipartItem> shownItems() {
        Catalog.Filter f = (Catalog.Filter) filterBox.getSelectedItem();
        List<ClipartItem> all = catalog.search("", f, "", sources);
        return hidingDupes() && f != Catalog.Filter.WEBART ? catalog.withoutDuplicates(all) : all;
    }

    /** Rebuilds the tree for the current type filter, keeping the selected folder if it still exists. */
    private void rebuildTree() {
        Catalog.Filter f = (Catalog.Filter) filterBox.getSelectedItem();
        rebuildTree(catalog.categories(f, hidingDupes()), f == Catalog.Filter.WEBART ? List.of() : shownItems(), false);
    }

    private boolean treeFiltered;
    private String treeSig = "";

    private static StringBuilder treeSig(Catalog.Category c, StringBuilder sb) {
        sb.append(c.prefix).append(':').append(c.count).append(';');
        for (Catalog.Category k : c.children) treeSig(k, sb);
        return sb;
    }

    /** The tree's two roots: Categories (the folders of {@code cats}) and Keywords (those of {@code items}). */
    private void rebuildTree(Catalog.Category cats, List<ClipartItem> items, boolean expandAll) {
        treeFiltered = expandAll;
        DefaultMutableTreeNode top = new DefaultMutableTreeNode(), root = toNode(cats);
        top.add(root);
        DefaultMutableTreeNode words = keywordsNode(items);
        if (words.getChildCount() > 0) top.add(words);
        updatingTree = true;
        try {
            tree.setModel(new DefaultTreeModel(top));
            DefaultMutableTreeNode sel = root;
            if (keyword != null) {
                sel = findKeyword(words, keyword);
                if (sel == null) { keyword = null; sel = root; }
            } else if (!category.isEmpty()) {
                // deepest surviving node on the way to the chosen folder (the folder itself may have no matches)
                DefaultMutableTreeNode cur = root;
                outer:
                while (true) {
                    for (int i = 0; i < cur.getChildCount(); i++) {
                        DefaultMutableTreeNode ch = (DefaultMutableTreeNode) cur.getChildAt(i);
                        String p = ((CatNode) ch.getUserObject()).cat.prefix;
                        if (category.regionMatches(true, 0, p, 0, p.length())) {
                            cur = ch;
                            sel = ch;
                            if (p.length() == category.length()) break outer;
                            continue outer;
                        }
                    }
                    break;
                }
                category = sel == root ? "" : ((CatNode) sel.getUserObject()).cat.prefix;
            }
            tree.expandPath(new TreePath(root.getPath()));
            if (expandAll && countNodes(root) <= 400) expandAll(root);
            TreePath path = new TreePath(sel.getPath());
            tree.setSelectionPath(path);
            if (sel != root) tree.scrollPathToVisible(path);
        } finally {
            updatingTree = false;
        }
    }

    /**
     * Rebuilds just the tree's Keywords branch for the items shown, keeping which letters are open and the chosen
     * keyword highlighted (without searching again), and leaving the Categories branch alone.
     */
    private void refreshKeywordsBranch() {
        if (refreshingKeywords || filterBox.getSelectedItem() == Catalog.Filter.WEBART) return;
        refreshingKeywords = true;
        Catalog.Filter f = (Catalog.Filter) filterBox.getSelectedItem();
        boolean hide = hidingDupes();
        EnumSet<Catalog.KeywordSource> src = EnumSet.copyOf(sources);   // read on the UI thread
        new SwingWorker<DefaultMutableTreeNode, Void>() {
            // the counting (~100 ms) off the UI thread; only the swap happens on it
            protected DefaultMutableTreeNode doInBackground() {
                List<ClipartItem> all = catalog.search("", f, "", src);
                return keywordsNode(hide ? catalog.withoutDuplicates(all) : all);
            }
            protected void done() {
                refreshingKeywords = false;
                try {
                    if (searchField.getText().isBlank() && filterBox.getSelectedItem() == f) installKeywordsBranch(get());
                } catch (Exception ignored) {
                }
            }
        }.execute();
    }

    private boolean refreshingKeywords;

    /** Swaps a freshly built Keywords branch into the tree (UI thread). */
    private void installKeywordsBranch(DefaultMutableTreeNode words) {
        if (!(tree.getModel() instanceof DefaultTreeModel model) || !(model.getRoot() instanceof DefaultMutableTreeNode top)
                || top.getChildCount() == 0) return;
        DefaultMutableTreeNode old = top.getChildCount() > 1 ? (DefaultMutableTreeNode) top.getChildAt(1) : null;
        java.util.Set<String> open = new java.util.HashSet<>();
        boolean branchOpen = old != null && tree.isExpanded(new TreePath(old.getPath()));
        if (old != null)
            for (int i = 0; i < old.getChildCount(); i++) {
                DefaultMutableTreeNode l = (DefaultMutableTreeNode) old.getChildAt(i);
                if (tree.isExpanded(new TreePath(l.getPath()))) open.add(letterOf(l));
            }
        boolean was = updatingTree;
        updatingTree = true;
        try {
            if (old != null) model.removeNodeFromParent(old);
            if (words.getChildCount() == 0) return;
            model.insertNodeInto(words, top, 1);
            if (branchOpen) tree.expandPath(new TreePath(words.getPath()));
            for (int i = 0; i < words.getChildCount(); i++) {
                DefaultMutableTreeNode l = (DefaultMutableTreeNode) words.getChildAt(i);
                if (open.contains(letterOf(l))) tree.expandPath(new TreePath(l.getPath()));
            }
            if (keyword != null) {
                DefaultMutableTreeNode n = findKeyword(words, keyword);
                if (n != null) tree.setSelectionPath(new TreePath(n.getPath()));
            }
        } finally {
            updatingTree = was;
        }
    }

    /** A letter folder's letter (its label without the count). */
    private static String letterOf(DefaultMutableTreeNode letter) {
        String s = String.valueOf(letter.getUserObject());
        int sp = s.indexOf(' ');
        return sp < 0 ? s : s.substring(0, sp);
    }

    private void expandAll(DefaultMutableTreeNode n) {
        tree.expandPath(new TreePath(n.getPath()));
        for (int i = 0; i < n.getChildCount(); i++) expandAll((DefaultMutableTreeNode) n.getChildAt(i));
    }

    private static DefaultMutableTreeNode findKeyword(DefaultMutableTreeNode words, String word) {
        for (int i = 0; i < words.getChildCount(); i++) {
            DefaultMutableTreeNode letter = (DefaultMutableTreeNode) words.getChildAt(i);
            for (int k = 0; k < letter.getChildCount(); k++) {
                DefaultMutableTreeNode n = (DefaultMutableTreeNode) letter.getChildAt(k);
                if (n.getUserObject() instanceof KeywordNode kn && kn.word().equals(word)) return n;
            }
        }
        return null;
    }

    private static int countNodes(DefaultMutableTreeNode n) {
        int c = 1;
        for (int i = 0; i < n.getChildCount(); i++) c += countNodes((DefaultMutableTreeNode) n.getChildAt(i));
        return c;
    }

    private void categoryChosen(TreeSelectionEvent e) {
        if (updatingTree) return;
        Object o = tree.getLastSelectedPathComponent();
        if (!(o instanceof DefaultMutableTreeNode n)) return;
        if (n.getUserObject() instanceof CatNode cn) chooseCategory(cn.cat.prefix);
        else if (n.getUserObject() instanceof KeywordNode kn) chooseKeyword(kn.word());
    }

    /** The user picked a folder: it becomes the search scope (and turns the scope checkbox on). */
    private void chooseCategory(String prefix) {
        if (keyword == null && prefix.equals(category) && scopeBox.isSelected()) return;
        keyword = null;
        category = prefix;
        scopeBox.setSelected(true);
        runSearch();
    }

    /** The user picked a keyword: only items with it are shown (with the search, if any), across all folders. */
    private void chooseKeyword(String word) {
        if (word.equals(keyword) && scopeBox.isSelected()) return;
        keyword = word;
        category = "";
        scopeBox.setSelected(true);
        runSearch();
    }

    /**
     * A link in the details pane: selects folder {@code prefix} ('/'-terminated) in the tree, as clicking it there does.
     * If the search has left it out of the tree, the search is cleared first.
     */
    private void goToFolder(String prefix) {
        DefaultMutableTreeNode n = folderNode(prefix);
        if (!(n != null && n.getUserObject() instanceof CatNode cn && cn.cat.prefix.equalsIgnoreCase(prefix))
                && !searchField.getText().isEmpty()) {
            clearSearch();
            n = folderNode(prefix);
        }
        if (n != null && n.getUserObject() instanceof CatNode cn && cn.cat.prefix.equalsIgnoreCase(prefix)) selectInTree(n);
        else chooseCategory(prefix);
    }

    /** A link in the details pane: selects keyword {@code word} (any spelling of it) in the tree's Keywords branch. */
    private void goToKeyword(String word) {
        DefaultMutableTreeNode n = keywordNode(word);
        if (n == null && !searchField.getText().isEmpty()) {
            clearSearch();
            n = keywordNode(word);
        }
        if (n != null) selectInTree(n);
        else chooseKeyword(word);
    }

    /** Selects {@code n} in the tree and scrolls to it; the tree's listener then shows what it holds. */
    private void selectInTree(DefaultMutableTreeNode n) {
        TreePath path = new TreePath(n.getPath());
        tree.setSelectionPath(path);
        tree.scrollPathToVisible(path);
    }

    /** The tree's node for keyword {@code word}, matched as a keyword (case, plurals and possessives folded), or null. */
    private DefaultMutableTreeNode keywordNode(String word) {
        if (!(tree.getModel().getRoot() instanceof DefaultMutableTreeNode top) || top.getChildCount() < 2) return null;
        DefaultMutableTreeNode words = (DefaultMutableTreeNode) top.getChildAt(1);
        DefaultMutableTreeNode exact = findKeyword(words, word);
        if (exact != null) return exact;
        String key = Catalog.keywordKey(word);
        for (int i = 0; i < words.getChildCount(); i++) {
            DefaultMutableTreeNode letter = (DefaultMutableTreeNode) words.getChildAt(i);
            for (int k = 0; k < letter.getChildCount(); k++) {
                DefaultMutableTreeNode n = (DefaultMutableTreeNode) letter.getChildAt(k);
                if (n.getUserObject() instanceof KeywordNode kn && Catalog.keywordKey(kn.word()).equals(key)) return n;
            }
        }
        return null;
    }

    /** The deepest folder node of the tree on the way to {@code folder} ('/'-terminated; the Categories root for ""). */
    private DefaultMutableTreeNode folderNode(String folder) {
        if (!(tree.getModel().getRoot() instanceof DefaultMutableTreeNode top) || top.getChildCount() == 0) return null;
        DefaultMutableTreeNode cur = (DefaultMutableTreeNode) top.getChildAt(0);   // Categories
        outer:
        while (cur.getChildCount() > 0) {
            for (int i = 0; i < cur.getChildCount(); i++) {
                DefaultMutableTreeNode ch = (DefaultMutableTreeNode) cur.getChildAt(i);
                if (!(ch.getUserObject() instanceof CatNode cn)) continue;
                String p = cn.cat.prefix;
                if (folder.length() >= p.length() && folder.regionMatches(true, 0, p, 0, p.length())) {
                    cur = ch;
                    if (p.length() == folder.length()) break outer;
                    continue outer;
                }
            }
            break;
        }
        return cur;
    }

    /** Moves the tree highlight to the folder holding {@code it}, expanding parents. Does not change the search scope. */
    private void revealInTree(ClipartItem it) {
        if (keyword != null) return;   // a keyword is chosen: leave that highlighted
        String folder = it.folder() == null ? "" : it.folder() + "/";
        DefaultMutableTreeNode cur = folderNode(folder);
        if (cur == null) return;
        TreePath path = new TreePath(cur.getPath());
        boolean was = updatingTree;
        updatingTree = true;
        try {
            tree.setSelectionPath(path);
            tree.scrollPathToVisible(path);
        } finally {
            updatingTree = was;
        }
    }

    private void runSearch() {
        String q = searchField.getText();
        Catalog.Filter f = (Catalog.Filter) filterBox.getSelectedItem();
        thumbs.clearQueue();
        boolean hide = hidingDupes() && f != Catalog.Filter.WEBART;
        if (q.isBlank()) {
            if (treeFiltered) rebuildTree();
            List<ClipartItem> raw = catalog.search(q, f, scopeBox.isSelected() ? category : "", sources, wholeBox.isSelected());
            if (keyword != null && scopeBox.isSelected()) raw = catalog.withKeyword(raw, keyword);
            results = hide ? catalog.withoutDuplicates(raw) : raw;
            hiddenDupes = raw.size() - results.size();
        } else {
            // search everywhere first so the tree can show only the folders that contain matches
            List<ClipartItem> rawAll = catalog.search(q, f, "", sources, wholeBox.isSelected());
            List<ClipartItem> all = hide ? catalog.withoutDuplicates(rawAll) : rawAll;
            Catalog.Category cats = catalog.categories(all);
            String sig = treeSig(cats, new StringBuilder()).toString();
            if (!treeFiltered || !sig.equals(treeSig)) rebuildTree(cats, all, true);   // same folders: leave the tree alone (keeps clicks/expansion)
            treeSig = sig;
            if (keyword != null && scopeBox.isSelected()) {
                List<ClipartItem> rawSub = catalog.withKeyword(rawAll, keyword);
                results = hide ? catalog.withoutDuplicates(rawSub) : rawSub;
                hiddenDupes = rawSub.size() - results.size();
            } else if (!scopeBox.isSelected() || category.isEmpty()) { results = all; hiddenDupes = rawAll.size() - all.size(); }
            else {
                String cat = category;
                List<ClipartItem> sub = new ArrayList<>(), rawSub = new ArrayList<>();
                for (ClipartItem it : rawAll)
                    if ((it.folder() + "/").regionMatches(true, 0, cat, 0, cat.length())) rawSub.add(it);
                results = hide ? catalog.withoutDuplicates(rawSub) : rawSub;
                hiddenDupes = rawSub.size() - results.size();
            }
        }
        scrollingDown = true;   // new results start at the top
        lastFirst = -1;
        grid.setModel(new AbstractListModel<>() {
            final List<ClipartItem> r = results;
            public int getSize() { return r.size(); }
            public ClipartItem getElementAt(int i) { return r.get(i); }
        });
        SwingUtilities.invokeLater(this::updateWanted);   // after the list has laid itself out
        status.setText(results.size() + " match" + (results.size() == 1 ? "" : "es")
                + (hiddenDupes > 0 ? " (" + String.format("%,d", hiddenDupes) + " duplicate" + (hiddenDupes == 1 ? "" : "s") + " hidden)" : "") + "  ·  " + catalog.itemCount()
                + " files indexed" + (catalog.webArtCount() > 0 ? "  ·  " + catalog.webArtCount() + " web-art GIFs" : "") + (catalog.hasCorelIndex() ? "  ·  Corel keywords on (" + catalog.corelKeywordCount() + ")" : ""));
        showSelected();
    }

    private static CcxDecoder.CmykLook savedCmykLook() {
        try {
            return CcxDecoder.CmykLook.valueOf(PREFS.get("cmykLook", CcxDecoder.CmykLook.VIEWER.name()));
        } catch (IllegalArgumentException e) {
            return CcxDecoder.CmykLook.VIEWER;
        }
    }

    /** Switches the CMYK look: saved, and every vector drawing shown is decoded again. Exports follow it too. */
    private void setCmykLook(CcxDecoder.CmykLook look) {
        if (look == CcxDecoder.cmykLook()) return;
        PREFS.put("cmykLook", look.name());
        CcxDecoder.setCmykLook(look);
        thumbs.reloadVectors();
        showSelected();
        if (quickLook.isVisible()) quickLook.load();
    }

    private void showSelected() {
        ClipartItem it = grid.getSelectedValue();
        exportBtn.setEnabled(it != null);
        if (it == null) { preview.set(null, null); infoLinks.clear(); showInfo(List.of()); return; }
        revealInTree(it);
        int serial = ++loadSerial;
        Exporter.Format cur = (Exporter.Format) formatBox.getSelectedItem();
        if (!it.isVector() && cur.vector)
            formatBox.setSelectedItem(Exporter.Format.PNG);   // bitmaps can't be exported as vectors
        // values are HTML: folders and the tree's keywords (Corel's and the visual ones) link to them in the tree
        infoLinks.clear();
        List<String[]> rows = new ArrayList<>();
        rows.add(new String[]{"File", html(it.fileName())});
        rows.add(new String[]{"Disc", html(it.sourceName().replaceAll("(?i)\\.iso$", ""))});
        if (it.folder() != null && !it.folder().isEmpty()) rows.add(new String[]{"Folder", folderLinks(it.folder())});
        rows.add(new String[]{"Size", String.format("%,d bytes", it.size())});
        List<ClipartItem> twins = catalog.duplicatesOf(it);
        if (!twins.isEmpty()) {
            StringBuilder t = new StringBuilder();
            for (int i = 0; i < Math.min(4, twins.size()); i++) {
                ClipartItem tw = twins.get(i);
                t.append(i > 0 ? "; " : "").append(html(tw.sourceName().replaceAll("(?i)\\.iso$", ""))).append(" › ");
                if (tw.folder() != null && !tw.folder().isEmpty()) t.append(folderLinks(tw.folder())).append(" › ");
                t.append(html(tw.fileName()));
            }
            if (twins.size() > 4) t.append(" … +").append(twins.size() - 4);
            rows.add(new String[]{hidingDupes() ? "Copies (hidden)" : "Copies", t.toString()});
        }
        // Corel's keywords and the visual model's are both keywords, from different places: rows of their own, then the rest
        Map<Catalog.KeywordSource, List<String>> pw = catalog.pictureKeywordsOf(it);
        List<String> kw = catalog.keywordsOf(it);
        if (!kw.isEmpty()) rows.add(new String[]{"Corel keywords", keywordLinks(kw)});
        List<String> visual = pw.remove(Catalog.KeywordSource.VISUAL);
        if (visual != null) rows.add(new String[]{"Visual keywords", keywordLinks(visual)});
        pw.forEach((src, words) -> rows.add(new String[]{src.label, html(String.join(", ", words))}));
        showInfo(rows);
        preview.set(null, "Loading…");
        new SwingWorker<Drawing, Void>() {
            protected Drawing doInBackground() throws Exception { return DrawingLoader.load(catalog, it); }
            protected void done() {
                if (serial != loadSerial) return;
                try {
                    Drawing d = get();
                    preview.set(d, null);
                    if (d instanceof AnimatedImage a && a.frameCount() > 1) {
                        formatBox.setSelectedItem(Exporter.Format.ORIGINAL);   // keeps the animation
                        infoRows.add(new String[]{"Animation", a.frameCount() + " frames"});
                        showInfo(infoRows);
                    }
                }
                catch (Exception e) {
                    preview.set(null, "Cannot display: " + reason(e));
                }
            }
        }.execute();
    }

    private void addSources() {
        File last = new File(PREFS.get("lastDiscDir", System.getProperty("user.home")));
        JFileChooser fc = new JFileChooser(last.isDirectory() ? last : new File(System.getProperty("user.home")));
        fc.setFileSelectionMode(JFileChooser.FILES_AND_DIRECTORIES);
        fc.setDialogTitle("Choose a folder of disc images, a single ISO, or a folder of clipart");
        if (fc.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return;
        Path p = fc.getSelectedFile().toPath();
        File dir = fc.getSelectedFile().isDirectory() ? fc.getSelectedFile() : fc.getSelectedFile().getParentFile();
        if (dir != null) PREFS.put("lastDiscDir", dir.getAbsolutePath());
        runScan("Scanning…", log -> catalog.addPath(p, log));
    }

    private void rebuildIndexes() {
        if (catalog.isEmpty()) {
            JOptionPane.showMessageDialog(this, "No discs have been added yet.", "Rebuild Indexes", JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        int ok = JOptionPane.showConfirmDialog(this,
                "Re-read every disc and rebuild the file index, long names, Corel keywords and duplicate groups?\n"
                        + "This reads all discs again and the duplicate check runs from scratch.",
                "Rebuild Indexes", JOptionPane.OK_CANCEL_OPTION, JOptionPane.QUESTION_MESSAGE);
        if (ok != JOptionPane.OK_OPTION) return;
        runScan("Rebuilding indexes…", catalog::rebuildAll);
    }

    private interface ScanTask { void run(java.util.function.Consumer<String> log) throws Exception; }

    /** Runs a catalog scan in the background behind a modal log window, then refreshes the tree, grid and duplicates. */
    private void runScan(String title, ScanTask task) {
        JDialog dlg = new JDialog(this, title, true);
        JTextArea log = new JTextArea(14, 60);
        log.setEditable(false);
        dlg.add(new JScrollPane(log));
        dlg.pack();
        dlg.setLocationRelativeTo(this);
        new SwingWorker<Void, String>() {
            protected Void doInBackground() throws Exception {
                task.run(this::publish);
                return null;
            }
            protected void process(List<String> l) { for (String s : l) log.append(s + "\n"); }
            protected void done() {
                dlg.dispose();
                try { get(); } catch (Exception e) { JOptionPane.showMessageDialog(GalleryFrame.this, reason(e)); }
                rebuildTree();
                runSearch();
                startDuplicateScan();
            }
        }.execute();
        dlg.setVisible(true);
    }

    private void showReport() {
        JTextArea t = new JTextArea(catalog.report(), 30, 100);
        t.setEditable(false);
        t.setCaretPosition(0);
        JOptionPane.showMessageDialog(this, new JScrollPane(t), "Disc report", JOptionPane.PLAIN_MESSAGE);
    }

    // ------------------------------------------------------------------ updates

    /** At most one check or download at a time. */
    private boolean updateBusy;

    /**
     * Looks for a newer release on GitHub and offers to install it. Asked for ({@code manual}), it always reports what it
     * found; at startup it runs at most once a day, only in a built copy, stays quiet on errors and when there is
     * nothing new, and leaves out a version the user chose to skip.
     */
    private void checkForUpdates(boolean manual) {
        if (updateBusy) return;
        String current = Updater.currentVersion();
        Updater.Install install = Updater.install();
        if (!manual) {
            long now = System.currentTimeMillis();
            if (current == null || !PREFS.getBoolean("updateCheck", true)
                    || now - PREFS.getLong("updateLastCheck", 0) < java.util.concurrent.TimeUnit.HOURS.toMillis(20)) return;
            PREFS.putLong("updateLastCheck", now);
        }
        updateBusy = true;
        if (manual) status.setText("Checking for updates…");
        new SwingWorker<Updater.Release, Void>() {
            protected Updater.Release doInBackground() throws Exception {
                return Updater.check(current, install == null ? null : install.kind());
            }
            protected void done() {
                updateBusy = false;
                Updater.Release r;
                try { r = get(); }
                catch (Exception e) {
                    if (manual) {
                        status.setText(" ");
                        JOptionPane.showMessageDialog(GalleryFrame.this, "Could not check for updates: " + reason(e),
                                "Check for Updates", JOptionPane.WARNING_MESSAGE);
                    }
                    return;
                }
                if (manual) status.setText(" ");
                if (r == null) {
                    if (manual) JOptionPane.showMessageDialog(GalleryFrame.this, current == null
                            ? "This copy runs from the build classes, so it has no version to compare."
                            : "Corel Gallery " + current + " is the latest version.", "Check for Updates",
                            JOptionPane.INFORMATION_MESSAGE);
                    return;
                }
                if (!manual && r.version().equals(PREFS.get("updateSkip", ""))) return;
                offerUpdate(r, current, install);
            }
        }.execute();
    }

    /** Shows what is new in {@code r} and installs it, opens its page, skips it or leaves it for later. */
    private void offerUpdate(Updater.Release r, String current, Updater.Install install) {
        boolean inPlace = install != null && r.asset() != null && install.writable();
        JTextArea notes = new JTextArea(r.notes().isBlank() ? "(No release notes.)" : r.notes().strip(), 14, 60);
        notes.setEditable(false);
        notes.setLineWrap(true);
        notes.setWrapStyleWord(true);
        notes.setCaretPosition(0);
        JPanel p = new JPanel(new BorderLayout(0, 8));
        String have = current == null ? "" : " You have " + current + ".";
        String how = inPlace ? "" : "<br>This copy cannot be replaced from here, so the download page will open.";
        p.add(new JLabel("<html><b>Corel Gallery " + r.version() + " is available.</b>" + have + how + "</html>"), BorderLayout.NORTH);
        p.add(new JScrollPane(notes), BorderLayout.CENTER);
        String go = inPlace ? "Install and Restart" : "Open Download Page", skip = "Skip This Version", later = "Later";
        int choice = JOptionPane.showOptionDialog(this, p, "Update Available", JOptionPane.DEFAULT_OPTION,
                JOptionPane.PLAIN_MESSAGE, null, new Object[]{go, skip, later}, go);
        if (choice == 1) { PREFS.put("updateSkip", r.version()); return; }
        if (choice != 0) return;
        if (!inPlace) {
            try { Desktop.getDesktop().browse(r.page()); }
            catch (Exception e) { JOptionPane.showMessageDialog(this, "Open " + r.page() + " to download it."); }
            return;
        }
        installUpdate(r, install);
    }

    /** Downloads the update with a progress bar in the status bar, puts it in place and restarts into it. */
    private void installUpdate(Updater.Release r, Updater.Install install) {
        updateBusy = true;
        TaskBar bar = new TaskBar("Downloading Corel Gallery " + r.version() + "…");
        new SwingWorker<Void, Void>() {
            protected Void doInBackground() throws Exception {
                Path dir = install.target().toAbsolutePath().getParent();
                Path file = Updater.download(r.asset(), dir, (done, total) ->
                        bar.update("Downloading " + r.version() + " (MB)", (int) (done >> 20), (int) (Math.max(total, done) >> 20)));
                Updater.install(install, file);
                return null;
            }
            protected void done() {
                bar.close();
                updateBusy = false;
                try { get(); }
                catch (Exception e) {
                    JOptionPane.showMessageDialog(GalleryFrame.this, "The update could not be installed: " + reason(e)
                            + "\nYou can download it from " + r.page(), "Update", JOptionPane.WARNING_MESSAGE);
                    return;
                }
                status.setText("Restarting into Corel Gallery " + r.version() + "…");
                // quit the way closing the window does; the helper opens the new version once this process is gone
                dispatchEvent(new WindowEvent(GalleryFrame.this, WindowEvent.WINDOW_CLOSING));
            }
        }.execute();
    }

    private void maybePopup(MouseEvent e, JPopupMenu popup) {
        if (!e.isPopupTrigger()) return;
        int i = grid.locationToIndex(e.getPoint());
        if (i < 0 || !grid.getCellBounds(i, i).contains(e.getPoint())) return;
        if (!grid.isSelectedIndex(i)) grid.setSelectedIndex(i);
        grid.requestFocusInWindow();
        popup.show(grid, e.getX(), e.getY());
    }

    private JPopupMenu buildGridMenu() {
        JPopupMenu m = new JPopupMenu();
        int mask = Toolkit.getDefaultToolkit().getMenuShortcutKeyMaskEx();
        JMenuItem copy = new JMenuItem("Copy Image");
        copy.setAccelerator(KeyStroke.getKeyStroke(KeyEvent.VK_C, mask));
        copy.addActionListener(e -> copySelected());
        m.add(copy);
        JMenuItem copyFile = new JMenuItem("Copy as File");
        copyFile.addActionListener(e -> copySelectedFile());
        m.add(copyFile);
        m.addSeparator();
        JMenuItem ql = new JMenuItem("Quick Look");
        ql.addActionListener(e -> { if (grid.getSelectedValue() != null) quickLook.open(); });
        m.add(ql);
        m.addSeparator();
        JMenu exp = new JMenu("Export As");
        java.util.Map<JMenuItem, Exporter.Format> expFormats = new java.util.HashMap<>();
        Exporter.Format prev = null;
        for (Exporter.Format f : Exporter.Format.values()) {
            if (startsGroup(f, prev)) {
                if (prev != null) exp.addSeparator();
                if (f.group() != null) {
                    JMenuItem head = new JMenuItem(f.group());   // section heading, as macOS menus show them
                    head.setEnabled(false);
                    exp.add(head);
                }
            }
            JMenuItem mi = new JMenuItem(f.toString());
            mi.addActionListener(e -> doExport(f));
            exp.add(mi);
            expFormats.put(mi, f);
            prev = f;
        }
        m.add(exp);
        JMenuItem expSel = new JMenuItem("Export…");
        expSel.addActionListener(e -> doExport());
        m.add(expSel);
        m.addPopupMenuListener(new javax.swing.event.PopupMenuListener() {
            public void popupMenuWillBecomeVisible(javax.swing.event.PopupMenuEvent e) {
                ClipartItem it = grid.getSelectedValue();
                boolean vec = it != null && it.isVector();
                expFormats.forEach((mi, f) -> mi.setEnabled(it != null && (vec || !f.vector)));
            }
            public void popupMenuWillBecomeInvisible(javax.swing.event.PopupMenuEvent e) {}
            public void popupMenuCanceled(javax.swing.event.PopupMenuEvent e) {}
        });
        return m;
    }

    /** Puts the selected item on the clipboard as an image (vectors are rendered at the PNG size; bitmaps at native size). */
    private void copySelected() {
        ClipartItem it = grid.getSelectedValue();
        if (it == null) return;
        status.setText("Copying…");
        new SwingWorker<BufferedImage, Void>() {
            protected BufferedImage doInBackground() throws Exception {
                Drawing d = DrawingLoader.load(catalog, it);
                Rectangle2D b = d.bounds();
                int size = d.asVector() != null ? pngSize : (int) Math.max(1, Math.ceil(Math.max(b.getWidth(), b.getHeight())));
                return Exporter.render(d, size);
            }
            protected void done() {
                try {
                    BufferedImage img = get();
                    Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new ImageSelection(img), null);
                    status.setText("Copied " + catalog.displayName(it) + " to the clipboard (" + img.getWidth() + " × " + img.getHeight() + ")");
                } catch (Exception e) {
                    JOptionPane.showMessageDialog(GalleryFrame.this, reason(e), "Copy failed", JOptionPane.ERROR_MESSAGE);
                }
            }
        }.execute();
    }

    /**
     * An image for the clipboard.  On macOS, Java writes its TIFF encoding of an image under every image type it
     * offers, including public.png, so apps that paste the PNG got undecodable data (a blank white box).  There we
     * offer real PNG bytes for public.png ourselves and leave Java's conversion to TIFF only.
     */
    private static final class ImageSelection implements Transferable {
        private static final boolean MAC = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("mac");
        private static final DataFlavor PNG = pngFlavor();

        private static DataFlavor pngFlavor() {
            try {
                DataFlavor f = new DataFlavor("image/png;class=java.io.InputStream");
                if (MAC && SystemFlavorMap.getDefaultFlavorMap() instanceof SystemFlavorMap fm) {
                    fm.setNativesForFlavor(DataFlavor.imageFlavor, new String[]{"TIFF"});
                    fm.setNativesForFlavor(f, new String[]{"PNG"});
                    fm.setFlavorsForNative("PNG", new DataFlavor[]{f});
                }
                return f;
            } catch (ClassNotFoundException e) {
                throw new IllegalStateException(e);
            }
        }

        private final BufferedImage img;
        private byte[] png;

        ImageSelection(BufferedImage img) { this.img = img; }

        public DataFlavor[] getTransferDataFlavors() {
            return MAC ? new DataFlavor[]{PNG, DataFlavor.imageFlavor} : new DataFlavor[]{DataFlavor.imageFlavor};
        }
        public boolean isDataFlavorSupported(DataFlavor f) {
            for (DataFlavor x : getTransferDataFlavors()) if (x.equals(f)) return true;
            return false;
        }
        public Object getTransferData(DataFlavor f) throws UnsupportedFlavorException, IOException {
            if (DataFlavor.imageFlavor.equals(f)) return img;
            if (MAC && PNG.equals(f)) {
                synchronized (this) {
                    if (png == null) {
                        java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
                        javax.imageio.ImageIO.write(img, "png", bo);
                        png = bo.toByteArray();
                    }
                }
                return new java.io.ByteArrayInputStream(png);
            }
            throw new UnsupportedFlavorException(f);
        }
    }

    /** Puts the selected item on the clipboard as a file (SVG for vectors, PNG for bitmaps, the original for GIFs) for pasting into Finder. */
    private void copySelectedFile() {
        TransferHandler th = grid.getTransferHandler();
        if (grid.getSelectedValue() == null) return;
        th.exportToClipboard(grid, Toolkit.getDefaultToolkit().getSystemClipboard(), TransferHandler.COPY);
        status.setText("Copied file to the clipboard");
    }

    private void doExport() { doExport((Exporter.Format) formatBox.getSelectedItem()); }

    /** What went wrong in a background task: the cause's message (SwingWorker.get wraps it). */
    private static String reason(Exception e) {
        Throwable c = e.getCause() != null ? e.getCause() : e;
        return c.getMessage();
    }

    /** True when {@code f} is the first format of its group in the list ({@code prev} = the one before it, or null). */
    private static boolean startsGroup(Exporter.Format f, Exporter.Format prev) {
        return prev == null || !java.util.Objects.equals(f.group(), prev.group());
    }

    private void doExport(Exporter.Format f) {
        ClipartItem it = grid.getSelectedValue();
        if (it == null) return;
        int size = f.defaultSize();
        if (f == Exporter.Format.PNG) {
            JSpinner sp = new JSpinner(new SpinnerNumberModel(pngSize, 16, 16384, 64));
            JPanel p = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 4));
            p.add(new JLabel("Longest side (pixels):"));
            p.add(sp);
            if (JOptionPane.showConfirmDialog(this, p, "PNG size", JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE)
                    != JOptionPane.OK_OPTION) return;
            try { sp.commitEdit(); } catch (java.text.ParseException ignored) {}
            size = pngSize = (Integer) sp.getValue();
        }
        final int exportSize = size;
        JFileChooser fc = new JFileChooser();
        fc.setSelectedFile(new File(catalog.exportName(it) + "." + f.extFor(it)));
        if (fc.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) return;
        Path out = fc.getSelectedFile().toPath();
        new SwingWorker<Void, Void>() {
            protected Void doInBackground() throws Exception { Exporter.exportItem(catalog, it, f, out, exportSize); return null; }
            protected void done() {
                try { get(); status.setText("Saved " + out); }
                catch (Exception e) {
                    JOptionPane.showMessageDialog(GalleryFrame.this, reason(e), "Export failed", JOptionPane.ERROR_MESSAGE);
                }
            }
        }.execute();
    }

    // ------------------------------------------------------------ pieces

    private final class Cell extends JPanel implements ListCellRenderer<ClipartItem> {
        private BufferedImage img;
        private String name;
        private boolean sel;
        Cell() { setOpaque(true); }
        public Component getListCellRendererComponent(JList<? extends ClipartItem> l, ClipartItem v, int i, boolean s, boolean f) {
            name = catalog.displayName(v);
            sel = s;
            img = thumbs.get(v);
            setBackground(s ? l.getSelectionBackground() : Color.WHITE);
            return this;
        }
        @Override protected void paintComponent(Graphics g0) {
            super.paintComponent(g0);
            Graphics2D g = (Graphics2D) g0;
            int w = getWidth();
            int t = thumb;
            double sc = screenScale(g);
            if (sc != screenScale) {      // first paint, or moved to a screen of another density: redraw at its resolution
                screenScale = sc;
                thumbs.setSize(t, sc);
                SwingUtilities.invokeLater(() -> { updateWanted(); grid.repaint(); });
            }
            if (img != null) drawImageCentred(g, img, (w - t) / 2.0, 6, t, sc);
            else { g.setColor(Color.LIGHT_GRAY); g.drawString("…", w / 2 - 4, 6 + t / 2); }
            g.setColor(sel ? Color.WHITE : Color.DARK_GRAY);
            g.setFont(getFont().deriveFont(11f));
            String n = name;
            FontMetrics fm = g.getFontMetrics();
            while (n.length() > 3 && fm.stringWidth(n) > w - 6) n = n.substring(0, n.length() - 2) + "…";
            g.drawString(n, (w - fm.stringWidth(n)) / 2, t + 24);
        }
    }

    /** macOS Quick Look style overlay: space (or double-click) on a selected item shows it large; space/esc closes. */
    private final class QuickLook extends JPanel {
        private Drawing drawing;
        private String message;
        private ClipartItem shown;
        private BufferedImage cached;
        private int cachedW, cachedH;
        private int serial;
        private final Animator animator = new Animator();

        QuickLook() {
            setOpaque(false);
            setFocusable(true);
            addMouseListener(new MouseAdapter() {
                @Override public void mousePressed(MouseEvent e) { close(); }
            });
            bind(KeyEvent.VK_SPACE, "close", this::close);
            bind(KeyEvent.VK_ESCAPE, "close", this::close);
            bind(KeyEvent.VK_ENTER, "close", this::close);
            bind(KeyEvent.VK_LEFT, "prev", () -> move(-1));
            bind(KeyEvent.VK_RIGHT, "next", () -> move(1));
            bind(KeyEvent.VK_UP, "up", () -> move(-columns()));
            bind(KeyEvent.VK_DOWN, "down", () -> move(columns()));
        }

        private void bind(int key, String name, Runnable r) {
            getInputMap(WHEN_IN_FOCUSED_WINDOW).put(KeyStroke.getKeyStroke(key, 0), name);
            getActionMap().put(name, new AbstractAction() {
                public void actionPerformed(ActionEvent e) { r.run(); }
            });
        }

        private int columns() { return Math.max(1, grid.getWidth() / Math.max(1, grid.getFixedCellWidth())); }

        void open() {
            if (grid.getSelectedValue() == null) return;
            setVisible(true);
            requestFocusInWindow();
            load();
        }

        void close() {
            serial++;
            animator.stop();
            setVisible(false);
            drawing = null;
            cached = null;
            grid.requestFocusInWindow();
        }

        private void move(int delta) {
            int n = grid.getModel().getSize();
            if (n == 0) return;
            int i = Math.max(0, Math.min(n - 1, grid.getSelectedIndex() + delta));
            grid.setSelectedIndex(i);
            grid.ensureIndexIsVisible(i);
            load();
        }

        private void load() {
            ClipartItem it = grid.getSelectedValue();
            if (it == null) { close(); return; }
            shown = it;
            animator.stop();
            drawing = null;
            cached = null;
            message = "Loading…";
            int mine = ++serial;
            repaint();
            new SwingWorker<Drawing, Void>() {
                protected Drawing doInBackground() throws Exception { return DrawingLoader.load(catalog, it); }
                protected void done() {
                    if (mine != serial) return;
                    try {
                        drawing = get();
                        message = null;
                        animator.start(drawing, () -> { cached = null; repaint(); });
                    }
                    catch (Exception e) {
                        message = "Cannot display: " + reason(e);
                    }
                    repaint();
                }
            }.execute();
        }

        @Override protected void paintComponent(Graphics g0) {
            Graphics2D g = (Graphics2D) g0.create();
            try {
                g.setColor(new Color(0, 0, 0, 205));
                g.fillRect(0, 0, getWidth(), getHeight());
                g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
                g.setColor(Color.WHITE);
                g.setFont(getFont().deriveFont(Font.BOLD, 15f));
                FontMetrics fm = g.getFontMetrics();
                String title = shown == null ? "" : catalog.displayName(shown);
                g.drawString(title, (getWidth() - fm.stringWidth(title)) / 2, 34);
                g.setFont(getFont().deriveFont(12f));
                g.setColor(new Color(255, 255, 255, 150));
                fm = g.getFontMetrics();
                String hint = "space or esc to close    ← → ↑ ↓ to browse";
                g.drawString(hint, (getWidth() - fm.stringWidth(hint)) / 2, getHeight() - 18);
                if (drawing != null) {
                    int maxW = Math.max(50, getWidth() - 120), maxH = Math.max(50, getHeight() - 120);
                    Rectangle2D b = drawing.bounds();
                    double aspect = Math.max(1e-6, b.getWidth()) / Math.max(1e-6, b.getHeight());
                    int w = (int) Math.min(maxW, maxH * aspect), h = (int) Math.min(maxH, maxW / aspect);
                    w = Math.max(1, w); h = Math.max(1, h);
                    double sc = screenScale(g);
                    int pw = (int) Math.round(w * sc), ph = (int) Math.round(h * sc);   // device pixels
                    if (cached == null || cachedW != pw || cachedH != ph) {
                        cached = renderFit(drawing, pw, ph);
                        cachedW = pw;
                        cachedH = ph;
                    }
                    int x = (getWidth() - w) / 2, y = 52 + (maxH - h) / 2 + 8;
                    g.setColor(new Color(0, 0, 0, 120));
                    g.fillRect(x + 3, y + 5, w, h);
                    drawDeviceImage(g, cached, x, y, sc);
                } else if (message != null) {
                    g.setFont(getFont().deriveFont(14f));
                    g.setColor(Color.WHITE);
                    fm = g.getFontMetrics();
                    g.drawString(message, (getWidth() - fm.stringWidth(message)) / 2, getHeight() / 2);
                }
            } finally { g.dispose(); }
        }
    }

    /** Device pixels per logical pixel for this graphics (2 on Retina screens). */
    private static double screenScale(Graphics2D g) {
        double s = g.getTransform().getScaleX();
        return s > 0 ? s : 1;
    }

    /**
     * Draws a device-resolution image centred in a {@code box}-sized square at (x, y), shrinking it if it is larger,
     * but never stretching it: an image with fewer pixels than the box is shown at its own size.  Placed on whole
     * device pixels, so an image of exactly the right size is copied 1:1.
     */
    private static void drawImageCentred(Graphics2D g, BufferedImage img, double x, double y, int box, double sc) {
        int iw = img.getWidth(), ih = img.getHeight();
        int boxPx = (int) Math.round(box * sc);
        double k = Math.min(1, (double) boxPx / Math.max(iw, ih));          // device pixels per image pixel, <= 1
        double w = iw * k / sc, h = ih * k / sc;                             // logical size shown
        double dx = Math.round((x + (box - w) / 2) * sc) / sc, dy = Math.round((y + (box - h) / 2) * sc) / sc;
        Graphics2D c = (Graphics2D) g.create();
        try {
            if (k < 1) c.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            c.translate(dx, dy);
            c.scale(k / sc, k / sc);
            c.drawImage(img, 0, 0, null);
        } finally { c.dispose(); }
    }

    /** Draws an image made at device resolution into w x h logical pixels at (x, y), 1:1 with the screen's pixels. */
    private static void drawDeviceImage(Graphics2D g, BufferedImage img, int x, int y, double sc) {
        Graphics2D c = (Graphics2D) g.create();
        try {
            c.translate(x, y);
            c.scale(1 / sc, 1 / sc);
            c.drawImage(img, 0, 0, null);
        } finally { c.dispose(); }
    }

    /** Renders onto a white w x h card, scaling the drawing to fill it. */
    private static BufferedImage renderFit(Drawing d, int w, int h) {
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        try {
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, w, h);
            Rectangle2D b = d.bounds();
            double pad = d.asVector() != null ? Math.min(w, h) * 0.03 : 0;
            d.drawCentred(g, w, h, Math.min((w - 2 * pad) / Math.max(b.getWidth(), 1e-9), (h - 2 * pad) / Math.max(b.getHeight(), 1e-9)));
        } finally { g.dispose(); }
        return img;
    }

    /** Plays an animated GIF by stepping its current frame on a Swing timer. */
    private static final class Animator {
        private Timer timer;
        void start(Drawing d, Runnable onFrame) {
            stop();
            if (!(d instanceof AnimatedImage a) || a.frameCount() < 2) return;
            timer = new Timer(a.delayMs(0), null);
            timer.setRepeats(true);
            timer.addActionListener(e -> {
                a.setFrame(a.current() + 1);
                timer.setDelay(a.delayMs(a.current()));
                onFrame.run();
            });
            timer.start();
        }
        void stop() { if (timer != null) { timer.stop(); timer = null; } }
    }

    private static final class PreviewPanel extends JPanel {
        private Drawing drawing;
        private String message;
        private BufferedImage cached;
        private int cachedSize;
        private final Animator animator = new Animator();
        PreviewPanel() { setBackground(Color.WHITE); }
        void set(Drawing d, String msg) {
            drawing = d; message = msg; cached = null; repaint();
            animator.start(d, () -> { cached = null; repaint(); });
        }
        @Override public void removeNotify() { animator.stop(); super.removeNotify(); }
        @Override protected void paintComponent(Graphics g0) {
            super.paintComponent(g0);
            Graphics2D g = (Graphics2D) g0;
            int s = Math.min(getWidth(), getHeight());
            if (drawing != null && s > 8) {
                double sc = screenScale(g);
                int ps = (int) Math.round(s * sc);   // device pixels
                if (cached == null || cachedSize != ps) { cached = ThumbnailCache.render(drawing, ps, sc); cachedSize = ps; }
                drawDeviceImage(g, cached, (getWidth() - s) / 2, (getHeight() - s) / 2, sc);
            } else if (message != null) {
                g.setColor(Color.GRAY);
                g.drawString(message, 12, 24);
            }
        }
    }

    /** Drag a result to Finder/desktop: exports an SVG (vectors) or PNG (bitmaps) to a temp file. */
    private final class DragOut extends TransferHandler {
        @Override public int getSourceActions(JComponent c) { return COPY; }
        @Override protected Transferable createTransferable(JComponent c) {
            ClipartItem it = grid.getSelectedValue();
            if (it == null) return null;
            try {
                Path dir = Files.createTempDirectory("clipart");
                dir.toFile().deleteOnExit();
                // GIFs go as the original, so animations survive
                Exporter.Format f = it.ext().equals("gif") ? Exporter.Format.ORIGINAL : it.isVector() ? Exporter.Format.SVG : Exporter.Format.PNG;
                Path out = dir.resolve(catalog.exportName(it) + "." + f.extFor(it));
                Exporter.exportItem(catalog, it, f, out, f.defaultSize());
                out.toFile().deleteOnExit();
                List<File> files = List.of(out.toFile());
                return new Transferable() {
                    public DataFlavor[] getTransferDataFlavors() { return new DataFlavor[]{DataFlavor.javaFileListFlavor}; }
                    public boolean isDataFlavorSupported(DataFlavor f) { return DataFlavor.javaFileListFlavor.equals(f); }
                    public Object getTransferData(DataFlavor f) throws UnsupportedFlavorException {
                        if (!isDataFlavorSupported(f)) throw new UnsupportedFlavorException(f);
                        return files;
                    }
                };
            } catch (Exception e) {
                return null;
            }
        }
    }
}
