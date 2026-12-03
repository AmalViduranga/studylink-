package lk.studylink.client.ui;

import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.GridLayout;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.swing.BorderFactory;
import javax.swing.BoxLayout;
import javax.swing.JButton;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import javax.swing.SwingUtilities;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import lk.studylink.client.notes.PendingNote;
import lk.studylink.client.notes.PrivateNoteClient;
import lk.studylink.client.notes.PrivateNoteException;
import lk.studylink.shared.model.NoteReceipt;
import lk.studylink.shared.model.RoomBinding;
import lk.studylink.shared.protocol.NoteProtocol;

/**
 * Member 4's editor for one private note to the host (SRS §5.4, F11, F12; protocol.md §3.5).
 *
 * <p>A plain panel (testable without a window), shown inside {@link PrivateNoteDialog}. It holds the
 * draft, a live UTF-8 byte counter, one adaptive Send/Retry button, a hint line about the current room
 * and draft, and a separate result line for the latest submission.
 *
 * <h2>Threads</h2>
 * Submissions run on one background thread ({@link PrivateNoteClient#submit} blocks); results come back
 * with {@link SwingUtilities#invokeLater}. All fields are EDT-confined except {@link #disposed}. One
 * submission runs at a time.
 *
 * <h2>Rooms</h2>
 * {@link #attachRoom} and {@link #detachRoom} start a new <em>generation</em>. A note kept for retry is
 * dropped (its binding is stale) and nothing is ever submitted automatically. A result from an older
 * generation updates only the result line, named with the room it was sent from: never the draft, the
 * header or the hint line. If an earlier attempt's outcome was uncertain, the result line warns that
 * sending from the new room creates a separate note and the host may receive both.
 *
 * <h2>Retry</h2>
 * After a retryable failure the {@link PendingNote} is kept. While the text and room are unchanged the
 * button reads "Retry sending" and resubmits that same instance (same request ID); editing the text or
 * changing rooms makes the next send a new note.
 *
 * <h2>Privacy</h2>
 * The text lives only in the text area and the {@link PendingNote}. Labels show room names, note IDs and
 * byte counts, never the text; this class does not log.
 */
public final class PrivateNotePanel extends JPanel {

    /** Sends one note; normally {@link PrivateNoteClient#submit}. */
    @FunctionalInterface
    interface NoteSubmitter {
        NoteReceipt submit(PendingNote note) throws PrivateNoteException;
    }

    static final String SEND_LABEL = "Send to host";
    static final String RETRY_LABEL = "Retry sending";
    static final String SENDING_LABEL = "Sending…";
    static final String NOT_IN_ROOM_HINT = "Join a room to send a private note to the host.";

    private static final String PRIVACY_TEXT =
            "Only the host can read this note. It is not posted to the room chat or shown to other students.";
    private static final Color ERROR_COLOR = UiTheme.ERROR_RED;
    private static final Color SUBTLE_COLOR = UiTheme.TEXT_SECONDARY;
    private static final Color SUCCESS_COLOR = UiTheme.SUCCESS_GREEN;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm");

    private final int defaultMaxBytes;
    private final Executor executor;
    private final AtomicBoolean disposed = new AtomicBoolean(false);

    private final JLabel headerLabel = new JLabel();
    private final JTextArea textArea = new JTextArea(8, 48);
    private final JLabel counterLabel = new JLabel();
    private final JLabel hintLabel = new JLabel(" ");
    private final JLabel resultLabel = new JLabel(" ");
    private final JButton sendButton = new JButton(SEND_LABEL);
    private final JButton closeButton = new JButton("Close");

    // EDT-confined state.
    private long generation;
    private NoteSubmitter submitter;
    private RoomBinding binding;
    private String roomTitle;
    private int maxBytes;
    private boolean inFlight;
    private PendingNote keptNote;
    private boolean keptOutcomeUncertain;
    private String keptRoomTitle;
    private String resultPlainText = "";
    private Runnable closeAction = () -> { };
    private int submitCount;

    // Written by the submit thread, read by tests.
    private volatile Thread lastSubmitThread;

    /** Creates a detached panel that submits on its own background thread. */
    public PrivateNotePanel(int maxNoteTextBytes) {
        this(maxNoteTextBytes, Executors.newSingleThreadExecutor(runnable -> {
            Thread t = new Thread(runnable, "studylink-notes-ui-submit");
            t.setDaemon(true);
            return t;
        }));
    }

