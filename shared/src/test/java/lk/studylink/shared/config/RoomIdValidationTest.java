package lk.studylink.shared.config;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import lk.studylink.shared.model.RoomDefinition;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Room IDs become directory names in the host file store (M3), so config validation matches the store's rule. */
@Timeout(value = 10, unit = TimeUnit.SECONDS)
class RoomIdValidationTest {

    private static Properties props(String catalog) {
        Properties p = new Properties();
        p.setProperty("server.id", "test");
        p.setProperty("server.host", "127.0.0.1");
        p.setProperty("network.interface", "loopback");
        p.setProperty("port.discovery", "45400");
        p.setProperty("port.rooms", "45401");
        p.setProperty("port.chat", "45402");
        p.setProperty("port.files", "45403");
        p.setProperty("port.notes", "45404");
        p.setProperty("data.dir", "var/room-files");
        p.setProperty("tls.protocol", "TLSv1.3");
        p.setProperty("tls.serverStore", "local/host.p12");
        p.setProperty("tls.clientTrustStore", "local/host-trust.p12");
        if (catalog != null) {
            p.setProperty("rooms.catalog", catalog);
        }
        return p;
    }

    @Test
    void defaultAndExampleRoomIdsRemainValid() throws Exception {
        for (RoomDefinition room : RoomDefinition.defaultRooms()) {
            assertTrue(RoomDefinition.isSafeId(room.id()), room.id());
        }
        StudyLinkConfig config = ConfigLoader.fromProperties(
                props("netprog:Network Programming,revision:Exam Revision,workshop:Project Workshop"), "example");
        assertEquals(List.of("netprog", "revision", "workshop"), config.rooms().stream().map(RoomDefinition::id).toList());
        assertEquals(RoomDefinition.defaultRooms(), ConfigLoader.fromProperties(props(null), "defaults").rooms());
        assertDoesNotThrow(() -> ConfigLoader.fromProperties(props("Lab_2:Lab 2,a-b:A B,X:Single"), "custom"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"../escape", "a/b", "a\\b", "..", "a.b", "a b", "-lead", "_lead",
            "con", "CON", "Nul", "aux", "prn", "com1", "LPT9", "café", "අ"})
    void unsafeRoomIdsAreRejectedByConfig(String id) {
        assertFalse(RoomDefinition.isSafeId(id));
        ConfigException e = assertThrows(ConfigException.class,
                () -> ConfigLoader.fromProperties(props("netprog:Network Programming," + id + ":Other"), "bad"));
        assertTrue(e.getMessage().contains("Invalid room id"), e.getMessage());
    }

    @Test
    void lengthBoundaryAndNull() {
        assertTrue(RoomDefinition.isSafeId("a".repeat(64)));
        assertFalse(RoomDefinition.isSafeId("a".repeat(65)));
        assertFalse(RoomDefinition.isSafeId(""));
        assertFalse(RoomDefinition.isSafeId(null));
        assertTrue(RoomDefinition.isSafeId("com10"));
        assertTrue(RoomDefinition.isSafeId("console"));
    }

    @Test
    void roomIdsThatDifferOnlyInCaseAreDuplicates() {
        ConfigException e = assertThrows(ConfigException.class,
                () -> ConfigLoader.fromProperties(props("netprog:A,NetProg:B"), "dupes"));
        assertTrue(e.getMessage().contains("Duplicate room id"), e.getMessage());
        assertThrows(ConfigException.class, () -> ConfigLoader.fromProperties(props("netprog:A,netprog:B"), "exact"));
    }

    @Test
    void constructorStaysLenientForClientSideRoomLists() {
        // Clients build RoomDefinitions from server responses; only host configuration is restricted.
        assertEquals("a.b", new RoomDefinition("a.b", "X").id());
    }
}
