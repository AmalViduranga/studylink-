package lk.studylink.client.ui;

import java.awt.BorderLayout;
import java.awt.CardLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.event.HierarchyEvent;
import java.awt.event.KeyEvent;
import java.io.File;
import java.lang.reflect.InvocationTargetException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import javax.swing.BorderFactory;
import javax.swing.BoxLayout;
import javax.swing.JButton;
import javax.swing.JFileChooser;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JProgressBar;
import javax.swing.JScrollPane;
import javax.swing.JTable;
import javax.swing.ListSelectionModel;
import javax.swing.SwingConstants;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.filechooser.FileNameExtensionFilter;
import javax.swing.table.AbstractTableModel;
import javax.swing.table.DefaultTableCellRenderer;
import lk.studylink.client.files.FileClient;
import lk.studylink.client.files.FileTransferException;
import lk.studylink.client.files.TransferCancellation;
import lk.studylink.client.files.TransferProgressListener;
import lk.studylink.shared.model.FileRecord;
import lk.studylink.shared.model.RoomBinding;
import lk.studylink.shared.protocol.FileProtocol;

/**
 * Swing "Shared files" tab for Member 3 (SRS §5.3, F08–F10, Q02, Q09; plan R31–R34, R37).
 *
 * <p>Shows the committed files of the current room and runs uploads and downloads through
 * {@link FileClient}. The panel never joins rooms or creates connections: the application calls
 * {@link #attachRoom(FileClient, RoomBinding, String)} with a client (normally
 * {@code FileClient.forRoomClient(roomClient, config)}) and the current binding, and
 * {@link #detachRoom()} when the student leaves or disconnects. Stage S13 wires that up.
 *
 * <h2>Threading</h2>
 * <ul>
 *   <li>Listing runs on one background thread; transfers run on a pool of {@value #TRANSFER_THREADS}
 *       threads, so two transfers proceed in parallel and more wait their turn. No network or file I/O
 *       ever runs on the Swing event dispatch thread (EDT).</li>
 *   <li>Every Swing update happens on the EDT. Progress callbacks are coalesced, so each transfer
 *       has at most one pending {@code invokeLater}.</li>
 *   <li>Each attach, detach or dispose starts a new <em>generation</em>. Results of an older
 *       generation never touch the table or status line, and its transfers are cancelled.</li>
 * </ul>
 *
 * <h2>Automatic refresh</h2>
 * While attached to a room and visible (the Shared Files tab is selected), a Swing timer re-lists the
 * room about every {@value #AUTO_REFRESH_INTERVAL_MS} ms through the same {@link FileClient#list}
 * request as the Refresh button, on the same list thread. A poll is skipped while any listing (manual
 * or automatic) is still in flight, so polls never overlap. Polls are quiet: they never show
 * "Loading…", never disable Refresh, leave the table untouched when the list is unchanged, and ignore
 * failures (the next tick retries). They never touch transfers.
 */
public final class SharedFilesPanel extends JPanel {

    static final int TRANSFER_THREADS = 2;

    /** Period of the automatic file-list refresh. */
    static final int AUTO_REFRESH_INTERVAL_MS = 3_000;

    private static final Color SUBTLE_COLOR = UiTheme.TEXT_SECONDARY;
    private static final Color OK_COLOR = UiTheme.SUCCESS_GREEN;
    private static final Color WARN_COLOR = UiTheme.WARNING_AMBER;
    private static final Color ERROR_COLOR = UiTheme.ERROR_RED;

    private static final String CARD_TABLE = "table";
    private static final String CARD_EMPTY = "empty";
    private static final String CARD_DETACHED = "detached";

