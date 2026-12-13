-- SAMessage plugin schema, version 1. Openfire runs this once, when it first loads the plugin.

-- Operators heard on the mesh, kept while they are off the air.
CREATE TABLE ofSAMsgContact (
  contactUid   VARCHAR2(255)  NOT NULL,
  callsign     VARCHAR2(255),
  teamName     VARCHAR2(255),
  teamRole     VARCHAR2(255),
  firstSeen    NUMBER(19)  NOT NULL,
  lastSeen     NUMBER(19)  NOT NULL,
  CONSTRAINT ofSAMsgContact_pk PRIMARY KEY (contactUid)
);

-- One-to-one messages waiting for an operator to come back on the air, as XMPP stanzas.
CREATE TABLE ofSAMsgHeld (
  heldId       VARCHAR2(255)  NOT NULL,
  contactUid   VARCHAR2(255)  NOT NULL,
  heldAt       NUMBER(19)  NOT NULL,
  stanza       CLOB  NOT NULL,
  CONSTRAINT ofSAMsgHeld_pk PRIMARY KEY (heldId)
);
CREATE INDEX ofSAMsgHeld_contact_idx ON ofSAMsgHeld (contactUid);

INSERT INTO ofVersion (name, version) VALUES ('samessage', 1);
