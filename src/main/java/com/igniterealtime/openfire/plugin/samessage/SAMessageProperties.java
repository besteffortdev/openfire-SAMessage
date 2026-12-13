package com.igniterealtime.openfire.plugin.samessage;

import org.jivesoftware.util.SystemProperty;

/**
 * The plugin's settings, registered as Openfire {@link SystemProperty} instances so each appears in
 * the admin console with its default and is removed on unload. The README lists them all.
 */
public final class SAMessageProperties {

    /**
     * Must equal plugin.xml's {@code <name>}: Openfire removes a plugin's properties on unload by
     * that name, and a registration left behind makes the next hot reload fail.
     */
    private static final String PLUGIN = "SAMessage";

    private SAMessageProperties() {
    }

    /** Master switch; off so the plugin is inert on every server without a mesh interface. */
    public static final SystemProperty<Boolean> ENABLED =
        boolProp("plugin.samessage.enabled", false);

    /** Interface to join the groups on: a name ({@code eth1}) or an address on it; empty lets the OS choose. */
    public static final SystemProperty<String> INTERFACE =
        stringProp("plugin.samessage.interface", "");

    /** ATAK's default situational-awareness group, carrying position reports. */
    public static final SystemProperty<String> SA_GROUP =
        stringProp("plugin.samessage.sa.group", "239.2.3.1");

    public static final SystemProperty<Integer> SA_PORT =
        intProp("plugin.samessage.sa.port", 6969, 1, 65535);

    /** ATAK's default GeoChat group — a different group *and* port from SA. */
    public static final SystemProperty<String> CHAT_GROUP =
        stringProp("plugin.samessage.chat.group", "224.10.10.1");

    public static final SystemProperty<Integer> CHAT_PORT =
        intProp("plugin.samessage.chat.port", 17012, 1, 65535);

    /**
     * Senders whose CoT is ignored: IP addresses or subnets ({@code 203.0.113.5, 198.51.100.0/24}), such
     * as a TAK Server relaying its own users onto the mesh. Empty ignores no one.
     */
    public static final SystemProperty<String> IGNORED_SOURCES =
        stringProp("plugin.samessage.ignoredSources", "");

    /**
     * TAK Servers relaying their users onto the mesh: IP addresses or subnets. Nothing they send is
     * bridged; their beacons only name the operators users may send as ({@link #RELAYED_IDENTITIES}).
     */
    public static final SystemProperty<String> TAK_SERVERS =
        stringProp("plugin.samessage.takServers", "");

    /**
     * Whether a user whose nickname (XEP-0172, else vCard) is the callsign of an operator one of the
     * {@link #TAK_SERVERS} relays sends to the mesh as that operator, under their own UID, and is not
     * announced.
     */
    public static final SystemProperty<Boolean> RELAYED_IDENTITIES =
        boolProp("plugin.samessage.relayedIdentities", false);

    /** Router hops a transmitted datagram may cross; 1 confines traffic to the local segment. */
    public static final SystemProperty<Integer> TTL =
        intProp("plugin.samessage.multicast.ttl", 8, 1, 255);

    /** Whether our own transmissions loop back to this host. */
    public static final SystemProperty<Boolean> LOOPBACK =
        boolProp("plugin.samessage.multicast.loopback", false);

    /** Prefix of the synthetic CoT UID minted for each XMPP user; also marks our own echoed traffic. */
    public static final SystemProperty<String> UID_PREFIX =
        stringProp("plugin.samessage.uidPrefix", "OPENFIRE");

    /** Attribute stamped into {@code <_flow-tags_>} on everything sent, a second way to spot our echo. */
    public static final SystemProperty<String> FLOW_TAG =
        stringProp("plugin.samessage.flowTag", "Openfire-SAMessage");

    /** Application prefix written into {@code remarks@source}, as {@code <prefix>.<uid>}. */
    public static final SystemProperty<String> REMARKS_SOURCE_PREFIX =
        stringProp("plugin.samessage.remarksSourcePrefix", "BAO.F.ATAK");

    /** Subdomain of the component that gives mesh operators routable addresses; changing it renames them all. */
    public static final SystemProperty<String> MESH_SUBDOMAIN =
        stringProp("plugin.samessage.meshSubdomain", "mesh");

