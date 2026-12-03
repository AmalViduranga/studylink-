package lk.studylink.client.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import java.awt.GraphicsEnvironment;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import javax.swing.JTable;
import javax.swing.SwingUtilities;
import javax.swing.event.TableModelListener;
import lk.studylink.client.notes.ClientTestTlsMaterial;
import lk.studylink.client.rooms.RoomClient;
import lk.studylink.shared.config.StudyLinkConfig;
import lk.studylink.shared.model.FeatureServiceSpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies the StarterFrame Overview tab labels for M1–M5, distinguishing implemented client features
 * from local TLS readiness and remote host listener availability, and ensuring the local TLS
 * readiness check never blocks the Swing EDT.
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class StarterFrameOverviewTest {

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

            String status = StarterFrame.featureStatusText(spec, missingStoreConfig, name -> null);
            assertFalse(status.contains("Planned"), spec.ownerCode() + " must not show Planned: " + status);
            assertTrue(status.startsWith("Implemented"), spec.ownerCode() + " status: " + status);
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
    void starterFrameOverviewTableShowsUpdatedM3AndM4LabelsWithAndWithoutTls() throws Exception {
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
        assertEquals(5, missingStoreRows.size());
        missingStoreRows.forEach((owner, status) ->
                assertFalse(status.contains("Planned"), owner + " must not show Planned: " + status));
        assertTrue(missingStoreRows.get("M3").contains("Shared Files"), missingStoreRows.get("M3"));
        assertTrue(missingStoreRows.get("M4").contains("truststore missing"), missingStoreRows.get("M4"));

        Map<String, String> missingPasswordRows = readFeatureStatusesFromFrame(withTlsConfig, name -> null);
        assertTrue(missingPasswordRows.get("M4").contains("password unset"), missingPasswordRows.get("M4"));

        Map<String, String> invalidStoreRows = readFeatureStatusesFromFrame(
                withTlsConfig,
                name -> "STUDYLINK_TRUSTSTORE_PASSWORD".equals(name) ? "wrong-password" : null
        );
        assertTrue(invalidStoreRows.get("M4").contains("truststore invalid"), invalidStoreRows.get("M4"));

        Map<String, String> withTlsRows = readFeatureStatusesFromFrame(withTlsConfig, host.trustEnv());
        assertTrue(withTlsRows.get("M3").contains("Shared Files"), withTlsRows.get("M3"));
        assertTrue(withTlsRows.get("M4").contains("truststore ready"), withTlsRows.get("M4"));
        assertTrue(withTlsRows.get("M4").contains("verified on send"), withTlsRows.get("M4"));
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
            AtomicReference<String> initialM4Status = new AtomicReference<>();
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
                initialM4Status.set(readFeatureStatusesOnEdt(frame).get("M4"));
            });

            assertTrue(shownBeforeRelease.get(), "StarterFrame should be shown immediately before TLS check finishes");
            assertEquals(StarterFrame.PRIVATE_NOTES_CHECKING_STATUS, initialM4Status.get());
            assertTrue(checkStarted.await(10, TimeUnit.SECONDS), "Background TLS readiness check did not start");

            AtomicBoolean followUpEdtEventRan = new AtomicBoolean(false);
            AtomicReference<String> statusDuringCheck = new AtomicReference<>();
            SwingUtilities.invokeAndWait(() -> {
                followUpEdtEventRan.set(true);
                statusDuringCheck.set(readFeatureStatusesOnEdt(frameRef.get()).get("M4"));
            });
            assertTrue(followUpEdtEventRan.get(), "Follow-up EDT event must run while readiness check is held");
            assertEquals(1, releaseCheck.getCount(), "Readiness check must still be held when follow-up EDT event runs");
            assertEquals(StarterFrame.PRIVATE_NOTES_CHECKING_STATUS, statusDuringCheck.get());
            assertFalse(frameRef.get().privateNotesStatusCheck().isDone());

            releaseCheck.countDown();
            frameRef.get().privateNotesStatusCheck().get(10, TimeUnit.SECONDS);

            assertFalse(ranOnEdt.get(), "Local TLS readiness check must run off the Swing EDT");
            AtomicReference<String> finalM4Status = new AtomicReference<>();
            SwingUtilities.invokeAndWait(() -> finalM4Status.set(readFeatureStatusesOnEdt(frameRef.get()).get("M4")));
            assertTrue(finalM4Status.get().contains("truststore ready"), finalM4Status.get());
            assertTrue(finalM4Status.get().contains("verified on send"), finalM4Status.get());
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

            AtomicReference<String> m4StatusAfterRelease = new AtomicReference<>();
            AtomicBoolean displayableAfterRelease = new AtomicBoolean(true);
            SwingUtilities.invokeAndWait(() -> {
                StarterFrame frame = frameRef.get();
                displayableAfterRelease.set(frame.isDisplayable());
                m4StatusAfterRelease.set(readFeatureStatusesOnEdt(frame).get("M4"));
            });

            assertFalse(ranOnEdt.get(), "Local TLS readiness check must run off the Swing EDT");
            assertFalse(displayableAfterRelease.get(), "Disposed frame must remain non-displayable");
            assertFalse(updatedAfterDispose.get(), "Late TLS readiness result must not mutate a disposed frame");
            assertEquals(StarterFrame.PRIVATE_NOTES_CHECKING_STATUS, m4StatusAfterRelease.get());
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
            SwingUtilities.invokeAndWait(() -> statuses.putAll(readFeatureStatusesOnEdt(frameRef.get())));
            return statuses;
        } finally {
            StarterFrame frame = frameRef.get();
            if (frame != null) {
                SwingUtilities.invokeAndWait(frame::dispose);
            }
        }
    }

    private static Map<String, String> readFeatureStatusesOnEdt(StarterFrame frame) {
        Map<String, String> statuses = new LinkedHashMap<>();
        JTable table = frame.featureTable();
        for (int row = 0; row < table.getRowCount(); row++) {
            String owner = String.valueOf(table.getValueAt(row, 0));
            String status = String.valueOf(table.getValueAt(row, 5));
            statuses.put(owner, status);
        }
        return statuses;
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
