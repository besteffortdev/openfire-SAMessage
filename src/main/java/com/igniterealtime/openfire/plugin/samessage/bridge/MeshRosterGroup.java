package com.igniterealtime.openfire.plugin.samessage.bridge;

import org.jivesoftware.openfire.group.Group;
import org.jivesoftware.openfire.group.GroupAlreadyExistsException;
import org.jivesoftware.openfire.group.GroupManager;
import org.jivesoftware.openfire.group.GroupNotFoundException;
import org.jivesoftware.openfire.group.GroupProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.xmpp.packet.JID;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Puts mesh operators in ordinary users' contact lists, by keeping one shared Openfire group's
 * membership equal to who is currently on the air.
 *
 * <h2>Why a group, and why this group</h2>
 * Openfire's Contact List (Roster) Sharing already does exactly what is wanted here: the members of
 * a shared group appear in the rosters of everyone the group is shared with, and — the part that
 * matters — a roster item that exists <em>only</em> because of a shared group is built in memory
 * and never written to the database. So membership of this group is the whole of a mesh contact's
 * roster presence: add it and the contact appears for everyone, drop it and the contact is gone,
 * with nothing left behind in anyone's stored roster.
 *
 * <p>{@code RosterManager} is itself a {@code GroupEventListener}, so Openfire pushes the roster
 * change to every affected user the moment the membership changes. Nobody has to reconnect.</p>
 *
 * <h2>Nothing is written to LDAP</h2>
 * The obvious reading of "add the mesh users to a group" is to add them to the groups an
 * organisation already has, which on an AD-backed server means either writing to AD or replacing
 * Openfire's group provider with a wrapper that fabricates the extra members. The first is out of
 * scope by instruction; the second is worse than it looks, because {@code provider.group.className}
 * resolves through the thread context classloader and a plugin's class cannot be resolved at boot —
 * every LDAP group would read as empty until the plugin loaded.
 *
 * <p>Openfire's sharing model already separates the two ideas. A group is shared <em>with the users
 * of other groups</em>, so the mesh contacts live in this plugin's own group and the existing LDAP
 * groups are named as the audience. Same result, no AD object is touched, and the group provider is
 * left exactly as the server configured it.</p>
 */
public class MeshRosterGroup {

    private static final Logger Log = LoggerFactory.getLogger(MeshRosterGroup.class);

    /** Shown as the roster group's name in every user's client. */
    private static final String DISPLAY_NAME = "ATAK Mesh";

    /** Set on the group so a later reader can tell who owns it. Openfire ignores unknown keys. */
    private static final String OWNER_PROPERTY = "plugin.samessage.owned";

    private volatile String groupName;
    private volatile boolean enabled;

    /** What visibility was last applied, so it is not rewritten on every contact update. */
    private volatile String appliedVisibility;

    // ── lifecycle ───────────────────────────────────────────────────────────────

    /**
     * Takes ownership of the group and brings it in line with the contacts currently on the air.
     *
     * <p>The sweep is the same precaution {@link MucInjector} takes with ghost occupants, for the
     * same reason and one degree worse: group membership is real database state, so a bridge that
     * died without emptying the group leaves contacts in everyone's roster indefinitely, with no
     * mesh behind them. Reconciling against the live roster on every start is what makes that
     * self-correcting rather than something an admin has to notice.</p>
     *
     * @param keep the full JIDs of contacts that genuinely are on the air right now
     */
    public synchronized void start(String name, String visibleTo, Collection<JID> keep) {
        this.groupName = name == null || name.isBlank() ? "ATAK Mesh" : name.strip();
        this.enabled = true;
        this.appliedVisibility = null;

        Group group = group(true);
        if (group == null) {
            enabled = false;
            return;
        }
        applyVisibility(group, visibleTo);
        retainOnly(keep);
        Log.info("mesh contacts will appear in rosters through the '{}' group", groupName);
    }