    /** Test constructor with an explicit executor (shut down by {@link #dispose()} if it is an ExecutorService). */
    PrivateNotePanel(int maxNoteTextBytes, Executor executor) {
        super(new BorderLayout(8, 8));
        if (maxNoteTextBytes < 1) {
            throw new IllegalArgumentException("maxNoteTextBytes must be >= 1");
        }
        this.defaultMaxBytes = maxNoteTextBytes;
        this.maxBytes = maxNoteTextBytes;
        this.executor = Objects.requireNonNull(executor, "executor must not be null");
        buildLayout();
        textArea.getDocument().addDocumentListener(new DocumentListener() {
            @Override
            public void insertUpdate(DocumentEvent e) {
                refreshControls();
            }

            @Override
            public void removeUpdate(DocumentEvent e) {
                refreshControls();
            }

            @Override
            public void changedUpdate(DocumentEvent e) {
                refreshControls();
            }
        });
        sendButton.addActionListener(e -> send());
        closeButton.addActionListener(e -> closeAction.run());
        updateHeader();
        refreshControls();
    }

    // ---------------------------------------------------------------------------------------------
    // Room lifecycle (EDT)
    // ---------------------------------------------------------------------------------------------

    /** Attaches the panel to the student's current room; a different binding starts a new generation. */
    public void attachRoom(PrivateNoteClient client, RoomBinding binding, String roomTitle) {
        Objects.requireNonNull(client, "client must not be null");
        attachRoom(client::submit, binding, roomTitle, client.maxNoteTextBytes());
    }

    void attachRoom(NoteSubmitter submitter, RoomBinding binding, String roomTitle, int maxNoteTextBytes) {
        Objects.requireNonNull(submitter, "submitter must not be null");
        Objects.requireNonNull(binding, "binding must not be null");
        Objects.requireNonNull(roomTitle, "roomTitle must not be null");
        if (disposed.get()) {
            return;
        }
        if (binding.equals(this.binding)) {
            this.submitter = submitter; // same room and revision: nothing to invalidate
            this.roomTitle = roomTitle;
            updateHeader();
            return;
        }
        generation++;
        warnAboutKeptNote("Sending from " + roomTitle);
        this.submitter = submitter;
        this.binding = binding;
        this.roomTitle = roomTitle;
        this.maxBytes = maxNoteTextBytes;
        updateHeader();
        refreshControls();
    }

    /** Detaches the panel (left the room or disconnected): Send is disabled, the draft is kept. */
    public void detachRoom() {
        if (disposed.get() || binding == null) {
            return;
        }
        generation++;
        warnAboutKeptNote("Sending again after you join a room");
        this.submitter = null;
        this.binding = null;
        this.roomTitle = null;
        this.maxBytes = defaultMaxBytes;
        updateHeader();
        refreshControls();
    }

    /** Stops the background thread; results that arrive later are ignored. Idempotent. */
    public void dispose() {
        if (!disposed.compareAndSet(false, true)) {
            return;
        }
        generation++;
        keptNote = null;
        if (executor instanceof ExecutorService service) {
            service.shutdownNow();
        }
        sendButton.setEnabled(false);
    }

    /** The action of the Close button (the dialog hides itself). */
    void setCloseAction(Runnable closeAction) {
        this.closeAction = Objects.requireNonNull(closeAction, "closeAction must not be null");
    }

    /** Moves the keyboard focus to the text area. */
    void focusText() {
        textArea.requestFocusInWindow();
    }

    // ---------------------------------------------------------------------------------------------
    // Sending (EDT) and results
    // ---------------------------------------------------------------------------------------------