    /** Whether mesh operators appear in users' contact lists, not just in bridged rooms. */
    public static final SystemProperty<Boolean> ROSTER_SHARING =
        boolProp("plugin.samessage.rosterSharing", false);

    /** The plugin-owned group that holds mesh contacts; emptied when the bridge stops. */
    public static final SystemProperty<String> ROSTER_GROUP =
        stringProp("plugin.samessage.rosterGroup", "ATAK Mesh");

    /** Comma-separated groups whose members see the mesh contacts; empty means everybody. */
    public static final SystemProperty<String> ROSTER_VISIBLE_TO =
        stringProp("plugin.samessage.rosterVisibleTo", "");

    /** Whether one-to-one chat with a mesh contact is carried to and from the radio. */
    public static final SystemProperty<Boolean> DIRECT_MESSAGES =
        boolProp("plugin.samessage.directMessages", false);

    /** Whether XMPP users in a private conversation are announced on the mesh as ATAK contacts. */
    public static final SystemProperty<Boolean> MESH_PRESENCE =
        boolProp("plugin.samessage.meshPresence", false);

    /** Whether this server's users in a bridged room are announced too, for as long as they are in it. */
    public static final SystemProperty<Boolean> MESH_PRESENCE_ROOMS =
        boolProp("plugin.samessage.meshPresenceRooms", false);

    /** Whether GeoChat delivery and read receipts are bridged to and from XMPP receipts and chat markers. */
    public static final SystemProperty<Boolean> RECEIPTS =
        boolProp("plugin.samessage.receipts", true);

    /** Whether one-to-one messages to the mesh are retransmitted until the operator's read receipt arrives. */
    public static final SystemProperty<Boolean> RETRY_UNTIL_READ =
        boolProp("plugin.samessage.retryUntilRead", true);

    /** Whether room messages are retransmitted too, until anyone's read receipt arrives. */
    public static final SystemProperty<Boolean> RETRY_ROOM_MESSAGES =
        boolProp("plugin.samessage.retryRoomMessages", false);

    /** Wait before the first retransmit; it doubles after each one, up to five minutes. */
    public static final SystemProperty<Integer> RETRY_INTERVAL_SECONDS =
        intProp("plugin.samessage.retryIntervalSeconds", 20, 5, 600);

    /** How long a message is retransmitted for before the bridge gives up on its read receipt. */
    public static final SystemProperty<Integer> RETRY_WINDOW_SECONDS =
        intProp("plugin.samessage.retryWindowSeconds", 1800, 60, 86400);

    /** ATAK team the announced users join; must be one of ATAK's fixed palette. */
    public static final SystemProperty<String> MESH_TEAM =
        stringProp("plugin.samessage.meshTeam", "White");

    /** Role shown against announced users; cosmetic, but ATAK expects the attribute. */
    public static final SystemProperty<String> MESH_ROLE =
        stringProp("plugin.samessage.meshRole", "Team Member");

    /** Appended to an operator's callsign wherever Openfire shows their name; display only. */
    public static final SystemProperty<String> MESH_NICKNAME_SUFFIX =
        stringProp("plugin.samessage.meshNicknameSuffix", "-mesh");

    /** How long an announced contact stays valid before ATAK expires it. */
    public static final SystemProperty<Integer> MESH_CONTACT_STALE_SECONDS =
        intProp("plugin.samessage.meshContactStaleSeconds", 180, 30, 3600);

    /**
     * How long a user's first private message waits after the beacon that announces them, so the
     * client has made the contact before the message arrives; WinTAK did not notify otherwise. 0 sends at once.
     */
    public static final SystemProperty<Integer> FIRST_MESSAGE_DELAY_MILLIS =
        intProp("plugin.samessage.firstMessageDelayMillis", 200, 0, 5000);

    /** How long after their last private message a user keeps being announced. */
    public static final SystemProperty<Integer> MESH_ACTIVE_TTL_SECONDS =
        intProp("plugin.samessage.meshActiveTtlSeconds", 900, 60, 86400);

