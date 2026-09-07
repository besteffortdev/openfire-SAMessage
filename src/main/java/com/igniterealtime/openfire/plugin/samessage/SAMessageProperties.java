package com.igniterealtime.openfire.plugin.samessage;

import org.jivesoftware.util.SystemProperty;

/**
 * Central registry of the plugin's Openfire {@link SystemProperty} definitions.
 *
 * <p>Registering them rather than reading raw {@code JiveGlobals} keys makes every setting show up
 * under <em>Admin Console → Server → System Properties</em>, grouped under this plugin, with its
 * default, a type-appropriate editor and automatic clean-up on unload.</p>
 */
public final class SAMessageProperties {

    /**
     * Plugin attribution for the registry. MUST equal plugin.xml's {@code <name>}: on unload
     * PluginManager calls {@code SystemProperty.removePropertiesForPlugin(metadata.getName())}
     * with that display name, so registering under anything else (the lowercase directory name is
     * the tempting mistake) means unload removes nothing — and the next hot-reload dies in the
     * static initialiser with "A SystemProperty already exists with a key of ...", leaving the
     * plugin down until the container restarts.
     */
    private static final String PLUGIN = "SAMessage";

    private SAMessageProperties() {
    }

    // ── master switch ───────────────────────────────────────────────────────────

    /**
     * Off by default, and deliberately so: the deploy script pushes this plugin to every server in
     * the fleet, but only the one with an interface on the mesh should actually join the multicast
     * groups. An inert plugin everywhere else is the safe outcome.
     */
    public static final SystemProperty<Boolean> ENABLED =
        boolProp("plugin.samessage.enabled", false);

    // ── transport ───────────────────────────────────────────────────────────────

    /**
     * Which interface to join the multicast groups on: a name ({@code eth1}) or an address on it
     * ({@code 10.0.0.4}). Empty means "let the OS choose", which on a multi-homed host is a
     * coin-flip and usually the wrong one — set it explicitly.
     */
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
     * Multicast TTL, i.e. how many router hops a transmitted CoT message may cross. 8 allows for a
     * mesh several radio hops deep that routes multicast between subnets, while still being far
     * short of anything that would leak off the tactical network.
     *
     * <p>Not the same thing as the local segment: a TTL of 1 confines traffic to it, which is what
     * a single bridged L2 mesh needs, but silently drops everything the moment a hop is routed.
     * Lower it to 1 if this bridge and every ATAK client share one broadcast domain.</p>
     */
    public static final SystemProperty<Integer> TTL =
        intProp("plugin.samessage.multicast.ttl", 8, 1, 255);

    /**
     * Whether our own transmissions loop back to this host. Off by default — the bridge is the
     * only TAK participant on the Openfire box, so looping back would only feed it its own
     * traffic. Turn it on if something else on the host needs to see what we send.
     */
    public static final SystemProperty<Boolean> LOOPBACK =
        boolProp("plugin.samessage.multicast.loopback", false);

    // ── identity ────────────────────────────────────────────────────────────────

    /**
     * Prefix of the synthetic CoT UID minted for each XMPP user. Doubles as the loop-detection
     * marker: an inbound event whose sender UID starts with this is our own traffic echoed back.
     */
    public static final SystemProperty<String> UID_PREFIX =
        stringProp("plugin.samessage.uidPrefix", "OPENFIRE");

    /**
     * Attribute name stamped into {@code <_flow-tags_>} on everything the bridge sends — a second,
     * independent way to recognise our own echo, following the convention TAK servers use.
     */
    public static final SystemProperty<String> FLOW_TAG =
        stringProp("plugin.samessage.flowTag", "Openfire-SAMessage");

    /**
     * Application prefix written into {@code remarks@source} ({@code <prefix>.<uid>}). Defaults to
     * the string a real ATAK client emits, on the theory that maximum compatibility beats accurate
     * self-identification — the UID already says unambiguously that the message came from here.
     * Worth revisiting once a packet capture confirms how ATAK parses this field.
     */
    public static final SystemProperty<String> REMARKS_SOURCE_PREFIX =
        stringProp("plugin.samessage.remarksSourcePrefix", "BAO.F.ATAK");

    /**
     * Subdomain the bridge registers as an XMPP component, giving mesh operators a routable address
     * ({@code <callsign>@<subdomain>.<xmpp domain>}) so they can be real MUC occupants rather than
     * a client-side illusion.
     *
     * <p>Changing it changes every mesh contact's JID, so archived messages from before the change
     * attribute to an address that no longer resolves. Change it only if something else already
     * claims the subdomain — the symptom is a registration failure logged at startup and mesh
     * operators missing from every room roster.</p>
     */
    public static final SystemProperty<String> MESH_SUBDOMAIN =
        stringProp("plugin.samessage.meshSubdomain", "mesh");