    private static final DateTimeFormatter UPLOADED_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT).withZone(ZoneId.systemDefault());

    private final ThreadPoolExecutor listExecutor;
    private final ThreadPoolExecutor transferExecutor;
    private final AtomicLong generation = new AtomicLong();
    private final AtomicLong refreshSequence = new AtomicLong();
    private final AtomicBoolean disposed = new AtomicBoolean(false);
    private final AtomicBoolean lastNetworkWorkOffEdt = new AtomicBoolean(true);
    private final AtomicBoolean lastUiUpdateOnEdt = new AtomicBoolean(true);

    private volatile FileClient activeClient;
    private volatile RoomBinding activeBinding;
    /** Listings still in flight; cancelled when superseded or when the room changes, so none can block the list thread. */
    private final java.util.Set<TransferCancellation> pendingLists = java.util.concurrent.ConcurrentHashMap.newKeySet();

    // EDT-confined UI state.
    private final FileTableModel tableModel = new FileTableModel();
    private final JTable table = new JTable(tableModel);
    private final CardLayout listCards = new CardLayout();
    private final JPanel listArea = new JPanel(listCards);
    private final JLabel titleLabel = new JLabel("Shared files");
    private final JLabel statusLabel = new JLabel(" ");
    private final JButton refreshButton = new JButton("Refresh");
    private final JButton uploadButton = new JButton("Upload…");
    private final JButton downloadButton = new JButton("Download…");
    private final JPanel transfersBox = new JPanel();
    private final List<TransferRow> rows = new ArrayList<>();
    private boolean refreshing;
    /** True while the status line shows the outcome of a listing (count or list error), not a transfer note. */
    private boolean statusFromListing;

    // Automatic refresh.
    private final int pollIntervalMs;
    private final BooleanSupplier pollAllowed;
    private final AtomicBoolean pollInFlight = new AtomicBoolean(false);
    private Timer pollTimer; // EDT-confined

    public SharedFilesPanel() {
        this(AUTO_REFRESH_INTERVAL_MS, null);
    }

    /**
     * Test seam.
     *
     * @param pollIntervalMs automatic refresh period
     * @param pollAllowed    EDT check for whether a poll may run now; {@code null} means "the panel is
     *                       showing" ({@link #isShowing()}), i.e. its tab is selected in a visible window
     */
    SharedFilesPanel(int pollIntervalMs, BooleanSupplier pollAllowed) {
        if (pollIntervalMs < 1) {
            throw new IllegalArgumentException("pollIntervalMs must be >= 1");
        }
        this.pollIntervalMs = pollIntervalMs;
        this.pollAllowed = (pollAllowed != null) ? pollAllowed : this::isShowing;
        this.listExecutor = daemonPool(1, "studylink-files-ui-list");
        this.transferExecutor = daemonPool(TRANSFER_THREADS, "studylink-files-ui-transfer");
        runOnEdt(this::initializeLayout);
    }

    private static ThreadPoolExecutor daemonPool(int threads, String name) {
        AtomicInteger counter = new AtomicInteger(1);
        ThreadPoolExecutor pool = new ThreadPoolExecutor(threads, threads, 30L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(), runnable -> {
                    Thread t = new Thread(runnable, name + "-" + counter.getAndIncrement());
                    t.setDaemon(true);
                    return t;
                });
        pool.allowCoreThreadTimeOut(true); // no idle threads while the tab is unused
        return pool;
    }

    // ---------------------------------------------------------------------------------------------
    // Public API
    // ---------------------------------------------------------------------------------------------

    /** Attaches to a room, titled by its ID. */
    public void attachRoom(FileClient fileClient, RoomBinding binding) {
        attachRoom(fileClient, binding, Objects.requireNonNull(binding, "binding must not be null").roomId());
    }

    /**
     * Attaches the panel to {@code binding}'s room and loads its file list. Attaching the same binding
     * again (with the same or a new client) only refreshes and keeps running transfers. A different
     * binding first cancels every transfer of the previous room and discards any result still on its way.
     *
     * @param roomTitle human-readable room name shown in the heading
     */
    public void attachRoom(FileClient fileClient, RoomBinding binding, String roomTitle) {
        Objects.requireNonNull(fileClient, "fileClient must not be null");
        Objects.requireNonNull(binding, "binding must not be null");
        String title = (roomTitle == null || roomTitle.isBlank()) ? binding.roomId() : roomTitle;
        if (disposed.get()) {
            return;
        }
        if (binding.equals(activeBinding)) {
            activeClient = fileClient; // same room and revision: nothing to cancel
            String sameTitle = title;
            runOnEdt(() -> {
                titleLabel.setText("Shared files — " + sameTitle);
                startPollingOnEdt();
            });
            refresh();
            return;
        }
        generation.incrementAndGet();
        cancelPendingLists();
        activeClient = fileClient;
        activeBinding = binding;
        runOnEdt(() -> {
            cancelAllTransfersOnEdt("Cancelled: the room changed");
            tableModel.setFiles(List.of());
            titleLabel.setText("Shared files — " + title);
            listCards.show(listArea, CARD_EMPTY);
            setStatusOnEdt(" ", SUBTLE_COLOR);
            updateControlsOnEdt();
            startPollingOnEdt();
        });
        refresh();
    }

    /** Leaves the room: cancels its transfers, clears the list and disables the actions. */
    public void detachRoom() {
        if (disposed.get()) {
            return;
        }
        generation.incrementAndGet();
        cancelPendingLists();
        activeClient = null;
        activeBinding = null;
        runOnEdt(() -> {
            stopPollingOnEdt();
            cancelAllTransfersOnEdt("Cancelled: you left the room");
            showDetachedOnEdt();
        });
    }

    /**
     * Reloads the file list in the background. It returns a future that completes once the result,
     * or a failure, has been applied on the EDT (or discarded because it became stale).
     */
    public CompletableFuture<Void> refresh() {
        return refresh(null, null);
    }

    /**
     * Refreshes, then shows {@code note} instead of the file count, so an upload result or an
     * uncertain-outcome warning stays visible after the automatic refresh.
     */
    private CompletableFuture<Void> refresh(String note, Color noteColor) {
        CompletableFuture<Void> done = new CompletableFuture<>();
        FileClient client = activeClient;
        RoomBinding binding = activeBinding;
        long gen = generation.get();
        if (disposed.get() || client == null || binding == null) {
            done.complete(null);
            return done;
        }
        long seq = refreshSequence.incrementAndGet();
        cancelPendingLists(); // a newer refresh supersedes any listing still waiting
        TransferCancellation listCancellation = new TransferCancellation();
        pendingLists.add(listCancellation);
        runOnEdt(() -> {
            if (isCurrent(gen)) {
                refreshing = true;
                setStatusOnEdt("Loading the file list…", SUBTLE_COLOR);
                updateControlsOnEdt();
            }
        });
        try {
            listExecutor.execute(() -> {
                lastNetworkWorkOffEdt.set(!SwingUtilities.isEventDispatchThread());
                List<FileRecord> files = null;
                FileTransferException failure = null;
                try {
                    files = client.list(binding, listCancellation);
                } catch (FileTransferException e) {
                    failure = e;
                } catch (RuntimeException e) {
                    failure = unexpected(e);
                } finally {
                    pendingLists.remove(listCancellation);
                }
                List<FileRecord> result = files;
                FileTransferException error = failure;
                SwingUtilities.invokeLater(() -> {
                    try {
                        recordUiThread();
                        if (isCurrent(gen) && seq == refreshSequence.get()) {
                            refreshing = false;
                            if (error == null) {
                                showFilesOnEdt(result);
                                if (note != null) {
                                    setStatusOnEdt(note, noteColor);
                                }
                            } else {
                                setStatusOnEdt(describe(error), colorFor(error));
                                statusFromListing = true;
                            }
                            updateControlsOnEdt();
                        }
                    } finally {
                        done.complete(null);
                    }
                });
            });
        } catch (java.util.concurrent.RejectedExecutionException disposedMeanwhile) {
            pendingLists.remove(listCancellation);
            done.complete(null);
        }
        return done;
    }

    private void cancelPendingLists() {
        for (TransferCancellation pending : pendingLists) {
            pending.cancel();
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Automatic refresh (EDT)
    // ---------------------------------------------------------------------------------------------

    private void startPollingOnEdt() {
        if (pollTimer != null && !disposed.get() && !pollTimer.isRunning()) {
            pollTimer.start();
        }
    }

    private void stopPollingOnEdt() {
        if (pollTimer != null) {
            pollTimer.stop();
        }
    }

    /**
     * One automatic refresh (EDT). Skipped unless attached and visible, and while any listing is still
     * in flight. Reuses {@link FileClient#list} on the list thread; the result is applied only if it is
     * still for the current room ({@code generation}) and no newer listing started ({@code refreshSequence}).
     */
    void pollOnEdt() {
        FileClient client = activeClient;
        RoomBinding binding = activeBinding;
        if (disposed.get() || client == null || binding == null || refreshing || !pollAllowed.getAsBoolean()) {
            return;
        }
        if (!pendingLists.isEmpty() || !pollInFlight.compareAndSet(false, true)) {
            return; // the previous listing has not finished: never overlap
        }
        long gen = generation.get();
        long seq = refreshSequence.incrementAndGet();
        TransferCancellation listCancellation = new TransferCancellation();
        pendingLists.add(listCancellation);
        try {
            listExecutor.execute(() -> {
                lastNetworkWorkOffEdt.set(!SwingUtilities.isEventDispatchThread());
                List<FileRecord> files = null;
                try {
                    files = client.list(binding, listCancellation);
                } catch (FileTransferException | RuntimeException quiet) {
                    // A temporary failure is not shown; the next tick retries. Leaving the room or a
                    // disconnect is handled by the room sync, which detaches the panel.
                } finally {
                    pendingLists.remove(listCancellation);
                }
                List<FileRecord> result = files;
                SwingUtilities.invokeLater(() -> {
                    try {
                        recordUiThread();
                        if (result != null && isCurrent(gen) && seq == refreshSequence.get()) {
                            applyPolledFilesOnEdt(result);
                        }
                    } finally {
                        pollInFlight.set(false);
                    }
                });
            });
        } catch (java.util.concurrent.RejectedExecutionException disposedMeanwhile) {
            pendingLists.remove(listCancellation);
            pollInFlight.set(false);
        }
    }

    /** Applies a polled list without disturbing the user: no change means no table event at all. */
    private void applyPolledFilesOnEdt(List<FileRecord> files) {
        if (files.equals(tableModel.files())) {
            if (statusFromListing && !statusLabel.getText().equals(countText(files))) {
                showFilesOnEdt(files); // e.g. an earlier list error has cleared
            }
            return;
        }
        String selectedId = null;
        int viewRow = table.getSelectedRow();
        if (viewRow >= 0) {
            selectedId = tableModel.recordAt(table.convertRowIndexToModel(viewRow)).fileId();
        }
        if (statusFromListing) {
            showFilesOnEdt(files);
        } else {
            // Keep a transfer note (for example an uncertain-upload warning) visible.
            tableModel.setFiles(files);
            listCards.show(listArea, files.isEmpty() ? CARD_EMPTY : CARD_TABLE);
        }
        if (selectedId != null) {
            for (int i = 0; i < files.size(); i++) {
                if (files.get(i).fileId().equals(selectedId)) {
                    int restored = table.convertRowIndexToView(i);
                    if (restored >= 0) {
                        table.setRowSelectionInterval(restored, restored);
                    }
                    break;
                }
            }
        }
        updateControlsOnEdt();
    }

    /** Cancels every transfer, stops the background threads and ignores all later results. Idempotent. */
    public void dispose() {
        if (!disposed.compareAndSet(false, true)) {
            return;
        }
        generation.incrementAndGet();
        cancelPendingLists();
        activeClient = null;
        activeBinding = null;
        runOnEdt(() -> {
            stopPollingOnEdt();
            cancelAllTransfersOnEdt("Cancelled");
            showDetachedOnEdt();
        });
        listExecutor.shutdownNow();
        transferExecutor.shutdownNow();
    }

    // ---------------------------------------------------------------------------------------------
    // Actions (EDT)
    // ---------------------------------------------------------------------------------------------

    private void chooseAndUpload() {
        if (activeClient == null) {
            return;
        }
        JFileChooser chooser = new JFileChooser();
        chooser.setDialogTitle("Share a file with this room");
        chooser.setFileFilter(new FileNameExtensionFilter("PDF or text files (*.pdf, *.txt)", "pdf", "txt"));
        chooser.setAcceptAllFileFilterUsed(false);
        if (chooser.showOpenDialog(this) == JFileChooser.APPROVE_OPTION && chooser.getSelectedFile() != null) {
            startUpload(chooser.getSelectedFile().toPath());
        }
    }

    private void chooseAndDownload() {
        int viewRow = table.getSelectedRow();
        if (activeClient == null || viewRow < 0) {
            return;
        }
        FileRecord record = tableModel.recordAt(table.convertRowIndexToModel(viewRow));
        JFileChooser chooser = new JFileChooser();
        chooser.setDialogTitle("Save \"" + record.name() + "\" as");
        chooser.setSelectedFile(new File(chooser.getCurrentDirectory(), record.name()));
        while (chooser.showSaveDialog(this) == JFileChooser.APPROVE_OPTION && chooser.getSelectedFile() != null) {
            Path target = chooser.getSelectedFile().toPath();
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                // Never overwrite: ask for another name instead.
                JOptionPane.showMessageDialog(this,
                        "\"" + target.getFileName() + "\" already exists. Choose another name; existing files are never replaced.",
                        "File already exists", JOptionPane.WARNING_MESSAGE);
                continue;
            }
            startDownload(record, target);
            return;
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Transfers (package-private seams: tests call these without dialogs)
    // ---------------------------------------------------------------------------------------------

    /** Starts an upload of {@code file}. The future completes once the outcome is shown on the EDT. */
    CompletableFuture<Void> startUpload(Path file) {
        Objects.requireNonNull(file, "file must not be null");
        return startTransfer("Upload", String.valueOf(file.getFileName()), (client, binding, row) -> {
            FileRecord committed = client.upload(binding, file, row, row.cancellation);
            return "Uploaded \"" + committed.name() + "\"";
        });
    }

    /** Starts a download of {@code record} to {@code target}. The future completes once the outcome is shown on the EDT. */
    CompletableFuture<Void> startDownload(FileRecord record, Path target) {
        Objects.requireNonNull(record, "record must not be null");
        Objects.requireNonNull(target, "target must not be null");
        return startTransfer("Download", record.name(), (client, binding, row) -> {
            client.download(binding, record.fileId(), target, row, row.cancellation);
            return "Saved \"" + record.name() + "\" as \"" + target.getFileName() + "\"";
        });
    }

    @FunctionalInterface
    private interface TransferWork {
        String run(FileClient client, RoomBinding binding, TransferRow row) throws FileTransferException;
    }

    private CompletableFuture<Void> startTransfer(String direction, String name, TransferWork work) {
        CompletableFuture<Void> done = new CompletableFuture<>();
        FileClient client = activeClient;
        RoomBinding binding = activeBinding;
        long gen = generation.get();
        if (disposed.get() || client == null || binding == null) {
            done.complete(null);
            return done;
        }
        TransferRow row = callOnEdt(() -> {
            TransferRow r = new TransferRow(direction, name, gen);
            rows.add(r);
            transfersBox.add(r.panel, 0);
            transfersBox.revalidate();
            transfersBox.repaint();
            return r;
        });
        try {
            transferExecutor.execute(() -> {
                lastNetworkWorkOffEdt.set(!SwingUtilities.isEventDispatchThread());
                String success = null;
                FileTransferException failure = null;
                try {
                    success = work.run(client, binding, row);
                } catch (FileTransferException e) {
                    failure = e;
                } catch (RuntimeException e) {
                    failure = unexpected(e);
                }
                String message = success;
                FileTransferException error = failure;
                SwingUtilities.invokeLater(() -> {
                    try {
                        recordUiThread();
                        onTransferFinished(row, direction, message, error);
                    } finally {
                        done.complete(null);
                    }
                });
            });
        } catch (java.util.concurrent.RejectedExecutionException disposedMeanwhile) {
            runOnEdt(() -> row.finish("Cancelled", SUBTLE_COLOR));
            done.complete(null);
        }
        return done;
    }

    private void onTransferFinished(TransferRow row, String direction, String successMessage, FileTransferException error) {
        boolean current = isCurrent(row.generation);
        if (error == null) {
            row.finish(successMessage, OK_COLOR);
            if (current) {
                setStatusOnEdt(successMessage, OK_COLOR);
                if ("Upload".equals(direction)) {
                    refresh(successMessage, OK_COLOR);
                }
            }
            return;
        }
        String message = describe(error);
        row.finish(message, colorFor(error));
        if (!current) {
            return; // a result for a room the student has left: only its own row reflects it
        }
        if (error.kind() != FileTransferException.Kind.CANCELLED) {
            setStatusOnEdt(message, colorFor(error));
        }
        if (error.isOutcomeUncertain()) {
            refresh(message, WARN_COLOR); // R34: show what the server actually has before the user retries
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Messages
    // ---------------------------------------------------------------------------------------------

    /** User-facing text for a failure; never a stack trace. */
    static String describe(FileTransferException e) {
        if (e.isOutcomeUncertain()) {
            return "The upload may or may not have been saved. The list is being refreshed; check it before"
                    + " uploading again.";
        }
        if (e.isBusy()) {
            return "The file service is busy right now. Please try again in a moment.";
        }
        if (e.kind() == FileTransferException.Kind.CANCELLED) {
            return "Cancelled";
        }
        if (e.kind() == FileTransferException.Kind.BINDING_CHANGED || e.hasErrorCode(FileProtocol.ERR_STALE_BINDING)) {
            return "You are no longer in this room. Rejoin the room and try again.";
        }
        if (e.hasErrorCode(FileProtocol.ERR_ROOM_FILE_LIMIT)) {
            return "This room already holds the maximum number of shared files.";
        }
        if (e.hasErrorCode(FileProtocol.ERR_FILE_NOT_FOUND)) {
            return "That file is no longer available in this room. Refresh the list.";
        }
        if (e.hasErrorCode(FileProtocol.ERR_STORAGE_ERROR)) {
            return "The host could not store or read the file. Try again later.";
        }
        if (e.kind() == FileTransferException.Kind.CONNECTION_FAILED) {
            return "Connection problem: " + e.getMessage();
        }
        return e.getMessage();
    }

    private static Color colorFor(FileTransferException e) {
        if (e.kind() == FileTransferException.Kind.CANCELLED) {
            return SUBTLE_COLOR;
        }
        return (e.isBusy() || e.isOutcomeUncertain()) ? WARN_COLOR : ERROR_COLOR;
    }

    private static FileTransferException unexpected(RuntimeException e) {
        return new FileTransferException(FileTransferException.Kind.CONNECTION_FAILED, null,
                "Unexpected error; please try again", e, false);
    }

    // ---------------------------------------------------------------------------------------------
    // EDT helpers and layout
    // ---------------------------------------------------------------------------------------------

    private boolean isCurrent(long gen) {
        return !disposed.get() && generation.get() == gen;
    }

    private void showFilesOnEdt(List<FileRecord> files) {
        tableModel.setFiles(files);
        listCards.show(listArea, files.isEmpty() ? CARD_EMPTY : CARD_TABLE);
        setStatusOnEdt(countText(files), SUBTLE_COLOR);
        statusFromListing = true;
    }

    private static String countText(List<FileRecord> files) {
        if (files.isEmpty()) {
            return "No files have been shared in this room yet.";
        }
        return files.size() + (files.size() == 1 ? " file" : " files") + " in this room";
    }

    private void showDetachedOnEdt() {
        refreshing = false;
        tableModel.setFiles(List.of());
        titleLabel.setText("Shared files");
        listCards.show(listArea, CARD_DETACHED);
        setStatusOnEdt("Join a room to see and share its files.", SUBTLE_COLOR);
        updateControlsOnEdt();
    }

    private void cancelAllTransfersOnEdt(String reason) {
        for (TransferRow row : rows) {
            if (!row.finished) {
                row.cancellation.cancel();
                row.finish(reason, SUBTLE_COLOR);
            }
        }
    }

    private void setStatusOnEdt(String text, Color color) {
        statusLabel.setText(text);
        statusLabel.setForeground(color);
        statusFromListing = false;
    }

    private void updateControlsOnEdt() {
        boolean attached = activeClient != null && !disposed.get();
        refreshButton.setEnabled(attached && !refreshing);
        uploadButton.setEnabled(attached);
        downloadButton.setEnabled(attached && table.getSelectedRow() >= 0);
    }

    private void recordUiThread() {
        lastUiUpdateOnEdt.set(SwingUtilities.isEventDispatchThread());
    }

    private void initializeLayout() {
        setLayout(new BorderLayout(0, 12));
        setBackground(UiTheme.WORKSPACE_BG);
        setBorder(BorderFactory.createEmptyBorder(12, 8, 12, 8));

        // Header card
        JPanel headerCard = UiTheme.createCardPanel(new BorderLayout(0, 8), 12, 16);
        titleLabel.setFont(titleLabel.getFont().deriveFont(Font.BOLD, 15f));
        titleLabel.setForeground(UiTheme.TEXT_PRIMARY);
        JPanel titleRow = new JPanel(new BorderLayout(0, 2));
        titleRow.setOpaque(false);
        titleRow.add(titleLabel, BorderLayout.NORTH);
        JLabel hint = new JLabel("PDF and text files up to 5 MiB. Downloads are verified (SHA-256) before they are saved.");
        hint.setForeground(SUBTLE_COLOR);
        hint.setFont(hint.getFont().deriveFont(Font.PLAIN, 12f));
        titleRow.add(hint, BorderLayout.SOUTH);
        headerCard.add(titleRow, BorderLayout.NORTH);

        JPanel actions = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        actions.setOpaque(false);
        refreshButton.setMnemonic(KeyEvent.VK_R);
        uploadButton.setMnemonic(KeyEvent.VK_U);
        downloadButton.setMnemonic(KeyEvent.VK_D);
        refreshButton.setToolTipText("Reload the list of files shared in this room");
        uploadButton.setToolTipText("Share a .pdf or .txt file with everyone in this room");
        downloadButton.setToolTipText("Save the selected file; it is checked against its SHA-256 first");
        UiTheme.stylePrimaryButton(uploadButton);
        UiTheme.styleNeutralButton(downloadButton);
        UiTheme.styleNeutralButton(refreshButton);
        refreshButton.addActionListener(e -> refresh());
        uploadButton.addActionListener(e -> chooseAndUpload());
        downloadButton.addActionListener(e -> chooseAndDownload());
        actions.add(uploadButton);
        actions.add(downloadButton);
        actions.add(refreshButton);
        headerCard.add(actions, BorderLayout.SOUTH);
        add(headerCard, BorderLayout.NORTH);

        // Files card
        JPanel filesCard = UiTheme.createCardPanel(new BorderLayout(0, 0), 10, 12);
        table.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        table.setFillsViewportHeight(true);
        table.setAutoCreateRowSorter(true);
        table.setRowHeight(36);
        table.setShowVerticalLines(false);
        table.setShowHorizontalLines(true);
        table.setGridColor(UiTheme.BORDER_LIGHT);
        table.setIntercellSpacing(new Dimension(0, 1));
        table.setSelectionBackground(UiTheme.SELECTED_BLUE);
        table.setSelectionForeground(UiTheme.TEXT_PRIMARY);
        table.getTableHeader().setReorderingAllowed(false);
        table.getTableHeader().setFont(table.getTableHeader().getFont().deriveFont(Font.BOLD, 12f));
        table.getSelectionModel().addListSelectionListener(e -> updateControlsOnEdt());
        table.getColumnModel().getColumn(0).setPreferredWidth(340);
        table.getColumnModel().getColumn(1).setPreferredWidth(95);
        table.getColumnModel().getColumn(1).setMaxWidth(120);
        table.getColumnModel().getColumn(2).setPreferredWidth(145);
        table.getColumnModel().getColumn(2).setMaxWidth(165);
        table.getColumnModel().getColumn(3).setPreferredWidth(145);
        DefaultTableCellRenderer fileRenderer = new DefaultTableCellRenderer() {
            @Override
            public Component getTableCellRendererComponent(
                    JTable tbl, Object value, boolean isSelected, boolean hasFocus, int row, int column
            ) {
                JLabel cell = (JLabel) super.getTableCellRendererComponent(
                        tbl, value, isSelected, hasFocus, row, column);
                String text = value == null ? "" : String.valueOf(value);
                cell.setBorder(BorderFactory.createEmptyBorder(0, 10, 0, 10));
                cell.setIcon(null);
                if (!isSelected) {
                    cell.setBackground(row % 2 == 0 ? UiTheme.SURFACE_WHITE : UiTheme.SURFACE_SUBTLE);
                    cell.setForeground(UiTheme.TEXT_PRIMARY);
                }
                int modelCol = tbl.convertColumnIndexToModel(column);
                int modelRow = tbl.convertRowIndexToModel(row);
                if (modelCol == 0) {
                    cell.setIcon(UiTheme.fileBadgeIcon(text));
                    cell.setIconTextGap(9);
                    cell.setFont(cell.getFont().deriveFont(Font.BOLD, 13f));
                    cell.setHorizontalAlignment(SwingConstants.LEFT);
                    cell.setToolTipText(text);
                } else if (modelCol == 1) {
                    cell.setFont(cell.getFont().deriveFont(Font.PLAIN, 12f));
                    cell.setHorizontalAlignment(SwingConstants.RIGHT);
                    if (!isSelected) {
                        cell.setForeground(UiTheme.TEXT_SECONDARY);
                    }
                    cell.setToolTipText(text);
                } else if (modelCol == 2) {
                    cell.setFont(cell.getFont().deriveFont(Font.PLAIN, 12f));
                    cell.setHorizontalAlignment(SwingConstants.LEFT);
                    if (!isSelected) {
                        cell.setForeground(UiTheme.TEXT_SECONDARY);
                    }
                    cell.setToolTipText(text);
                } else {
                    cell.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
                    cell.setHorizontalAlignment(SwingConstants.LEFT);
                    if (!isSelected) {
                        cell.setForeground(UiTheme.TEXT_MUTED);
                    }
                    if (modelRow >= 0 && modelRow < tableModel.getRowCount()) {
                        cell.setToolTipText("SHA-256: " + tableModel.recordAt(modelRow).sha256());
                    }
                }
                return cell;
            }
        };
        for (int c = 0; c < table.getColumnCount(); c++) {
            table.getColumnModel().getColumn(c).setCellRenderer(fileRenderer);
        }

        JScrollPane tableScroll = new JScrollPane(table);
        UiTheme.styleScrollPane(tableScroll);
        listArea.setOpaque(false);
        listArea.add(tableScroll, CARD_TABLE);
        listArea.add(centeredMessage("No files have been shared in this room yet. Use Upload… to share one."), CARD_EMPTY);
        listArea.add(centeredMessage("Join a room to see and share its files."), CARD_DETACHED);
        filesCard.add(listArea, BorderLayout.CENTER);
        add(filesCard, BorderLayout.CENTER);

        // Transfers card
        JPanel transfersCard = UiTheme.createCardPanel(new BorderLayout(0, 6), 10, 14);
        transfersCard.add(UiTheme.sectionTitle("Transfers"), BorderLayout.NORTH);
        transfersBox.setLayout(new BoxLayout(transfersBox, BoxLayout.Y_AXIS));
        transfersBox.setBackground(UiTheme.SURFACE_WHITE);
        JScrollPane transfersScroll = new JScrollPane(transfersBox);
        UiTheme.styleScrollPane(transfersScroll);
        transfersScroll.setPreferredSize(new Dimension(200, 124));
        transfersCard.add(transfersScroll, BorderLayout.CENTER);
        statusLabel.setForeground(SUBTLE_COLOR);
        statusLabel.setFont(statusLabel.getFont().deriveFont(Font.PLAIN, 12f));
        transfersCard.add(statusLabel, BorderLayout.SOUTH);
        add(transfersCard, BorderLayout.SOUTH);

        pollTimer = new Timer(pollIntervalMs, e -> pollOnEdt());
        pollTimer.setRepeats(true);
        // Selecting the tab again refreshes at once instead of waiting for the next tick.
        addHierarchyListener(e -> {
            if ((e.getChangeFlags() & HierarchyEvent.SHOWING_CHANGED) != 0 && isShowing()) {
                pollOnEdt();
            }
        });

        showDetachedOnEdt();
    }

    private static JPanel centeredMessage(String text) {
        JPanel panel = new JPanel(new BorderLayout());
        panel.setBackground(UiTheme.SURFACE_WHITE);
        JLabel label = new JLabel(text, SwingConstants.CENTER);
        label.setForeground(SUBTLE_COLOR);
        label.setFont(label.getFont().deriveFont(Font.PLAIN, 13f));
        panel.add(label, BorderLayout.CENTER);
        return panel;
    }

    private static void runOnEdt(Runnable action) {
        if (SwingUtilities.isEventDispatchThread()) {
            action.run();
        } else {
            SwingUtilities.invokeLater(action);
        }
    }

    private static <T> T callOnEdt(java.util.concurrent.Callable<T> action) {
        if (SwingUtilities.isEventDispatchThread()) {
            try {
                return action.call();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
        Object[] holder = new Object[1];
        try {
            SwingUtilities.invokeAndWait(() -> {
                try {
                    holder[0] = action.call();
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        } catch (InvocationTargetException e) {
            throw new IllegalStateException(e.getCause());
        }
        @SuppressWarnings("unchecked")
        T result = (T) holder[0];
        return result;
    }

    // ---------------------------------------------------------------------------------------------
    // Transfer row
    // ---------------------------------------------------------------------------------------------

    /** One transfer: its own cancellation, a progress bar, a status line and a Cancel/Clear button. */
    private final class TransferRow implements TransferProgressListener {
        final String direction;
        final String name;
        final long generation;
        final TransferCancellation cancellation = new TransferCancellation();
        final JPanel panel = new JPanel(new BorderLayout(6, 2));
        final JProgressBar bar = new JProgressBar(0, 1000);
        final JLabel status = new JLabel("Waiting…");
        final JButton button = new JButton("Cancel");
        volatile boolean finished;

        private final AtomicLong latestDone = new AtomicLong();
        private final AtomicLong latestTotal = new AtomicLong(1);
        private final AtomicBoolean updateScheduled = new AtomicBoolean(false);

        TransferRow(String direction, String name, long generation) {
            this.direction = direction;
            this.name = name;
            this.generation = generation;
            JLabel title = new JLabel(direction + ": " + name);
            title.setFont(title.getFont().deriveFont(Font.BOLD, 12f));
            title.setForeground(UiTheme.TEXT_PRIMARY);
            title.setIcon(UiTheme.fileBadgeIcon(name));
            title.setIconTextGap(7);
            bar.setStringPainted(true);
            bar.setString("0%");
            bar.setForeground(UiTheme.PRIMARY_BLUE);
            bar.setPreferredSize(new Dimension(180, 20));
            status.setForeground(SUBTLE_COLOR);
            status.setFont(status.getFont().deriveFont(Font.PLAIN, 12f));
            UiTheme.styleSoftDangerButton(button);
            button.addActionListener(e -> {
                if (finished) {
                    rows.remove(this);
                    transfersBox.remove(panel);
                    transfersBox.revalidate();
                    transfersBox.repaint();
                } else {
                    cancellation.cancel();
                    button.setEnabled(false);
                    status.setText("Cancelling…");
                }
            });
            JPanel line = new JPanel(new BorderLayout(8, 0));
            line.setOpaque(false);
            line.add(bar, BorderLayout.CENTER);
            line.add(button, BorderLayout.EAST);
            panel.setBackground(UiTheme.SURFACE_SUBTLE);
            panel.setOpaque(true);
            panel.add(title, BorderLayout.NORTH);
            panel.add(line, BorderLayout.CENTER);
            panel.add(status, BorderLayout.SOUTH);
            panel.setBorder(BorderFactory.createCompoundBorder(
                    BorderFactory.createEmptyBorder(3, 4, 3, 4),
                    BorderFactory.createCompoundBorder(
                            new UiTheme.RoundedLineBorder(UiTheme.BORDER_LIGHT, 8),
                            BorderFactory.createEmptyBorder(6, 10, 6, 10)
                    )
            ));
            panel.setMaximumSize(new Dimension(Integer.MAX_VALUE, panel.getPreferredSize().height + 4));
        }

        /** Worker thread: remember the newest value and schedule at most one EDT update. */
        @Override
        public void onProgress(long transferred, long total) {
            latestDone.set(transferred);
            latestTotal.set(Math.max(1L, total));
            if (updateScheduled.compareAndSet(false, true)) {
                SwingUtilities.invokeLater(() -> {
                    updateScheduled.set(false);
                    recordUiThread();
                    if (!finished) {
                        long done = latestDone.get();
                        long total2 = latestTotal.get();
                        int permille = (int) Math.min(1000L, done * 1000L / total2);
                        bar.setValue(permille);
                        bar.setString(permille / 10 + "%");
                        status.setText(humanSize(done) + " of " + humanSize(total2));
                    }
                });
            }
        }

        /** EDT: the final state of this transfer; later updates are ignored. */
        void finish(String message, Color color) {
            if (finished) {
                return;
            }
            finished = true;
            if (color == OK_COLOR) {
                bar.setValue(1000);
                bar.setString("100%");
                bar.setForeground(OK_COLOR);
            } else if (color == ERROR_COLOR) {
                bar.setForeground(ERROR_COLOR);
            } else if (color == WARN_COLOR) {
                bar.setForeground(WARN_COLOR);
            }
            status.setText(message);
            status.setForeground(color);
            button.setText("Clear");
            UiTheme.styleNeutralButton(button);
            button.setEnabled(true);
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Table model
    // ---------------------------------------------------------------------------------------------

    private static final class FileTableModel extends AbstractTableModel {
        private static final String[] COLUMNS = {"Name", "Size", "Uploaded", "SHA-256"};
        private List<FileRecord> files = List.of();

        void setFiles(List<FileRecord> newFiles) {
            files = List.copyOf(newFiles);
            fireTableDataChanged();
        }

        FileRecord recordAt(int row) {
            return files.get(row);
        }

        List<FileRecord> files() {
            return files;
        }

        @Override
        public int getRowCount() {
            return files.size();
        }

        @Override
        public int getColumnCount() {
            return COLUMNS.length;
        }

        @Override
        public String getColumnName(int column) {
            return COLUMNS[column];
        }

        @Override
        public Object getValueAt(int row, int column) {
            FileRecord r = files.get(row);
            return switch (column) {
                case 0 -> r.name();
                case 1 -> humanSize(r.size());
                case 2 -> UPLOADED_FORMAT.format(Instant.ofEpochMilli(r.uploadedAtEpochMs()));
                default -> r.sha256().substring(0, 12) + "…";
            };
        }

        @Override
        public boolean isCellEditable(int row, int column) {
            return false;
        }
    }

    static String humanSize(long bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        }
        if (bytes < 1024 * 1024) {
            return String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0);
        }
        return String.format(Locale.ROOT, "%.2f MB", bytes / (1024.0 * 1024.0));
    }

    // ---------------------------------------------------------------------------------------------
    // Test support (package-private, read on the EDT)
    // ---------------------------------------------------------------------------------------------

    /** The binding the panel is attached to, or {@code null} when detached. */
    RoomBinding attachedBinding() {
        return activeBinding;
    }

    List<FileRecord> listedFiles() {
        return tableModel.files();
    }

    String statusText() {
        return statusLabel.getText();
    }

    String titleText() {
        return titleLabel.getText();
    }

    boolean emptyStateShown() {
        return tableModel.getRowCount() == 0 && activeClient != null;
    }

    JButton refreshButton() {
        return refreshButton;
    }

    JButton uploadButton() {
        return uploadButton;
    }

    JButton downloadButton() {
        return downloadButton;
    }

    JTable table() {
        return table;
    }

    /** Snapshot of transfer rows (newest first): direction, name, status text, finished. */
    List<String[]> transferSnapshot() {
        List<String[]> snapshot = new ArrayList<>();
        for (int i = rows.size() - 1; i >= 0; i--) {
            TransferRow r = rows.get(i);
            snapshot.add(new String[]{r.direction, r.name, r.status.getText(), Boolean.toString(r.finished),
                    Integer.toString(r.bar.getValue())});
        }
        return snapshot;
    }

    /** Presses the Cancel button of the newest transfer. */
    void cancelNewestTransfer() {
        if (!rows.isEmpty()) {
            rows.get(rows.size() - 1).button.doClick();
        }
    }

    /** Whether the automatic-refresh timer is running (EDT). */
    boolean pollingActive() {
        return pollTimer != null && pollTimer.isRunning();
    }

    boolean lastNetworkWorkRanOffEdt() {
        return lastNetworkWorkOffEdt.get();
    }

    boolean lastUiUpdateRanOnEdt() {
        return lastUiUpdateOnEdt.get();
    }

    boolean awaitExecutorsTerminated(long timeout, TimeUnit unit) throws InterruptedException {
        return listExecutor.awaitTermination(timeout, unit) && transferExecutor.awaitTermination(timeout, unit);
    }
}