    /**
     * Empties the group and stops touching it.
     *
     * <p>The group itself is left in place: an admin may have pointed other configuration at it,
     * and an empty shared group is harmless, where deleting one out from under a live server is
     * not. It is the membership that must not outlive the bridge.</p>
     */
    public synchronized void stop() {
        if (!enabled) return;
        enabled = false;
        try {
            retainOnly(List.of());
        } catch (Exception e) {
            Log.warn("could not empty the '{}' roster group", groupName, e);
        }
    }

    public boolean isEnabled() {
        return enabled;
    }

    public String groupName() {
        return groupName;
    }

    /** How many mesh contacts are currently in the group; -1 when it cannot be read. */
    public int size() {
        Group group = group(false);
        return group == null ? -1 : group.getMembers().size();
    }

    /**
     * Why roster sharing cannot run, or null when it can.
     *
     * <p>Surfaced on the settings page rather than only logged, because the one case that really
     * happens — an LDAP-backed group provider, which is read-only — looks from the admin console
     * exactly like the feature not working.</p>
     */
    public static String unavailableReason() {
        try {
            GroupManager groups = GroupManager.getInstance();
            if (!groups.isReadOnly()) return null;
            return "Groups on this server are read-only (" + providerName() + "), so the group "
                + "cannot be created. See the plugin's readme for the one setting that fixes it.";
        } catch (Exception e) {
            return "The group provider could not be reached: " + e.getMessage();
        }
    }

    /**
     * The full fix, for the log.
     *
     * <p>Kept apart from {@link #unavailableReason()} because the two audiences want different
     * things: the settings page wants a sentence saying why the group is missing, and the log is
     * where an admin goes for the three property names to paste.</p>
     */
    private static String howToFix() {
        String provider = providerName();
        return "Set provider.group.className to "
            + "org.jivesoftware.openfire.group.HybridGroupProvider, "
            + "hybridGroupProvider.primaryProvider.className to " + provider + ", and "
            + "hybridGroupProvider.secondaryProvider.className to "
            + "org.jivesoftware.openfire.group.DefaultGroupProvider. Existing groups keep resolving "
            + "through " + provider + ", the plugin's own group is created in Openfire's database, "
            + "and nothing is ever written to LDAP.";
    }

    private static String providerName() {
        try {
            GroupProvider provider = GroupManager.getInstance().getProvider();
            return provider == null ? "unknown" : provider.getClass().getName();
        } catch (Exception e) {
            return "unknown";
        }
    }

    // ── membership ──────────────────────────────────────────────────────────────

    /**
     * Adds a contact to the group, which is what makes it appear in rosters.
     *
     * <p>The member is the <em>bare</em> JID, {@code <callsign>@mesh.<domain>}, where the room
     * occupant uses the full one. Two operators sharing a callsign therefore collapse into a single
     * roster contact with two resources — which is faithful rather than lossy, because GeoChat
     * addresses by callsign, so a message to that contact reaches both of them either way.</p>
     */
    public void add(JID contactJid) {
        if (!enabled || contactJid == null) return;
        Group group = group(false);
        if (group == null) return;

        JID bare = contactJid.asBareJID();
        try {
            if (group.getMembers().contains(bare)) return;
            group.getMembers().add(bare);
            Log.debug("{} is now visible in rosters", bare);
        } catch (Exception e) {
            Log.warn("could not add {} to the '{}' roster group", bare, groupName, e);
        }
    }

    /** Removes a contact, which withdraws it from every roster it appeared in. */
    public void remove(JID contactJid) {
        if (!enabled || contactJid == null) return;
        Group group = group(false);
        if (group == null) return;

        JID bare = contactJid.asBareJID();
        try {
            if (group.getMembers().remove(bare)) {
                Log.debug("{} is no longer visible in rosters", bare);
            }
        } catch (Exception e) {
            Log.warn("could not remove {} from the '{}' roster group", bare, groupName, e);
        }
    }