    // ── roster sharing ──────────────────────────────────────────────────────────

    /**
     * Whether mesh operators appear in ordinary users' contact lists, not just in bridged rooms.
     *
     * <p>Off by default, and for a stronger reason than the other switches: this one writes group
     * membership rows and changes what every user on the server sees in their client. Turning it on
     * is a decision about the whole server, not just about this plugin.</p>
     */
    public static final SystemProperty<Boolean> ROSTER_SHARING =
        boolProp("plugin.samessage.rosterSharing", false);

    /**
     * The Openfire group mesh contacts are placed in. Created on demand, owned entirely by this
     * plugin, and emptied when the bridge stops — so nothing else should be put in it by hand.
     *
     * <p>Nothing is ever written to LDAP or Active Directory. On a server whose groups come from
     * LDAP this group has to live in the local database instead, which needs Openfire's
     * {@code HybridGroupProvider} configured with {@code DefaultGroupProvider} as one of its
     * providers; without that the group provider is read-only and roster sharing reports that it
     * cannot proceed rather than failing silently.</p>
     */
    public static final SystemProperty<String> ROSTER_GROUP =
        stringProp("plugin.samessage.rosterGroup", "ATAK Mesh");

    /**
     * Who sees the mesh contacts: empty for everybody, or a comma-separated list of group names
     * whose members see them. <em>This</em> is where LDAP group names go — the LDAP groups are the
     * audience, which is what Openfire's sharing model is built for, rather than the container.
     */
    public static final SystemProperty<String> ROSTER_VISIBLE_TO =
        stringProp("plugin.samessage.rosterVisibleTo", "");

    /**
     * Whether a one-to-one chat with a mesh contact is carried to and from the radio.
     *
     * <p>Off by default like every other path to the air: a room has a binding an admin chose, but
     * a direct message needs no configuration at all, so switching this on gives every user on the
     * server their own route onto a shared radio segment. The server-wide outbound rate limit still
     * applies.</p>
     */
    public static final SystemProperty<Boolean> DIRECT_MESSAGES =
        boolProp("plugin.samessage.directMessages", false);

    // ── mesh presence for XMPP users ────────────────────────────────────────────

    /**
     * Whether XMPP users in a private conversation are announced on the mesh as ATAK contacts.
     *
     * <p>Off by default. This is the switch that makes one-to-one chat work in both directions —
     * ATAK will not open a private conversation with a UID that never beaconed — but it also puts
     * those users on operators' maps, because on a mesh a contact and a map marker are the same
     * object. Only users actually in a conversation are announced, so the cost to the radio link
     * is proportional to traffic rather than to the size of the server.</p>
     */
    public static final SystemProperty<Boolean> MESH_PRESENCE =
        boolProp("plugin.samessage.meshPresence", false);

    /**
     * ATAK team the announced users join. Its real purpose is map hygiene: an operator can hide a
     * whole team in ATAK's overlay manager and keep the contacts without the icons, which is the
     * only way to separate the two. Give it a team no real operator uses.
     *
     * <p>Must be one of ATAK's fixed palette — White, Yellow, Orange, Magenta, Red, Maroon,
     * Purple, Dark Blue, Blue, Cyan, Teal, Green, Dark Green, Brown — an arbitrary string is
     * ignored by the client.</p>
     */
    public static final SystemProperty<String> MESH_TEAM =
        stringProp("plugin.samessage.meshTeam", "White");

    /** Role shown against announced users; cosmetic, but ATAK expects the attribute. */
    public static final SystemProperty<String> MESH_ROLE =
        stringProp("plugin.samessage.meshRole", "Team Member");

    /**
     * Whether an XMPP user reaches the mesh under their profile name rather than their account
     * name. On means operators see "Simon Gagnon" where they would otherwise see "demo-user".
     *
     * <p>Purely what is <em>displayed</em>: ATAK correlates contacts by UID, and a UID is a hash of
     * the bare JID, so this changes no identity and breaks no conversation in progress. A user with
     * no profile name set falls back to the account name, which is why this can be left on.</p>
     */
    public static final SystemProperty<Boolean> CALLSIGN_FROM_NICKNAME =
        boolProp("plugin.samessage.callsignFromNickname", true);

    /**
     * Appended to every XMPP user's callsign on the mesh — {@code -mesh} turns "Simon Gagnon" into
     * "Simon Gagnon-mesh". Empty by default.
     *
     * <p>The point is telling people apart from radios at a glance. Profile names are not unique
     * and are not chosen with a mesh in mind, so an operator can otherwise be left guessing whether
     * a name in their contact list is a handset in the field or somebody at a desk.</p>
     */
    public static final SystemProperty<String> CALLSIGN_SUFFIX =
        stringProp("plugin.samessage.callsignSuffix", "");

