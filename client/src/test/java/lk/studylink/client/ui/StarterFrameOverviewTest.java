package lk.studylink.client.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import java.awt.GraphicsEnvironment;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javax.swing.JTable;
import javax.swing.SwingUtilities;
import lk.studylink.client.notes.ClientTestTlsMaterial;
import lk.studylink.client.rooms.RoomClient;
import lk.studylink.shared.config.StudyLinkConfig;
import lk.studylink.shared.model.FeatureServiceSpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies the StarterFrame Overview tab labels for M1–M5, distinguishing implemented client features
 * from local TLS readiness and remote host listener availability.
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
            String status = StarterFrame.featureStatusText(spec, missingStoreConfig, name -> null);
            assertFalse(status.contains("Planned"), spec.ownerCode() + " must not show Planned: " + status);
            assertTrue(status.startsWith("Implemented"), spec.ownerCode() + " status: " + status);
        }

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

        Map<String, String> withoutTlsRows = readFeatureStatusesFromFrame(withoutTlsConfig, name -> null);
        assertEquals(5, withoutTlsRows.size());
        withoutTlsRows.forEach((owner, status) ->
                assertFalse(status.contains("Planned"), owner + " must not show Planned: " + status));
        assertTrue(withoutTlsRows.get("M3").contains("Shared Files"), withoutTlsRows.get("M3"));
        assertTrue(withoutTlsRows.get("M4").contains("truststore missing"), withoutTlsRows.get("M4"));

        Map<String, String> withTlsRows = readFeatureStatusesFromFrame(withTlsConfig, host.trustEnv());
        assertTrue(withTlsRows.get("M3").contains("Shared Files"), withTlsRows.get("M3"));
        assertTrue(withTlsRows.get("M4").contains("truststore ready"), withTlsRows.get("M4"));
        assertTrue(withTlsRows.get("M4").contains("verified on send"), withTlsRows.get("M4"));
    }

    private static Map<String, String> readFeatureStatusesFromFrame(
            StudyLinkConfig config,
            java.util.function.Function<String, String> env
    ) throws Exception {
        AtomicReference<StarterFrame> frameRef = new AtomicReference<>();
        Map<String, String> statuses = new LinkedHashMap<>();
        SwingUtilities.invokeAndWait(() -> {
            StarterFrame frame = new StarterFrame(
                    config,
                    "overview-test",
                    new RoomClient(config, 2_000, false),
                    new ChatPanel(config),
                    env
            );
            frameRef.set(frame);
            JTable table = frame.featureTable();
            for (int row = 0; row < table.getRowCount(); row++) {
                String owner = String.valueOf(table.getValueAt(row, 0));
                String status = String.valueOf(table.getValueAt(row, 5));
                statuses.put(owner, status);
            }
        });
        try {
            return statuses;
        } finally {
            StarterFrame frame = frameRef.get();
            if (frame != null) {
                SwingUtilities.invokeAndWait(frame::dispose);
            }
        }
    }
}
