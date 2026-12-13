package com.igniterealtime.openfire.plugin.samessage.mesh;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The store against the HSQLDB schema script Openfire would run, in an in-memory database: the
 * script must parse the way Openfire splits it, and every statement must match its columns.
 */
class DbContactStoreTest {

    private String url;
    private DbContactStore store;

    @BeforeEach
    void createSchema() throws Exception {
        url = "jdbc:hsqldb:mem:samessage-" + UUID.randomUUID();
        try (Connection con = DriverManager.getConnection(url, "SA", "");
             Statement st = con.createStatement()) {
            st.execute("CREATE TABLE ofVersion (name VARCHAR(50) NOT NULL, version INTEGER NOT NULL)");
            // As Openfire's SchemaManager does: comment lines skipped, statements end at a ';'.
            StringBuilder statement = new StringBuilder();
            for (String line : Files.readAllLines(Path.of("src/main/database/samessage_hsqldb.sql"))) {
                String t = line.strip();
                if (t.isEmpty() || t.startsWith("--")) continue;
                statement.append(' ').append(t);
                if (t.endsWith(";")) {
                    st.execute(statement.substring(0, statement.length() - 1));
                    statement.setLength(0);
                }
            }
        }
        store = new DbContactStore(() -> DriverManager.getConnection(url, "SA", ""));
    }

    @Test
    void theScriptRecordsItsVersion() throws SQLException {
        try (Connection con = DriverManager.getConnection(url, "SA", "");
             ResultSet rs = con.createStatement().executeQuery("SELECT version FROM ofVersion WHERE name='samessage'")) {
            assertTrue(rs.next());
            assertEquals(1, rs.getInt(1));
        }
    }

    @Test
    void aContactIsInsertedThenUpdated() {
        KnownContact c = new KnownContact("S-1-5-21-500", "BLAZER", "Cyan", "Team Member", 100, 200);
        store.saveContact(c);
        MeshContact renamed = new MeshContact("S-1-5-21-500");
        renamed.callsign = "BLAZER2";
        renamed.lastSeen = 300;
        c.update(renamed);
        store.saveContact(c);

        List<KnownContact> loaded = store.loadContacts();
        assertEquals(1, loaded.size());
        KnownContact back = loaded.get(0);
        assertEquals("BLAZER2", back.callsign());
        assertEquals(null, back.team());
        assertEquals(100, back.firstSeen);
        assertEquals(300, back.lastSeen());
    }

    @Test
    void forgettingDeletesTheRow() {
        store.saveContact(new KnownContact("ANDROID-1", "ONE", null, null, 1, 1));
        store.deleteContact("ANDROID-1");
        assertTrue(store.loadContacts().isEmpty());
    }

    @Test
    void anOverlongCallsignIsCutToTheColumn() {
        store.saveContact(new KnownContact("ANDROID-1", "X".repeat(400), null, null, 1, 1));
        assertEquals(DbContactStore.MAX_TEXT, store.loadContacts().get(0).callsign().length());
    }

    @Test
    void heldMessagesComeBackInTheOrderTheyWereWritten() {
        store.saveHeld(new ContactStore.HeldRow("000000000000002-000000002", "ANDROID-1", 2, "<message>b</message>"));
        store.saveHeld(new ContactStore.HeldRow("000000000000001-000000001", "ANDROID-1", 1, "<message>a</message>"));
        List<ContactStore.HeldRow> rows = store.loadHeld();
        assertEquals(List.of("<message>a</message>", "<message>b</message>"),
            rows.stream().map(ContactStore.HeldRow::stanzaXml).toList());

        store.deleteHeld(rows.get(0).id());
        assertEquals(1, store.loadHeld().size());
    }

    @Test
    void anUnreachableDatabaseIsLoggedNotThrown() {
        DbContactStore broken = new DbContactStore(() -> {
            throw new SQLException("database down");
        });
        assertTrue(broken.loadContacts().isEmpty());
        broken.saveContact(new KnownContact("ANDROID-1", "ONE", null, null, 1, 1));
        broken.saveHeld(new ContactStore.HeldRow("1", "ANDROID-1", 1, "<message/>"));
    }
}
