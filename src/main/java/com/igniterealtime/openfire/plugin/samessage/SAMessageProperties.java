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
