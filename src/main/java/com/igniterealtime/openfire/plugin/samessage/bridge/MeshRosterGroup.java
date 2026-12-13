package com.igniterealtime.openfire.plugin.samessage.bridge;

import org.jivesoftware.openfire.group.Group;
import org.jivesoftware.openfire.group.GroupAlreadyExistsException;
import org.jivesoftware.openfire.group.GroupManager;
import org.jivesoftware.openfire.group.GroupNameInvalidException;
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
import java.util.function.BiConsumer;

/**
 * Puts mesh operators in users' contact lists by keeping one plugin-owned, shared Openfire group's
 * membership equal to who is on the air. Shared-group roster items are never stored per user, and
 * nothing is written to LDAP: existing groups are only named as the audience.
 */
public class MeshRosterGroup {

    private static final Logger Log = LoggerFactory.getLogger(MeshRosterGroup.class);

    /** Shown as the roster group's name in every user's client. */
    private static final String DISPLAY_NAME = "ATAK Mesh";

    /** Set on the group so a later reader can tell who owns it. Openfire ignores unknown keys. */
    private static final String OWNER_PROPERTY = "plugin.samessage.owned";

    private volatile String groupName;
    private volatile boolean enabled;

    /**
     * Wraps every change to one member: {@link MucInjector#withoutOccupant} in the plugin, since
     * changing the group of a room occupant can send Openfire's MUC into endless recursion.
     */
    private volatile BiConsumer<JID, Runnable> fence = (member, change) -> change.run();

    /** What visibility was last applied, so it is not rewritten on every contact update. */
    private volatile String appliedVisibility;

    /**
     * Takes ownership of the group and reconciles it with the contacts on the air, which also clears
     * members a bridge that died without stopping left behind.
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

    /** Sets what every membership change runs inside; null runs them directly. */
    public void setFence(BiConsumer<JID, Runnable> fence) {
        this.fence = fence == null ? (member, change) -> change.run() : fence;
    }

    /** Empties the group and stops touching it. The group itself stays, since other settings may name it. */
    public synchronized void stop() {
        if (!enabled) return;
        enabled = false;
        retainOnly(List.of());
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

    /** Why roster sharing cannot run, or null when it can; shown on the settings page. */
    public static String unavailableReason() {
        try {
            if (!GroupManager.getInstance().isReadOnly()) return null;
        } catch (RuntimeException e) {
            Log.warn("could not ask the group provider whether it is writable", e);
            return "The group provider could not be reached; the Openfire log has the details.";
        }
        return "Groups on this server are read-only (" + providerName() + "), so the group "
            + "cannot be created. See the plugin's readme for the one setting that fixes it.";
    }

    /** The properties that make a read-only (LDAP) group provider writable, for the log. */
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
        GroupProvider provider = GroupManager.getInstance().getProvider();
        return provider == null ? "unknown" : provider.getClass().getName();
    }

    /**
     * Adds a contact to the group, which makes it appear in rosters. Members are bare JIDs, so
     * operators who share a callsign share one roster contact.
     */
    public void add(JID contactJid) {
        if (!enabled || contactJid == null) return;
        Group group = group(false);
        if (group == null) return;

        JID bare = contactJid.asBareJID();
        try {
            if (group.getMembers().contains(bare)) return;
            fence.accept(bare, () -> group.getMembers().add(bare));
            Log.debug("{} is now visible in rosters", bare);
        } catch (RuntimeException e) {
            // A read-only or failing group provider refuses writes unchecked.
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
            if (!group.getMembers().contains(bare)) return;
            fence.accept(bare, () -> group.getMembers().remove(bare));
            Log.debug("{} is no longer visible in rosters", bare);
        } catch (RuntimeException e) {
            Log.warn("could not remove {} from the '{}' roster group", bare, groupName, e);
        }
    }

    /** Makes the group hold exactly these contacts; removals first, so a renamed contact never shows twice. */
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
                fence.accept(jid, () -> group.getMembers().remove(jid));
            }
            for (JID jid : wanted) {
                if (!group.getMembers().contains(jid)) fence.accept(jid, () -> group.getMembers().add(jid));
            }
            if (!stale.isEmpty()) {
                Log.info("withdrew {} stale mesh contact(s) from the '{}' roster group",
                    stale.size(), groupName);
            }
        } catch (RuntimeException e) {
            Log.warn("could not reconcile the '{}' roster group", groupName, e);
        }
    }

    /** The group, creating it on first use. Null when it does not exist and cannot be created. */
    private Group group(boolean create) {
        String name = groupName;
        if (name == null) return null;

        GroupManager groups = GroupManager.getInstance();
        try {
            return groups.getGroup(name);
        } catch (GroupNotFoundException notYet) {
            if (!create) return null;
        } catch (RuntimeException e) {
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
        } catch (GroupNameInvalidException | RuntimeException e) {
            Log.error("could not create the '{}' group, so mesh contacts will not appear in "
                + "rosters", name, e);
            return null;
        }
    }

    /** Shares the group with everybody, or with the users of the named (for example LDAP) groups. */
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
        } catch (RuntimeException e) {
            Log.warn("could not set the visibility of the '{}' roster group", groupName, e);
        }
    }

    /**
     * Whether a user is among those the contact list is shared with: everybody when no group is
     * named, otherwise the members of the named groups. A group that cannot be read admits nobody.
     */
    public static boolean inAudience(String visibleTo, JID user) {
        List<String> audience = parseAudience(visibleTo);
        if (audience.isEmpty()) return true;
        GroupManager groups = GroupManager.getInstance();
        for (String name : audience) {
            try {
                if (groups.getGroup(name).isUser(user)) return true;
            } catch (GroupNotFoundException e) {
                Log.debug("the contact-list audience names '{}', which does not exist", name);
            } catch (RuntimeException e) {
                Log.warn("could not read the '{}' group to check who may search the mesh", name, e);
            }
        }
        return false;
    }

    /** Group names from a comma-separated list; empty means everybody. */
    static List<String> parseAudience(String visibleTo) {
        List<String> names = new ArrayList<>();
        if (visibleTo == null) return names;

        for (String name : visibleTo.split(",")) {
            String trimmed = name.strip();
            // "*" is how the sister federation plugin spells "everyone", so it is not taken as a group name.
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
