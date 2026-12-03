package lk.studylink.client.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import java.awt.Component;
import java.awt.Container;
import java.awt.GraphicsEnvironment;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.regex.Pattern;
import javax.accessibility.AccessibleContext;
import javax.swing.AbstractButton;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JTabbedPane;
import javax.swing.JTable;
import javax.swing.SwingUtilities;
import javax.swing.border.Border;
import javax.swing.border.CompoundBorder;
import javax.swing.border.TitledBorder;
import javax.swing.event.TableModelListener;
import lk.studylink.client.notes.ClientTestTlsMaterial;
import lk.studylink.client.rooms.RoomClient;
import lk.studylink.shared.config.StudyLinkConfig;
import lk.studylink.shared.model.FeatureServiceSpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies the StarterFrame Overview tab and visible desktop UI labels: no M1–M5 member codes or
 * Owner column are shown, implemented client features are distinguished from local TLS readiness
 * and remote host listener availability, and the local TLS readiness check never blocks the Swing
 * EDT.
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class StarterFrameOverviewTest {

    private static final Pattern MEMBER_CODE_PATTERN = Pattern.compile("\\bM[1-5]\\b");
    private static final List<String> EXPECTED_VISIBLE_COLUMNS =
            List.of("Package", "Port", "Transport / API", "Responsibility", "Status");
    private static final List<String> EXPECTED_FEATURES =
            List.of("rooms", "discovery", "files", "notes", "chat");

    @TempDir
    Path tempDir;

    @Test
    void featureStatusLabelsNeverSayPlannedAndDistinguishClientTlsReadinessFromRemoteHost() throws Exception {
        ClientTestTlsMaterial.Identity host =
                ClientTestTlsMaterial.create(tempDir, "host", ClientTestTlsMaterial.SAN_LOOPBACK);

        StudyLinkConfig missingStoreConfig = ClientTestTlsMaterial.config(Map.of(
                "tls.clientTrustStore", tempDir.resolve("missing-trust.p12").toAbsolutePath().toString()
        ));
        StudyLinkConfig validStoreConfig = ClientTestTlsMaterial.config(Map.of(
                "tls.clientTrustStore", host.trustStore().toAbsolutePath().toString()
        ));
        StudyLinkConfig hostKeystoreAsClientConfig = ClientTestTlsMaterial.config(Map.of(
                "tls.clientTrustStore", host.keyStore().toAbsolutePath().toString()
        ));

        for (FeatureServiceSpec spec : FeatureServiceSpec.plannedServices(missingStoreConfig)) {
            String initialStatus = StarterFrame.initialFeatureStatusText(spec);
            assertFalse(initialStatus.contains("Planned"), spec.ownerCode() + " initial must not show Planned: " + initialStatus);
            assertTrue(initialStatus.startsWith("Implemented"), spec.ownerCode() + " initial status: " + initialStatus);
            assertFalse(MEMBER_CODE_PATTERN.matcher(initialStatus).find(), spec.ownerCode() + " initial leaked code: " + initialStatus);

            String status = StarterFrame.featureStatusText(spec, missingStoreConfig, name -> null);
            assertFalse(status.contains("Planned"), spec.ownerCode() + " must not show Planned: " + status);
            assertTrue(status.startsWith("Implemented"), spec.ownerCode() + " status: " + status);
            assertFalse(MEMBER_CODE_PATTERN.matcher(status).find(), spec.ownerCode() + " status leaked code: " + status);
        }

        assertFalse(StarterFrame.PRIVATE_NOTES_CHECKING_STATUS.toLowerCase().contains("listening"));
        assertFalse(StarterFrame.PRIVATE_NOTES_CHECKING_STATUS.toLowerCase().contains("running"));
        assertFalse(StarterFrame.PRIVATE_NOTES_CHECKING_STATUS.toLowerCase().contains("ready"));

        String missingStatus = StarterFrame.describePrivateNotesStatus(missingStoreConfig, host.trustEnv());
        assertTrue(missingStatus.contains("truststore missing"), missingStatus);
        assertFalse(missingStatus.toLowerCase().contains("active"), missingStatus);
        assertFalse(missingStatus.toLowerCase().contains("running"), missingStatus);

        String unsetPasswordStatus = StarterFrame.describePrivateNotesStatus(validStoreConfig, name -> null);
        assertTrue(unsetPasswordStatus.contains("password unset"), unsetPasswordStatus);
        assertFalse(unsetPasswordStatus.toLowerCase().contains("active"), unsetPasswordStatus);

        String wrongPasswordStatus = StarterFrame.describePrivateNotesStatus(
                validStoreConfig,
                name -> "STUDYLINK_TRUSTSTORE_PASSWORD".equals(name) ? "wrong-password" : null
        );
        assertTrue(wrongPasswordStatus.contains("truststore invalid"), wrongPasswordStatus);

        String keystoreRejectedStatus = StarterFrame.describePrivateNotesStatus(
                hostKeystoreAsClientConfig,
                name -> "STUDYLINK_TRUSTSTORE_PASSWORD".equals(name) ? host.keyStorePassword() : null
        );
        assertTrue(keystoreRejectedStatus.contains("truststore invalid"), keystoreRejectedStatus);

        String readyStatus = StarterFrame.describePrivateNotesStatus(validStoreConfig, host.trustEnv());
        assertTrue(readyStatus.contains("truststore ready"), readyStatus);
        assertTrue(readyStatus.contains("verified on send"), readyStatus);
        assertFalse(readyStatus.toLowerCase().contains("listening"), readyStatus);
        assertFalse(readyStatus.toLowerCase().contains("running"), readyStatus);
    }

    @Test
    void starterFrameOverviewTableOmitsOwnerColumnAndMemberCodesWhileShowingUpdatedTlsStatus() throws Exception {
        assumeFalse(GraphicsEnvironment.isHeadless(), "StarterFrame requires a desktop display");
        ClientTestTlsMaterial.Identity host =
                ClientTestTlsMaterial.create(tempDir, "frame-host", ClientTestTlsMaterial.SAN_LOOPBACK);

        StudyLinkConfig withoutTlsConfig = ClientTestTlsMaterial.config(Map.of(
                "tls.clientTrustStore", tempDir.resolve("absent-trust.p12").toAbsolutePath().toString()
        ));
        StudyLinkConfig withTlsConfig = ClientTestTlsMaterial.config(Map.of(
                "tls.clientTrustStore", host.trustStore().toAbsolutePath().toString()
        ));

        Map<String, String> missingStoreRows = readFeatureStatusesFromFrame(withoutTlsConfig, name -> null);
        assertEquals(EXPECTED_FEATURES, List.copyOf(missingStoreRows.keySet()));
        missingStoreRows.forEach((feature, status) ->
                assertFalse(status.contains("Planned"), feature + " must not show Planned: " + status));
        assertTrue(missingStoreRows.get("files").contains("Shared Files"), missingStoreRows.get("files"));
        assertTrue(missingStoreRows.get("notes").contains("truststore missing"), missingStoreRows.get("notes"));

        Map<String, String> missingPasswordRows = readFeatureStatusesFromFrame(withTlsConfig, name -> null);
        assertTrue(missingPasswordRows.get("notes").contains("password unset"), missingPasswordRows.get("notes"));

        Map<String, String> invalidStoreRows = readFeatureStatusesFromFrame(
                withTlsConfig,
                name -> "STUDYLINK_TRUSTSTORE_PASSWORD".equals(name) ? "wrong-password" : null
        );
        assertTrue(invalidStoreRows.get("notes").contains("truststore invalid"), invalidStoreRows.get("notes"));

        Map<String, String> withTlsRows = readFeatureStatusesFromFrame(withTlsConfig, host.trustEnv());
        assertEquals(EXPECTED_FEATURES, List.copyOf(withTlsRows.keySet()));
        assertTrue(withTlsRows.get("files").contains("Shared Files"), withTlsRows.get("files"));
        assertTrue(withTlsRows.get("notes").contains("truststore ready"), withTlsRows.get("notes"));
        assertTrue(withTlsRows.get("notes").contains("verified on send"), withTlsRows.get("notes"));
    }

    @Test
    void privateNotesReadinessCheckRunsOffEdtWithoutBlockingWindowShowAndPublishesWhenOpen() throws Exception {
        assumeFalse(GraphicsEnvironment.isHeadless(), "StarterFrame requires a desktop display");
        ClientTestTlsMaterial.Identity host =
                ClientTestTlsMaterial.create(tempDir, "async-open-host", ClientTestTlsMaterial.SAN_LOOPBACK);
        StudyLinkConfig withTlsConfig = ClientTestTlsMaterial.config(Map.of(
                "tls.clientTrustStore", host.trustStore().toAbsolutePath().toString()
        ));

        CountDownLatch checkStarted = new CountDownLatch(1);
        CountDownLatch releaseCheck = new CountDownLatch(1);
        AtomicBoolean ranOnEdt = new AtomicBoolean(true);
        AtomicReference<StarterFrame> frameRef = new AtomicReference<>();

        try {
            AtomicReference<String> initialNotesStatus = new AtomicReference<>();
            AtomicBoolean shownBeforeRelease = new AtomicBoolean(false);
            SwingUtilities.invokeAndWait(() -> {
                StarterFrame frame = new StarterFrame(
                        withTlsConfig,
                        "async-open-test",
                        new RoomClient(withTlsConfig, 2_000, false),
                        new ChatPanel(withTlsConfig),
                        () -> {
                            ranOnEdt.set(SwingUtilities.isEventDispatchThread());
                            checkStarted.countDown();
                            awaitLatch(releaseCheck, "releaseCheck (open frame)");
                            return StarterFrame.describePrivateNotesStatus(withTlsConfig, host.trustEnv());
                        }
                );
                frameRef.set(frame);
                frame.setVisible(true);
                shownBeforeRelease.set(frame.isVisible() && frame.isDisplayable());
                initialNotesStatus.set(readVisibleFeatureStatusesOnEdt(frame).get("notes"));
            });

            assertTrue(shownBeforeRelease.get(), "StarterFrame should be shown immediately before TLS check finishes");
            assertEquals(StarterFrame.PRIVATE_NOTES_CHECKING_STATUS, initialNotesStatus.get());
            assertTrue(checkStarted.await(10, TimeUnit.SECONDS), "Background TLS readiness check did not start");

            AtomicBoolean followUpEdtEventRan = new AtomicBoolean(false);
            AtomicReference<String> statusDuringCheck = new AtomicReference<>();
            SwingUtilities.invokeAndWait(() -> {
                followUpEdtEventRan.set(true);
                statusDuringCheck.set(readVisibleFeatureStatusesOnEdt(frameRef.get()).get("notes"));
            });
            assertTrue(followUpEdtEventRan.get(), "Follow-up EDT event must run while readiness check is held");
            assertEquals(1, releaseCheck.getCount(), "Readiness check must still be held when follow-up EDT event runs");
            assertEquals(StarterFrame.PRIVATE_NOTES_CHECKING_STATUS, statusDuringCheck.get());
            assertFalse(frameRef.get().privateNotesStatusCheck().isDone());

            releaseCheck.countDown();
            frameRef.get().privateNotesStatusCheck().get(10, TimeUnit.SECONDS);

            assertFalse(ranOnEdt.get(), "Local TLS readiness check must run off the Swing EDT");
            AtomicReference<String> finalNotesStatus = new AtomicReference<>();
            SwingUtilities.invokeAndWait(() -> finalNotesStatus.set(readVisibleFeatureStatusesOnEdt(frameRef.get()).get("notes")));
            assertTrue(finalNotesStatus.get().contains("truststore ready"), finalNotesStatus.get());
            assertTrue(finalNotesStatus.get().contains("verified on send"), finalNotesStatus.get());
        } finally {
            releaseCheck.countDown();
            StarterFrame frame = frameRef.get();
            if (frame != null) {
                SwingUtilities.invokeAndWait(frame::dispose);
            }
        }
    }

    @Test
    void disposingFrameWhileReadinessCheckIsHeldIsSafeAndSkipsLatePublish() throws Exception {
        assumeFalse(GraphicsEnvironment.isHeadless(), "StarterFrame requires a desktop display");
        StudyLinkConfig config = ClientTestTlsMaterial.config(Map.of(
                "tls.clientTrustStore", tempDir.resolve("absent-trust.p12").toAbsolutePath().toString()
        ));

        CountDownLatch checkStarted = new CountDownLatch(1);
        CountDownLatch releaseCheck = new CountDownLatch(1);
        AtomicBoolean ranOnEdt = new AtomicBoolean(true);
        AtomicBoolean updatedAfterDispose = new AtomicBoolean(false);
        AtomicReference<StarterFrame> frameRef = new AtomicReference<>();

        try {
            SwingUtilities.invokeAndWait(() -> {
                StarterFrame frame = new StarterFrame(
                        config,
                        "async-dispose-test",
                        new RoomClient(config, 2_000, false),
                        new ChatPanel(config),
                        () -> {
                            ranOnEdt.set(SwingUtilities.isEventDispatchThread());
                            checkStarted.countDown();
                            awaitLatch(releaseCheck, "releaseCheck (disposed frame)");
                            return "Implemented (late status after dispose)";
                        }
                );
                frameRef.set(frame);
                frame.setVisible(true);
            });

            assertTrue(checkStarted.await(10, TimeUnit.SECONDS), "Background TLS readiness check did not start");

            AtomicBoolean followUpEdtEventRan = new AtomicBoolean(false);
            SwingUtilities.invokeAndWait(() -> {
                followUpEdtEventRan.set(true);
                StarterFrame frame = frameRef.get();
                TableModelListener listener = e -> updatedAfterDispose.set(true);
                frame.featureTable().getModel().addTableModelListener(listener);
                frame.dispose();
            });
            assertTrue(followUpEdtEventRan.get(), "Follow-up EDT event and dispose must run while check is held");
            assertEquals(1, releaseCheck.getCount(), "Readiness check must still be held during dispose");

            releaseCheck.countDown();
            frameRef.get().privateNotesStatusCheck().get(10, TimeUnit.SECONDS);

            AtomicReference<String> notesStatusAfterRelease = new AtomicReference<>();
            AtomicBoolean displayableAfterRelease = new AtomicBoolean(true);
            SwingUtilities.invokeAndWait(() -> {
                StarterFrame frame = frameRef.get();
                displayableAfterRelease.set(frame.isDisplayable());
                notesStatusAfterRelease.set(readVisibleFeatureStatusesOnEdt(frame).get("notes"));
            });

            assertFalse(ranOnEdt.get(), "Local TLS readiness check must run off the Swing EDT");
            assertFalse(displayableAfterRelease.get(), "Disposed frame must remain non-displayable");
            assertFalse(updatedAfterDispose.get(), "Late TLS readiness result must not mutate a disposed frame");
            assertEquals(StarterFrame.PRIVATE_NOTES_CHECKING_STATUS, notesStatusAfterRelease.get());
        } finally {
            releaseCheck.countDown();
            StarterFrame frame = frameRef.get();
            if (frame != null) {
                SwingUtilities.invokeAndWait(frame::dispose);
            }
        }
    }

    private static Map<String, String> readFeatureStatusesFromFrame(
            StudyLinkConfig config,
            Function<String, String> env
    ) throws Exception {
        AtomicReference<StarterFrame> frameRef = new AtomicReference<>();
        try {
            SwingUtilities.invokeAndWait(() -> {
                StarterFrame frame = new StarterFrame(
                        config,
                        "overview-test",
                        new RoomClient(config, 2_000, false),
                        new ChatPanel(config),
                        env
                );
                frameRef.set(frame);
            });
            frameRef.get().privateNotesStatusCheck().get(10, TimeUnit.SECONDS);

            Map<String, String> statuses = new LinkedHashMap<>();
            SwingUtilities.invokeAndWait(() -> {
                StarterFrame frame = frameRef.get();
                assertEquals(List.of("Study Room", "Find Server", "Shared Files", "Overview"), frame.tabTitles());
                assertNoVisibleMemberCodesInComponentTree(frame.getContentPane());
                statuses.putAll(readVisibleFeatureStatusesOnEdt(frame));
            });
            return statuses;
        } finally {
            StarterFrame frame = frameRef.get();
            if (frame != null) {
                SwingUtilities.invokeAndWait(frame::dispose);
            }
        }
    }

    private static Map<String, String> readVisibleFeatureStatusesOnEdt(StarterFrame frame) {
        JTable table = frame.featureTable();
        List<String> visibleColumns = new ArrayList<>();
        for (int col = 0; col < table.getColumnCount(); col++) {
            visibleColumns.add(table.getColumnName(col));
        }
        assertFalse(visibleColumns.contains("Owner"), "Owner column must not be visible: " + visibleColumns);
        assertEquals(EXPECTED_VISIBLE_COLUMNS, visibleColumns);
        assertEquals(5, table.getRowCount());

        int packageColumn = visibleColumns.indexOf("Package");
        int statusColumn = visibleColumns.indexOf("Status");

        Map<String, String> statuses = new LinkedHashMap<>();
        for (int row = 0; row < table.getRowCount(); row++) {
            for (int col = 0; col < table.getColumnCount(); col++) {
                String value = String.valueOf(table.getValueAt(row, col));
                assertFalse(
                        MEMBER_CODE_PATTERN.matcher(value).find(),
                        "Visible table cell (" + row + "," + col + ") must not contain M1–M5: " + value
                );
            }
            String feature = String.valueOf(table.getValueAt(row, packageColumn));
            String status = String.valueOf(table.getValueAt(row, statusColumn));
            statuses.put(feature, status);
        }
        return statuses;
    }

    private static void assertNoVisibleMemberCodesInComponentTree(Component component) {
        if (component instanceof JTabbedPane tabbedPane) {
            for (int i = 0; i < tabbedPane.getTabCount(); i++) {
                assertNoMemberCode("Tab title " + i, tabbedPane.getTitleAt(i));
                assertNoMemberCode("Tab tooltip " + i, tabbedPane.getToolTipTextAt(i));
            }
        }
        if (component instanceof JLabel label) {
            assertNoMemberCode("Label text", label.getText());
        }
        if (component instanceof AbstractButton button) {
            assertNoMemberCode("Button text", button.getText());
        }
        if (component instanceof JComponent jc) {
            assertNoMemberCode("Tooltip", jc.getToolTipText());
            assertNoMemberCodeInBorder(jc.getBorder());
        }
        AccessibleContext accessible = component.getAccessibleContext();
        if (accessible != null) {
            assertNoMemberCode("Accessible name", accessible.getAccessibleName());
            assertNoMemberCode("Accessible description", accessible.getAccessibleDescription());
        }
        if (component instanceof Container container) {
            for (Component child : container.getComponents()) {
                assertNoVisibleMemberCodesInComponentTree(child);
            }
        }
    }

    private static void assertNoMemberCodeInBorder(Border border) {
        if (border instanceof TitledBorder titled) {
            assertNoMemberCode("TitledBorder", titled.getTitle());
            assertNoMemberCodeInBorder(titled.getBorder());
        } else if (border instanceof CompoundBorder compound) {
            assertNoMemberCodeInBorder(compound.getOutsideBorder());
            assertNoMemberCodeInBorder(compound.getInsideBorder());
        }
    }

    private static void assertNoMemberCode(String location, String text) {
        if (text != null) {
            assertFalse(
                    MEMBER_CODE_PATTERN.matcher(text).find(),
                    location + " must not contain a visible M1–M5 code: " + text
            );
        }
    }

    private static void awaitLatch(CountDownLatch latch, String description) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new AssertionError("Timed out waiting for " + description);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted waiting for " + description, e);
        }
    }
}