    private void send() {
        if (disposed.get() || inFlight || binding == null || submitter == null) {
            return;
        }
        String text = textArea.getText();
        PendingNote note;
        boolean retrying = canRetryKeptNote(text);
        if (retrying) {
            note = keptNote; // the same instance, so the same request ID
        } else {
            try {
                note = PendingNote.create(binding, text, maxBytes);
            } catch (PrivateNoteException invalid) {
                hintLabel.setText(invalid.userMessage());
                return;
            }
        }
        boolean earlierAttemptUncertain = retrying && keptOutcomeUncertain;
        long submitGeneration = generation;
        String submitRoomTitle = roomTitle;
        NoteSubmitter target = submitter;
        inFlight = true;
        submitCount++;
        refreshControls();
        try {
            executor.execute(() -> {
                lastSubmitThread = Thread.currentThread();
                NoteReceipt receipt = null;
                PrivateNoteException failure = null;
                try {
                    receipt = target.submit(note);
                } catch (PrivateNoteException e) {
                    failure = e;
                } catch (RuntimeException e) {
                    failure = new PrivateNoteException(PrivateNoteException.Kind.NO_RESPONSE, null,
                            "An unexpected error occurred while sending. The note may or may not have reached "
                                    + "the host; retrying is safe.", e, true);
                }
                NoteReceipt finalReceipt = receipt;
                PrivateNoteException finalFailure = failure;
                SwingUtilities.invokeLater(() -> onResult(submitGeneration, submitRoomTitle, note,
                        earlierAttemptUncertain, finalReceipt, finalFailure));
            });
        } catch (RejectedExecutionException shutDown) {
            inFlight = false;
            refreshControls();
        }
    }

    private void onResult(long submitGeneration, String sentFromRoom, PendingNote note,
                          boolean earlierAttemptUncertain, NoteReceipt receipt, PrivateNoteException failure) {
        if (disposed.get()) {
            return; // the window is closed: late results never touch the UI
        }
        inFlight = false;
        boolean sameRoom = submitGeneration == generation;
        if (receipt != null) {
            String delivered = "Delivered to the host from " + sentFromRoom + " · receipt " + receipt.noteId()
                    + " · " + LocalTime.now().format(TIME);
            if (sameRoom) {
                keptNote = null;
                if (textArea.getText().equals(note.text())) {
                    textArea.setText(""); // sent: clear the draft (unless it was edited meanwhile)
                }
                showResult(delivered, false);
            } else {
                showResult(delivered + ". Your current draft was not changed.", false);
            }
        } else {
            boolean mayHaveArrived = mayHaveReachedHost(failure, earlierAttemptUncertain);
            if (!sameRoom) {
                // The room changed while this note was in flight: report it, keep everything else as it is.
                showResult(describeFailure(sentFromRoom, failure, mayHaveArrived,
                        (binding == null ? "Sending again after you join a room" : "Sending from " + roomTitle)
                                + " creates a separate note; the host may receive both."), true);
            } else if (failure.canRetrySameNote()) {
                keptNote = note;
                keptOutcomeUncertain = mayHaveArrived;
                keptRoomTitle = sentFromRoom;
                showResult(describeFailure(sentFromRoom, failure, mayHaveArrived,
                        "The host will not store it twice if you retry."), true);
            } else {
                keptNote = null;
                showResult(describeFailure(sentFromRoom, failure, mayHaveArrived,
                        "Sending it again creates a separate note; the host may receive both."), true);
            }
        }
        refreshControls();
    }

    /**
     * Whether this note may already be in the host's inbox despite {@code failure}: always for an uncertain
     * outcome, and after an earlier uncertain attempt unless the host gave a definite answer to this identical
     * retry. (The host answers a known request ID with the original receipt and checks for it before the
     * inbox limit, so such an answer means no earlier attempt was stored. {@code STALE_BINDING} is checked
     * before duplicates, and the client's own {@code BINDING_CHANGED} never reaches the host.)
     */
    private static boolean mayHaveReachedHost(PrivateNoteException failure, boolean earlierAttemptUncertain) {
        if (failure.isOutcomeUncertain()) {
            return true;
        }
        if (!earlierAttemptUncertain) {
            return false;
        }
        boolean definiteHostAnswer = failure.kind() == PrivateNoteException.Kind.SERVER_REJECTED
                && !NoteProtocol.ERR_STALE_BINDING.equals(failure.errorCode().orElse(""));
        return !definiteHostAnswer;
    }

    private static String describeFailure(String sentFromRoom, PrivateNoteException failure,
                                          boolean mayHaveArrived, String duplicateAdvice) {
        if (failure.isOutcomeUncertain()) {
            return "Uncertain (from " + sentFromRoom + "): " + failure.userMessage() + " " + duplicateAdvice;
        }
        String message = "Not delivered from " + sentFromRoom + ": " + failure.userMessage();
        if (mayHaveArrived) {
            message += " An earlier attempt may have reached the host. " + duplicateAdvice;
        }
        return message;
    }