    /**
     * Makes the group hold exactly these contacts and no others.
     *
     * <p>Removals happen before additions so that a contact that has changed callsign — a genuine
     * change of JID — cannot be briefly present under both names.</p>
     */
    public synchronized void retainOnly(Collection<JID> keep) {
        Group group = group(false);
        if (group == null) return;

        Set<JID> wanted = new HashSet<>();
        if (keep != null) {
            for (JID jid : keep) {
                if (jid != null) wanted.add(jid.asBareJID());
            }
        }

        try {
            List<JID> stale = new ArrayList<>();
            for (JID member : group.getMembers()) {
                if (!wanted.contains(member)) stale.add(member);
            }
            for (JID jid : stale) {
                group.getMembers().remove(jid);
            }
            for (JID jid : wanted) {
                if (!group.getMembers().contains(jid)) group.getMembers().add(jid);
            }
            if (!stale.isEmpty()) {
                Log.info("withdrew {} stale mesh contact(s) from the '{}' roster group",
                    stale.size(), groupName);
            }
        } catch (Exception e) {
            Log.warn("could not reconcile the '{}' roster group", groupName, e);
        }
    }

    // ── the group itself ────────────────────────────────────────────────────────

    /** The group, creating it on first use. Null when it does not exist and cannot be created. */
    private Group group(boolean create) {
        String name = groupName;
        if (name == null) return null;

        GroupManager groups = GroupManager.getInstance();
        try {
            return groups.getGroup(name);
        } catch (GroupNotFoundException notYet) {
            if (!create) return null;
        } catch (Exception e) {
            Log.warn("could not read the '{}' roster group", name, e);
            return null;
        }

        String unavailable = unavailableReason();
        if (unavailable != null) {
            Log.error("the '{}' group could not be created. {} {}", name, unavailable, howToFix());
            return null;
        }

        try {
            Group created = groups.createGroup(name);
            created.setDescription("Operators reachable over the ATAK radio mesh. Membership is "
                + "maintained by the SAMessage plugin and is emptied when the bridge stops.");
            created.getProperties().put(OWNER_PROPERTY, "true");
            Log.info("created the '{}' group to hold mesh contacts", name);
            return created;
        } catch (GroupAlreadyExistsException raced) {
            // Another node, or another incarnation of this plugin, got there first.
            try {
                return groups.getGroup(name);
            } catch (GroupNotFoundException gone) {
                return null;
            }
        } catch (Exception e) {
            Log.error("could not create the '{}' group, so mesh contacts will not appear in "
                + "rosters", name, e);
            return null;
        }
    }

    /**
     * Shares the group with everybody, or with the users of the named groups.
     *
     * <p>The named groups are where an LDAP group belongs: it says <em>who sees</em> the mesh
     * contacts. Sharing with nobody is not offered — a group holding mesh contacts that no one can
     * see is indistinguishable from the feature being switched off, and there is already a switch
     * for that.</p>
     */
    private void applyVisibility(Group group, String visibleTo) {
        List<String> audience = parseAudience(visibleTo);
        String signature = audience.isEmpty() ? "*" : String.join(",", audience);
        if (signature.equals(appliedVisibility)) return;

        try {
            if (audience.isEmpty()) {
                group.shareWithEverybody(DISPLAY_NAME);
                Log.info("the '{}' group is visible to everybody", groupName);
            } else {
                group.shareWithUsersInGroups(audience, DISPLAY_NAME);
                Log.info("the '{}' group is visible to the users of {}", groupName, audience);
            }
            appliedVisibility = signature;
        } catch (Exception e) {
            Log.warn("could not set the visibility of the '{}' roster group", groupName, e);
        }
    }

    /** Group names from a comma-separated list; empty means everybody. */
    static List<String> parseAudience(String visibleTo) {
        List<String> names = new ArrayList<>();
        if (visibleTo == null) return names;

        for (String name : visibleTo.split(",")) {
            String trimmed = name.strip();
            // "*" is how the sister federation plugin spells "everyone" in its own visibility
            // lists, so it is accepted here rather than becoming a group named "*" that matches
            // nothing and shares the contacts with no one.
            if (trimmed.isEmpty() || trimmed.equals("*")) continue;
            if (!containsIgnoreCase(names, trimmed)) names.add(trimmed);
        }
        return names;
    }

    private static boolean containsIgnoreCase(List<String> names, String candidate) {
        for (String name : names) {
            if (name.toLowerCase(Locale.ROOT).equals(candidate.toLowerCase(Locale.ROOT))) return true;
        }
        return false;
    }
}
