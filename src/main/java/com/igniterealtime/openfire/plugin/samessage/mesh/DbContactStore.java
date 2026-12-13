package com.igniterealtime.openfire.plugin.samessage.mesh;

import com.igniterealtime.openfire.plugin.samessage.LogSafe;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;

/**
 * Keeps known contacts and held messages in two tables of Openfire's own database, which Openfire
 * creates from {@code database/samessage_<type>.sql} when it loads the plugin. No column is called
 * {@code uid} or {@code role}: Oracle reserves the first, and several databases the second.
 */
public class DbContactStore implements ContactStore {

    private static final Logger Log = LoggerFactory.getLogger(DbContactStore.class);

    /** Widest UID, callsign, team or role the columns hold. A longer UID is kept in memory only. */
    static final int MAX_TEXT = 255;

    private static final String LOAD_CONTACTS =
        "SELECT contactUid, callsign, teamName, teamRole, firstSeen, lastSeen FROM ofSAMsgContact";
    private static final String UPDATE_CONTACT =
        "UPDATE ofSAMsgContact SET callsign=?, teamName=?, teamRole=?, lastSeen=? WHERE contactUid=?";
    private static final String INSERT_CONTACT =
        "INSERT INTO ofSAMsgContact (contactUid, callsign, teamName, teamRole, firstSeen, lastSeen) VALUES (?,?,?,?,?,?)";
    private static final String DELETE_CONTACT = "DELETE FROM ofSAMsgContact WHERE contactUid=?";
    private static final String LOAD_HELD =
        "SELECT heldId, contactUid, heldAt, stanza FROM ofSAMsgHeld ORDER BY heldId";
    private static final String INSERT_HELD =
        "INSERT INTO ofSAMsgHeld (heldId, contactUid, heldAt, stanza) VALUES (?,?,?,?)";
    private static final String DELETE_HELD = "DELETE FROM ofSAMsgHeld WHERE heldId=?";

    /** Hands out database connections; Openfire's pool in the plugin, a test database in the tests. */
    public interface Connections {
        Connection get() throws SQLException;
    }

    private final Connections connections;

    public DbContactStore(Connections connections) {
        this.connections = connections;
    }

    @Override
    public List<KnownContact> loadContacts() {
        List<KnownContact> out = new ArrayList<>();
        try (Connection con = connections.get();
             PreparedStatement ps = con.prepareStatement(LOAD_CONTACTS);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                KnownContact c = new KnownContact(rs.getString(1), rs.getString(2), rs.getString(3),
                    rs.getString(4), rs.getLong(5), rs.getLong(6));
                c.storedLastSeen = c.lastSeen();
                out.add(c);
            }
        } catch (SQLException e) {
            Log.error("could not read the known mesh contacts; contact lists start with only the "
                + "operators on the air", e);
        }
        return out;
    }

    @Override
    public void saveContact(KnownContact contact) {
        if (contact.uid.length() > MAX_TEXT) {
            Log.debug("not storing {}: its UID is longer than {} characters", contact, MAX_TEXT);
            return;
        }
        try (Connection con = connections.get()) {
            int updated;
            try (PreparedStatement ps = con.prepareStatement(UPDATE_CONTACT)) {
                setText(ps, 1, contact.callsign());
                setText(ps, 2, contact.team());
                setText(ps, 3, contact.role());
                ps.setLong(4, contact.lastSeen());
                ps.setString(5, contact.uid);
                updated = ps.executeUpdate();
            }
            if (updated == 0) {
                try (PreparedStatement ps = con.prepareStatement(INSERT_CONTACT)) {
                    ps.setString(1, contact.uid);
                    setText(ps, 2, contact.callsign());
                    setText(ps, 3, contact.team());
                    setText(ps, 4, contact.role());
                    ps.setLong(5, contact.firstSeen);
                    ps.setLong(6, contact.lastSeen());
                    ps.executeUpdate();
                }
            }
        } catch (SQLException e) {
            Log.warn("could not store {}; it is kept in memory and will be tried again", contact, e);
            return;
        }
        contact.storedLastSeen = contact.lastSeen();
        contact.dirty = false;
    }

    @Override
    public void deleteContact(String uid) {
        execute(DELETE_CONTACT, uid, "forget the stored mesh contact " + LogSafe.text(uid));
    }

    @Override
    public List<HeldRow> loadHeld() {
        List<HeldRow> out = new ArrayList<>();
        try (Connection con = connections.get();
             PreparedStatement ps = con.prepareStatement(LOAD_HELD);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.add(new HeldRow(rs.getString(1), rs.getString(2), rs.getLong(3), rs.getString(4)));
            }
        } catch (SQLException e) {
            Log.error("could not read the messages held for mesh operators who are off the air", e);
        }
        return out;
    }

    @Override
    public void saveHeld(HeldRow row) {
        if (row.contactUid().length() > MAX_TEXT) return;
        try (Connection con = connections.get();
             PreparedStatement ps = con.prepareStatement(INSERT_HELD)) {
            ps.setString(1, row.id());
            ps.setString(2, row.contactUid());
            ps.setLong(3, row.heldAt());
            ps.setString(4, row.stanzaXml());
            ps.executeUpdate();
        } catch (SQLException e) {
            Log.warn("could not store a message held for {}; it waits in memory, so a restart "
                + "would lose it", LogSafe.text(row.contactUid()), e);
        }
    }

    @Override
    public void deleteHeld(String id) {
        execute(DELETE_HELD, id, "delete a held message that has been dealt with");
    }

    private void execute(String sql, String key, String what) {
        try (Connection con = connections.get();
             PreparedStatement ps = con.prepareStatement(sql)) {
            ps.setString(1, key);
            ps.executeUpdate();
        } catch (SQLException e) {
            Log.warn("could not {}", what, e);
        }
    }

    /** Text cut to the column width, or SQL NULL. */
    private static void setText(PreparedStatement ps, int index, String value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.VARCHAR);
        } else {
            ps.setString(index, value.length() > MAX_TEXT ? value.substring(0, MAX_TEXT) : value);
        }
    }
}