    /** On a room change: drop the kept note and, if its outcome was uncertain, warn about duplicates. */
    private void warnAboutKeptNote(String sendingFromNewRoom) {
        if (keptNote == null) {
            return;
        }
        if (keptOutcomeUncertain) {
            showResult("The earlier attempt from " + keptRoomTitle + " may have reached the host. "
                    + sendingFromNewRoom + " creates a separate note; the host may receive both.", true);
        } else {
            showResult("The earlier note from " + keptRoomTitle + " was not delivered. "
                    + sendingFromNewRoom + " sends it as a new note.", false);
        }
        keptNote = null;
    }

    private boolean canRetryKeptNote(String text) {
        return keptNote != null && binding != null
                && keptNote.binding().equals(binding)
                && keptNote.text().equals(text);
    }

    // ---------------------------------------------------------------------------------------------
    // UI state
    // ---------------------------------------------------------------------------------------------

    private void refreshControls() {
        if (disposed.get()) {
            return;
        }
        String text = textArea.getText();
        int bytes = NoteProtocol.utf8ByteLength(text); // real UTF-8 bytes, not Java chars
        counterLabel.setText(bytes + " / " + maxBytes + " UTF-8 bytes");
        counterLabel.setForeground(bytes > maxBytes ? ERROR_COLOR : SUBTLE_COLOR);

        String validationMessage = null;
        if (!text.isEmpty()) {
            try {
                PendingNote.requireValidText(text, maxBytes);
            } catch (PrivateNoteException invalid) {
                validationMessage = invalid.userMessage();
            }
        }
        boolean valid = !text.isBlank() && validationMessage == null;

        if (binding == null) {
            hintLabel.setText(NOT_IN_ROOM_HINT);
            hintLabel.setForeground(SUBTLE_COLOR);
        } else if (validationMessage != null) {
            hintLabel.setText(validationMessage);
            hintLabel.setForeground(ERROR_COLOR);
        } else if (keptNote != null && !canRetryKeptNote(text)) {
            hintLabel.setText("The text was edited, so this will be sent as a new note.");
            hintLabel.setForeground(SUBTLE_COLOR);
        } else {
            hintLabel.setText(" ");
        }

        if (inFlight) {
            sendButton.setText(SENDING_LABEL);
            sendButton.setEnabled(false);
        } else if (canRetryKeptNote(text)) {
            sendButton.setText(RETRY_LABEL);
            sendButton.setEnabled(true);
        } else {
            sendButton.setText(SEND_LABEL);
            sendButton.setEnabled(binding != null && valid);
        }
    }

    private void updateHeader() {
        headerLabel.setText(binding == null
                ? "Private note to the host · not in a room"
                : "Private note to the host · Room: " + roomTitle);
    }

    private void showResult(String message, boolean problem) {
        resultLabel.setText("<html><body style='width:480px'>" + escapeHtml(message) + "</body></html>");
        resultLabel.setForeground(problem ? ERROR_COLOR : SUCCESS_COLOR);
        resultLabel.setOpaque(true);
        resultLabel.setBackground(problem ? UiTheme.ERROR_RED_SOFT : UiTheme.SUCCESS_GREEN_SOFT);
        resultLabel.setBorder(BorderFactory.createCompoundBorder(
                new UiTheme.RoundedLineBorder(problem ? UiTheme.ERROR_RED_BORDER : UiTheme.SUCCESS_GREEN, 8),
                BorderFactory.createEmptyBorder(6, 10, 6, 10)
        ));
        resultPlainText = message;
    }