    /**
     * How long an announced contact stays valid before ATAK expires it. Re-announced well inside
     * this window; raising it makes contacts survive more packet loss, lowering it makes them
     * disappear faster once the bridge stops.
     */
    public static final SystemProperty<Integer> MESH_CONTACT_STALE_SECONDS =
        intProp("plugin.samessage.meshContactStaleSeconds", 180, 30, 3600);

    /**
     * How long after their last private message a user keeps being announced. This is what bounds
     * the feature: when it elapses the contact is expired on the spot rather than left to fade,
     * so an operator's contact list tracks who is actually talking to them.
     */
    public static final SystemProperty<Integer> MESH_ACTIVE_TTL_SECONDS =
        intProp("plugin.samessage.meshActiveTtlSeconds", 900, 60, 86400);

    /**
     * TCP port the bridge accepts direct CoT on, and the port advertised in every announced
     * contact's {@code endpoint}.
     *
     * <p>4242 is what ATAK connects to by default. The two uses cannot be separated: an operator's
     * client copies the advertised endpoint verbatim, so changing this changes where replies are
     * expected as well as where they are accepted.</p>
     */
    public static final SystemProperty<Integer> UNICAST_PORT =
        intProp("plugin.samessage.unicastPort", 4242, 1, 65535);

    // ── behaviour ───────────────────────────────────────────────────────────────

    /**
     * Grace period added to a contact's CoT {@code stale} time before the bridge treats it as
     * gone. Absorbs the packet loss that is normal on a radio link, so a contact does not flicker
     * in and out of the room roster on one missed beacon.
     */
    public static final SystemProperty<Integer> CONTACT_STALE_GRACE_SECONDS =
        intProp("plugin.samessage.contactStaleGraceSeconds", 60, 0, 3600);

    /**
     * How often to broadcast our TAK protocol version announcement. The spec's requirement is at
     * least once every 60 seconds; sending faster only wastes the radio link.
     */
    public static final SystemProperty<Integer> TAK_CONTROL_INTERVAL_SECONDS =
        intProp("plugin.samessage.takControlIntervalSeconds", 60, 10, 600);

    /**
     * Outbound chat messages allowed per minute across the whole bridge. A busy MUC room can
     * generate traffic far faster than a radio link can carry it, so the bridge sheds load rather
     * than queueing without bound.
     */
    public static final SystemProperty<Integer> EGRESS_MAX_PER_MINUTE =
        intProp("plugin.samessage.egressMaxPerMinute", 60, 1, 6000);

    /**
     * Wire format for outbound traffic: {@code auto} negotiates per the TAK spec (highest version
     * every known peer supports, falling back to XML), or pin {@code 0} / {@code 1} to override.
     */
    public static final SystemProperty<String> PROTOCOL_VERSION =
        stringProp("plugin.samessage.protocolVersion", "auto");

    // ── builders ────────────────────────────────────────────────────────────────
    //
    // Each one adopts an already-registered instance when a previous (or failed) load left it
    // behind in Openfire's JVM-global registry. A duplicate registration must never be able to
    // prevent the plugin from loading.

    @SuppressWarnings("unchecked")
    private static SystemProperty<Boolean> boolProp(String key, boolean defaultValue) {
        try {
            return SystemProperty.Builder.ofType(Boolean.class)
                .setKey(key)
                .setPlugin(PLUGIN)
                .setDefaultValue(defaultValue)
                .setDynamic(true)
                .build();
        } catch (IllegalArgumentException alreadyRegistered) {
            return (SystemProperty<Boolean>) SystemProperty.getProperty(key)
                .orElseThrow(() -> alreadyRegistered);
        }
    }

    @SuppressWarnings("unchecked")
    private static SystemProperty<Integer> intProp(String key, int defaultValue, int min, int max) {
        try {
            return SystemProperty.Builder.ofType(Integer.class)
                .setKey(key)
                .setPlugin(PLUGIN)
                .setDefaultValue(defaultValue)
                .setMinValue(min)
                .setMaxValue(max)
                .setDynamic(true)
                .build();
        } catch (IllegalArgumentException alreadyRegistered) {
            return (SystemProperty<Integer>) SystemProperty.getProperty(key)
                .orElseThrow(() -> alreadyRegistered);
        }
    }

    @SuppressWarnings("unchecked")
    private static SystemProperty<String> stringProp(String key, String defaultValue) {
        try {
            return SystemProperty.Builder.ofType(String.class)
                .setKey(key)
                .setPlugin(PLUGIN)
                .setDefaultValue(defaultValue)
                .setDynamic(true)
                .build();
        } catch (IllegalArgumentException alreadyRegistered) {
            return (SystemProperty<String>) SystemProperty.getProperty(key)
                .orElseThrow(() -> alreadyRegistered);
        }
    }
}
