package com.igniterealtime.openfire.plugin.samessage.mesh;

import java.util.List;

/**
 * Where known contacts, and the messages waiting for them, survive a restart. Every method reports
 * failure by logging it, never by throwing: the copy in memory stays authoritative either way, and a
 * store that cannot be written costs only what a restart would forget.
 */
public interface ContactStore {

    /** One message held for an operator who is off the air, as its XMPP stanza. */
    record HeldRow(String id, String contactUid, long heldAt, String stanzaXml) {
    }

    /** Every known contact. */
    List<KnownContact> loadContacts();

    /** Writes a contact, inserting it if it is new. */
    void saveContact(KnownContact contact);

    void deleteContact(String uid);

    /** Every held message, oldest first. */
    List<HeldRow> loadHeld();

    void saveHeld(HeldRow row);

    void deleteHeld(String id);

    /** Keeps nothing: for tests, and for a server whose database has no table for this plugin. */
    ContactStore NONE = new ContactStore() {
        @Override
        public List<KnownContact> loadContacts() {
            return List.of();
        }

        @Override
        public void saveContact(KnownContact contact) {
        }

        @Override
        public void deleteContact(String uid) {
        }

        @Override
        public List<HeldRow> loadHeld() {
            return List.of();
        }

        @Override
        public void saveHeld(HeldRow row) {
        }

        @Override
        public void deleteHeld(String id) {
        }
    };
}