    private static String escapeHtml(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private void buildLayout() {
        setLayout(new BorderLayout(0, 0));
        setBackground(UiTheme.WORKSPACE_BG);

        // Light-blue header with lock icon
        JPanel headerBanner = new JPanel(new BorderLayout(10, 0));
        headerBanner.setBackground(UiTheme.HEADER_LIGHT_BLUE);
        headerBanner.setOpaque(true);
        headerBanner.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 0, 1, 0, UiTheme.HEADER_BORDER),
                BorderFactory.createEmptyBorder(12, 16, 12, 16)
        ));
        JLabel lockIconLabel = new JLabel(UiTheme.lockIcon(22, UiTheme.PRIMARY_BLUE));
        headerBanner.add(lockIconLabel, BorderLayout.WEST);

        JPanel top = new JPanel(new GridLayout(0, 1, 2, 2));
        top.setOpaque(false);
        headerLabel.setFont(headerLabel.getFont().deriveFont(Font.BOLD, 14f));
        headerLabel.setForeground(UiTheme.TEXT_PRIMARY);
        JLabel privacyLabel = new JLabel(PRIVACY_TEXT);
        privacyLabel.setFont(privacyLabel.getFont().deriveFont(Font.PLAIN, 12f));
        privacyLabel.setForeground(UiTheme.TEXT_SECONDARY);
        top.add(headerLabel);
        top.add(privacyLabel);
        headerBanner.add(top, BorderLayout.CENTER);
        add(headerBanner, BorderLayout.NORTH);

        // Body with larger editor, counter/hint, result banner, and action buttons
        JPanel body = new JPanel(new BorderLayout(0, 10));
        body.setBackground(UiTheme.WORKSPACE_BG);
        body.setBorder(BorderFactory.createEmptyBorder(14, 16, 14, 16));

        textArea.setLineWrap(true);
        textArea.setWrapStyleWord(true);
        textArea.setFont(textArea.getFont().deriveFont(Font.PLAIN, 13f));
        textArea.setForeground(UiTheme.TEXT_PRIMARY);
        textArea.setBackground(UiTheme.SURFACE_WHITE);
        textArea.setBorder(BorderFactory.createEmptyBorder(8, 10, 8, 10));
        textArea.getAccessibleContext().setAccessibleName("Private note text");
        JScrollPane scroll = new JScrollPane(textArea);
        UiTheme.styleScrollPane(scroll);
        scroll.setPreferredSize(new Dimension(540, 180));
        body.add(scroll, BorderLayout.CENTER);

        JPanel bottom = new JPanel(new BorderLayout(0, 8));
        bottom.setOpaque(false);

        JPanel lines = new JPanel();
        lines.setOpaque(false);
        lines.setLayout(new BoxLayout(lines, BoxLayout.Y_AXIS));
        counterLabel.setForeground(SUBTLE_COLOR);
        counterLabel.setFont(counterLabel.getFont().deriveFont(Font.BOLD, 12f));
        counterLabel.setBorder(BorderFactory.createEmptyBorder(0, 0, 0, 6));
        hintLabel.setFont(hintLabel.getFont().deriveFont(Font.PLAIN, 12f));
        resultLabel.setOpaque(false);
        resultLabel.setBorder(BorderFactory.createEmptyBorder(2, 0, 2, 0));
        for (JLabel line : new JLabel[]{counterLabel, hintLabel, resultLabel}) {
            line.setAlignmentX(LEFT_ALIGNMENT);
            lines.add(line);
        }
        bottom.add(lines, BorderLayout.CENTER);

        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        buttons.setOpaque(false);
        sendButton.getAccessibleContext().setAccessibleName("Send private note to the host");
        UiTheme.stylePrimaryButton(sendButton);
        UiTheme.styleNeutralButton(closeButton);
        buttons.add(closeButton);
        buttons.add(sendButton);
        bottom.add(buttons, BorderLayout.SOUTH);
        body.add(bottom, BorderLayout.SOUTH);

        add(body, BorderLayout.CENTER);
    }

    // ---------------------------------------------------------------------------------------------
    // Test support (package-private, read on the EDT)
    // ---------------------------------------------------------------------------------------------

    JTextArea textArea() {
        return textArea;
    }

    JButton sendButton() {
        return sendButton;
    }

    String headerText() {
        return headerLabel.getText();
    }

    String counterText() {
        return counterLabel.getText();
    }

    String hintText() {
        return hintLabel.getText();
    }

    String resultText() {
        return resultPlainText;
    }

    boolean isInFlight() {
        return inFlight;
    }

    boolean isAttached() {
        return binding != null;
    }

    RoomBinding attachedBinding() {
        return binding;
    }

    PendingNote keptNote() {
        return keptNote;
    }

    int submitCount() {
        return submitCount;
    }

    Thread lastSubmitThread() {
        return lastSubmitThread;
    }

    boolean isDisposed() {
        return disposed.get();
    }
}
