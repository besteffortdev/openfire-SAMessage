-- SAMessage plugin schema, version 1. Openfire runs this once, when it first loads the plugin.

-- Operators heard on the mesh, kept while they are off the air.
CREATE TABLE ofSAMsgContact (
  contactUid   VARCHAR(255)  NOT NULL,
  callsign     VARCHAR(255),
  teamName     VARCHAR(255),
  teamRole     VARCHAR(255),
  firstSeen    BIGINT  NOT NULL,
  lastSeen     BIGINT  NOT NULL,
  CONSTRAINT ofSAMsgContact_pk PRIMARY KEY (contactUid)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- One-to-one messages waiting for an operator to come back on the air, as XMPP stanzas.
CREATE TABLE ofSAMsgHeld (
  heldId       VARCHAR(255)  NOT NULL,
  contactUid   VARCHAR(255)  NOT NULL,
  heldAt       BIGINT  NOT NULL,
  stanza       TEXT  NOT NULL,
  CONSTRAINT ofSAMsgHeld_pk PRIMARY KEY (heldId)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE INDEX ofSAMsgHeld_contact_idx ON ofSAMsgHeld (contactUid);

INSERT INTO ofVersion (name, version) VALUES ('samessage', 1);