    /** TCP port direct CoT is accepted on, and the port advertised in every announced contact. */
    public static final SystemProperty<Integer> UNICAST_PORT =
        intProp("plugin.samessage.unicastPort", 4242, 1, 65535);

    /** Grace added to a contact's CoT stale time, so one lost beacon does not drop it from rooms. */
    public static final SystemProperty<Integer> CONTACT_STALE_GRACE_SECONDS =
        intProp("plugin.samessage.contactStaleGraceSeconds", 60, 0, 3600);

    /** How often the TAK protocol-version announcement is broadcast; the spec requires at least every 60 s. */
    public static final SystemProperty<Integer> TAK_CONTROL_INTERVAL_SECONDS =
        intProp("plugin.samessage.takControlIntervalSeconds", 60, 10, 600);

    /** Outbound chat messages per minute across the whole bridge; the excess is dropped, not queued. */
    public static final SystemProperty<Integer> EGRESS_MAX_PER_MINUTE =
        intProp("plugin.samessage.egressMaxPerMinute", 60, 1, 6000);

    /** Outbound wire format: {@code auto} negotiates per the TAK spec, {@code 0} or {@code 1} pins one. */
    public static final SystemProperty<String> PROTOCOL_VERSION =
        stringProp("plugin.samessage.protocolVersion", "auto");

    /**
     * Whether operators stay in contact lists, as unavailable, after their beacon goes stale, with
     * messages to them held until they are back. Off, they leave as soon as they go off the air.
     */
    public static final SystemProperty<Boolean> KEEP_OFFLINE_CONTACTS =
        boolProp("plugin.samessage.keepOfflineContacts", true);

    /** Days an operator may stay off the air before they are forgotten; 0 keeps them until an admin forgets them. */
    public static final SystemProperty<Integer> CONTACT_RETENTION_DAYS =
        intProp("plugin.samessage.contactRetentionDays", 0, 0, 3650);

    /** Hours a message waits for an operator to come back before it returns to its sender; 0 waits as long as they are known. */
    public static final SystemProperty<Integer> HOLD_MESSAGES_HOURS =
        intProp("plugin.samessage.holdMessagesHours", 72, 0, 8760);

    /**
     * Whether the mesh component tells XMPP clients which operators it knows and their addresses, and
     * pushes changes to clients that subscribe; TAKconvo uses it to attach XMPP addresses to ATAK contacts.
     */
    public static final SystemProperty<Boolean> CONTACT_FEED =
        boolProp("plugin.samessage.contactFeed", false);

    /** Comma-separated groups whose members may read the contact feed; empty means every local user. */
    public static final SystemProperty<String> CONTACT_FEED_VISIBLE_TO =
        stringProp("plugin.samessage.contactFeedVisibleTo", "");

    /** Whether the mesh component answers user searches (XEP-0055) over every known operator. */
    public static final SystemProperty<Boolean> SEARCH =
        boolProp("plugin.samessage.search", false);

    private static SystemProperty<Boolean> boolProp(String key, boolean defaultValue) {
        return register(key, SystemProperty.Builder.ofType(Boolean.class).setDefaultValue(defaultValue));
    }

    private static SystemProperty<Integer> intProp(String key, int defaultValue, int min, int max) {
        return register(key, SystemProperty.Builder.ofType(Integer.class)
            .setDefaultValue(defaultValue)
            .setMinValue(min)
            .setMaxValue(max));
    }

    private static SystemProperty<String> stringProp(String key, String defaultValue) {
        return register(key, SystemProperty.Builder.ofType(String.class).setDefaultValue(defaultValue));
    }

    /**
     * Registers a dynamic property under this plugin, or adopts the one a previous load left in
     * Openfire's registry, so a reload never fails on a duplicate key.
     */
    @SuppressWarnings("unchecked")
    private static <T> SystemProperty<T> register(String key, SystemProperty.Builder<T> builder) {
        try {
            return builder.setKey(key).setPlugin(PLUGIN).setDynamic(true).build();
        } catch (IllegalArgumentException alreadyRegistered) {
            return (SystemProperty<T>) SystemProperty.getProperty(key).orElseThrow(() -> alreadyRegistered);
        }
    }
}
