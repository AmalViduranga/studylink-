package lk.studylink.client.ui;

import java.awt.Dialog;
import java.awt.Window;
import java.util.Objects;
import javax.swing.JDialog;
import javax.swing.WindowConstants;

/**
 * The non-blocking window that hosts the {@link PrivateNotePanel} (Member 4).
 *
 * <p>Created once per {@link StarterFrame}, on the first click of "Private note to host…", and reused.
 * Closing it (window button or the panel's Close button) only hides it: the draft, the note kept for
 * retry and the last result stay in the panel. The panel is disposed with the main window, not here.
 */
final class PrivateNoteDialog extends JDialog {

    PrivateNoteDialog(Window owner, PrivateNotePanel panel) {
        super(owner, "Private note to host", Dialog.ModalityType.MODELESS);
        Objects.requireNonNull(panel, "panel must not be null");
        setDefaultCloseOperation(WindowConstants.HIDE_ON_CLOSE);
        setIconImages(UiTheme.appWindowIcons());
        panel.setCloseAction(() -> setVisible(false));
        setContentPane(panel);
        pack();
        setMinimumSize(getSize());
        setLocationRelativeTo(owner);
    }
}
