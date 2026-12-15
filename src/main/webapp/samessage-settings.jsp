<%-- Server-wide bridge settings and live status. --%>
<%@ page contentType="text/html;charset=UTF-8" %>
<%@ page import="com.igniterealtime.openfire.plugin.samessage.RoomBinding" %>
<%@ page import="com.igniterealtime.openfire.plugin.samessage.SAMessageProperties" %>
<%@ page import="com.igniterealtime.openfire.plugin.samessage.bridge.GeoChatEgress" %>
<%@ page import="com.igniterealtime.openfire.plugin.samessage.bridge.GeoChatIngress" %>
<%@ page import="com.igniterealtime.openfire.plugin.samessage.bridge.MeshContactFeed" %>
<%@ page import="com.igniterealtime.openfire.plugin.samessage.bridge.MeshRosterGroup" %>
<%@ page import="org.jivesoftware.openfire.XMPPServer" %>
<%@ page import="com.igniterealtime.openfire.plugin.samessage.cot.CotXml" %>
<%@ page import="com.igniterealtime.openfire.plugin.samessage.mesh.KnownContact" %>
<%@ page import="com.igniterealtime.openfire.plugin.samessage.mesh.KnownContacts" %>
<%@ page import="com.igniterealtime.openfire.plugin.samessage.mesh.MeshContact" %>
<%@ page import="com.igniterealtime.openfire.plugin.samessage.mesh.RelayedIdentities" %>
<%@ page import="com.igniterealtime.openfire.plugin.samessage.net.MulticastTransport" %>
<%@ page import="org.dom4j.Element" %>
<%@ page import="org.jivesoftware.util.JiveGlobals" %>
<%@ page import="org.xmpp.packet.JID" %>
<%@ page import="org.jivesoftware.util.SystemProperty" %>
<%@ page import="javax.servlet.http.HttpServletRequest" %>
<%@ page import="java.net.URLEncoder" %>
<%@ page import="java.nio.charset.StandardCharsets" %>
<%@ page import="java.util.ArrayList" %>
<%@ page import="java.util.Comparator" %>
<%@ page import="java.util.Date" %>
<%@ page import="java.util.List" %>
<%@ page import="java.util.Map" %>
<%@ include file="samessage-page.jspf" %>
<%!
    // A blank or unparseable field falls back to the property's own default, never to a copy of it.

    /** The field's text, stripped. */
    static void setText(HttpServletRequest request, String field, SystemProperty<String> prop) {
        prop.setValue(ParamUtils.getStringParameter(request, field, prop.getDefaultValue()).strip());
    }

    static void setNumber(HttpServletRequest request, String field, SystemProperty<Integer> prop) {
        prop.setValue(ParamUtils.getIntParameter(request, field, prop.getDefaultValue()));
    }

    /** A checkbox: absent from the post means unticked. */
    static void setFlag(HttpServletRequest request, String field, SystemProperty<Boolean> prop) {
        prop.setValue(ParamUtils.getBooleanParameter(request, field));
    }
%>
<%
    boolean save = ParamUtils.getBooleanParameter(request, "save");
    boolean forget = ParamUtils.getBooleanParameter(request, "forget");
    boolean forgetAll = ParamUtils.getBooleanParameter(request, "forgetAll");
    boolean forgetRelayed = ParamUtils.getBooleanParameter(request, "forgetRelayed");

    if (save && manager != null) {
        try {
            setFlag(request, "enabled", SAMessageProperties.ENABLED);
            setText(request, "iface", SAMessageProperties.INTERFACE);
            setText(request, "saGroup", SAMessageProperties.SA_GROUP);
            setNumber(request, "saPort", SAMessageProperties.SA_PORT);
            setText(request, "chatGroup", SAMessageProperties.CHAT_GROUP);
            setNumber(request, "chatPort", SAMessageProperties.CHAT_PORT);
            setNumber(request, "ttl", SAMessageProperties.TTL);
            setFlag(request, "loopback", SAMessageProperties.LOOPBACK);
            setText(request, "ignoredSources", SAMessageProperties.IGNORED_SOURCES);
            setText(request, "takServers", SAMessageProperties.TAK_SERVERS);
            setFlag(request, "relayedIdentities", SAMessageProperties.RELAYED_IDENTITIES);
            setText(request, "protocol", SAMessageProperties.PROTOCOL_VERSION);
            setNumber(request, "egressRate", SAMessageProperties.EGRESS_MAX_PER_MINUTE);
            setNumber(request, "grace", SAMessageProperties.CONTACT_STALE_GRACE_SECONDS);
            setFlag(request, "rosterSharing", SAMessageProperties.ROSTER_SHARING);
            setText(request, "rosterGroup", SAMessageProperties.ROSTER_GROUP);
            setText(request, "rosterVisibleTo", SAMessageProperties.ROSTER_VISIBLE_TO);
            setFlag(request, "contactFeed", SAMessageProperties.CONTACT_FEED);
            setText(request, "contactFeedVisibleTo", SAMessageProperties.CONTACT_FEED_VISIBLE_TO);
            setFlag(request, "directMessages", SAMessageProperties.DIRECT_MESSAGES);
            setFlag(request, "meshPresence", SAMessageProperties.MESH_PRESENCE);
            setFlag(request, "receipts", SAMessageProperties.RECEIPTS);
            setFlag(request, "retryUntilRead", SAMessageProperties.RETRY_UNTIL_READ);
            setNumber(request, "retryInterval", SAMessageProperties.RETRY_INTERVAL_SECONDS);
            setNumber(request, "retryWindow", SAMessageProperties.RETRY_WINDOW_SECONDS);
            setFlag(request, "keepOffline", SAMessageProperties.KEEP_OFFLINE_CONTACTS);
            setNumber(request, "retentionDays", SAMessageProperties.CONTACT_RETENTION_DAYS);
            setNumber(request, "holdHours", SAMessageProperties.HOLD_MESSAGES_HOURS);
            setFlag(request, "search", SAMessageProperties.SEARCH);
            setText(request, "meshTeam", SAMessageProperties.MESH_TEAM);
            // Not stripped, so " (mesh)" can be written; empty means the callsign alone.
            SAMessageProperties.MESH_NICKNAME_SUFFIX.setValue(
                ParamUtils.getStringParameter(request, "meshNicknameSuffix", ""));

            manager.reconfigure();

            successMessage = manager.isTransportRunning()
                ? "Settings saved. The bridge is listening on the mesh."
                : SAMessageProperties.ENABLED.getValue()
                    ? "Settings saved, but the bridge could not start: " + manager.lastStartError()
                    : "Settings saved. The bridge is switched off.";
        } catch (RuntimeException e) {
            errorMessage = failure("apply the settings", e);
        }
    } else if (forget && manager != null) {
        try {
            String uid = ParamUtils.getParameter(request, "uid");
            successMessage = manager.forgetContact(uid)
                ? "Forgot the operator. They left contact lists, and any messages held for them went back to their senders."
                : "That operator is on the air, or was already forgotten, so nothing changed.";
        } catch (RuntimeException e) {
            errorMessage = failure("forget the operator", e);
        }
    } else if (forgetAll && manager != null) {
        try {
            int n = manager.forgetOffAirContacts();
            successMessage = "Forgot " + n + " operator(s) who were off the air. Operators on the air are kept.";
        } catch (RuntimeException e) {
            errorMessage = failure("forget the operators off the air", e);
        }
    } else if (forgetRelayed && manager != null) {
        try {
            String uid = ParamUtils.getParameter(request, "uid");
            successMessage = manager.forgetRelayedIdentity(uid)
                ? "Deleted the operator learned from the TAK Server. It is learned again the next time the TAK Server relays its beacon."
                : "That operator was already gone, so nothing changed.";
        } catch (RuntimeException e) {
            errorMessage = failure("delete the learned operator", e);
        }
    }
%>
<html>
<head>
    <title>ATAK Bridge Settings</title>
    <meta name="pageID" content="samessage-settings"/>
</head>
<body>

<%@ include file="samessage-messages.jspf" %>

<% if (manager == null) { %>
<p>The ATAK bridge is not running; the Openfire log says why.</p>
<% } else { %>

<p>
    Bridges ATAK/WinTAK GeoChat on a radio mesh into group chat rooms. Bind a room to an ATAK
    conversation from that room's <b>ATAK Bridge</b> page.
</p>

<%-- Everything in here is read-only and refreshed every 5 seconds by the script at the end. --%>
<div id="samessage-live">
<div class="jive-contentBoxHeader">Status</div>
<div class="jive-contentBox">
    <table cellpadding="3" cellspacing="0" border="0" width="100%">
        <tr>
            <td width="20%" nowrap><b>Bridge</b></td>
            <td>
                <% if (manager.isTransportRunning()) { %>
                    Listening on the mesh
                <% } else if (!SAMessageProperties.ENABLED.getValue()) { %>
                    Switched off
                <% } else { %>
                    <span style="color:#a00">Failed to start<%= manager.lastStartError() == null ? ""
                        : ": " + StringUtils.escapeHTMLTags(manager.lastStartError()) %></span>
                <% } %>
            </td>
        </tr>
        <tr>
            <td nowrap><b>Bridged rooms</b></td>
            <td><%= manager.getBindings().size() %> configured, <%= manager.getBindings().activeChatrooms().size() %> conversation(s) followed</td>
        </tr>
        <tr>
            <td nowrap><b>Mesh contacts</b></td>
            <td><%= manager.getContacts().size() %></td>
        </tr>
        <tr>
            <td nowrap><b>Transmitting as</b></td>
            <td>
                TAK protocol version <%= manager.getNegotiator().negotiatedVersion() %>
                <span class="jive-description">
                    (<%= manager.getNegotiator().peerCount() %> peer(s) heard from; one legacy
                    XML-only client on the segment forces every sender down to version 0)
                </span>
            </td>
        </tr>
        <% if (!manager.isTransportRunning()) { %>
        <tr>
            <td nowrap><b>Interfaces here</b></td>
            <td>
                <span class="jive-description">
                    <%= StringUtils.escapeHTMLTags(String.join(" · ", MulticastTransport.available())) %>
                </span>
            </td>
        </tr>
        <% } %>
    </table>

    <% if (manager.isTransportRunning()) {
        MulticastTransport.Stats sa = manager.getTransport().stats(MulticastTransport.Channel.SA);
        MulticastTransport.Stats chat = manager.getTransport().stats(MulticastTransport.Channel.CHAT);
        // Not named "out": that is the JSP's own writer.
        GeoChatIngress.Stats ingressStats = manager.getIngress().stats();
        GeoChatEgress.Stats egressStats = manager.getEgress().stats();
    %>
    <br>
    <table class="jive-table" cellpadding="3" cellspacing="0" border="0" width="100%">
        <thead>
        <tr>
            <th nowrap>Channel</th><th nowrap>Group</th><th nowrap>Received</th>
            <th nowrap>Undecodable</th><th nowrap>Sent</th><th nowrap>Send errors</th>
        </tr>
        </thead>
        <tbody>
        <tr>
            <td>Situational awareness</td>
            <td><%= StringUtils.escapeHTMLTags(String.valueOf(sa.group())) %></td>
            <td><%= sa.received() %></td><td><%= sa.decodeFailures() %></td>
            <td><%= sa.sent() %></td><td><%= sa.sendFailures() %></td>
        </tr>
        <tr>
            <td>GeoChat</td>
            <td><%= StringUtils.escapeHTMLTags(String.valueOf(chat.group())) %></td>
            <td><%= chat.received() %></td><td><%= chat.decodeFailures() %></td>
            <td><%= chat.sent() %></td><td><%= chat.sendFailures() %></td>
        </tr>
        </tbody>
    </table>
    <br>
    <table class="jive-table" cellpadding="3" cellspacing="0" border="0" width="100%">
        <thead>
        <tr><th nowrap>Direction</th><th nowrap>Delivered</th><th nowrap>Dropped</th></tr>
        </thead>
        <tbody>
        <tr>
            <td>Mesh &rarr; rooms</td>
            <td><%= ingressStats.delivered() %></td>
            <td>
                <%= ingressStats.droppedOwn() %> own echo,
                <%= ingressStats.droppedDuplicate() %> retransmit,
                <%= ingressStats.droppedUnbound() %> no room bound
            </td>
        </tr>
        <tr>
            <td>Rooms &rarr; mesh</td>
            <td><%= egressStats.sent() %></td>
            <td>
                <%= egressStats.droppedRateLimited() %> rate limited (<%= egressStats.ratePerMinute() %>/min),
                <%= egressStats.droppedTransport() %> transmit failed
            </td>
        </tr>
        </tbody>
    </table>
    <% } %>
</div>

<%
    // Everyone on the air, then those remembered while off the air, most recently heard first.
    KnownContacts knownContacts = manager.getKnownContacts();
    List<KnownContact> offAir = new ArrayList<>();
    for (KnownContact c : knownContacts.all()) {
        if (!manager.isOnAir(c.uid)) offAir.add(c);
    }
    offAir.sort(Comparator.comparingLong(KnownContact::lastSeen).reversed());
    var heldStats = manager.heldStats();
%>
<% if (manager.getContacts().size() > 0 || !offAir.isEmpty()) { %>
<br>
<div class="jive-contentBoxHeader">Contacts on the mesh</div>
<div class="jive-contentBox">
    <p>
        <%= manager.getContacts().size() %> on the air<% if (knownContacts.isEnabled()) { %>,
        <%= offAir.size() %> off the air and remembered<% } %>.
        <% if (heldStats.waiting() > 0) { %>
            <b><%= heldStats.waiting() %></b> message(s) wait for operators to come back.
        <% } %>
        <% if (knownContacts.isFull()) { %>
            <span style="color:#a00">The limit of <%= KnownContacts.MAX_KNOWN %> remembered operators
            is reached, so newer ones are not kept. Forget some below.</span>
        <% } %>
    </p>
    <table class="jive-table" cellpadding="3" cellspacing="0" border="0" width="100%">
        <thead>
        <tr><th nowrap>Callsign</th><th nowrap>Team</th><th nowrap>Role</th><th nowrap>UID</th>
            <th nowrap>Address</th><th nowrap>Status</th><th nowrap>Held</th><th>&nbsp;</th></tr>
        </thead>
        <tbody>
        <% for (MeshContact contact : manager.getContacts().all()) { %>
        <tr>
            <td><%= StringUtils.escapeHTMLTags(contact.displayName()) %></td>
            <td><%= contact.team == null ? "&mdash;" : StringUtils.escapeHTMLTags(contact.team) %></td>
            <td><%= contact.role == null ? "&mdash;" : StringUtils.escapeHTMLTags(contact.role) %></td>
            <td><span class="jive-description"><%= StringUtils.escapeHTMLTags(contact.uid) %></span></td>
            <td nowrap><%= contact.source == null ? "&mdash;" : StringUtils.escapeHTMLTags(contact.source.getHostAddress()) %></td>
            <td>On the air <span class="jive-description"><%= String.format("%.5f, %.5f", contact.lat, contact.lon) %></span></td>
            <td><%= manager.heldFor(contact.uid) %></td>
            <td>&nbsp;</td>
        </tr>
        <% } %>
        <% for (KnownContact contact : offAir) { %>
        <tr>
            <td><%= StringUtils.escapeHTMLTags(contact.displayName()) %></td>
            <td><%= contact.team() == null ? "&mdash;" : StringUtils.escapeHTMLTags(contact.team()) %></td>
            <td><%= contact.role() == null ? "&mdash;" : StringUtils.escapeHTMLTags(contact.role()) %></td>
            <td><span class="jive-description"><%= StringUtils.escapeHTMLTags(contact.uid) %></span></td>
            <td>&mdash;</td>
            <td><span class="jive-description">Off the air, last heard
                <%= StringUtils.escapeHTMLTags(JiveGlobals.formatDateTime(new Date(contact.lastSeen()))) %></span></td>
            <td><%= manager.heldFor(contact.uid) %></td>
            <td nowrap>
                <form action="samessage-settings.jsp" method="post" style="margin:0">
                    <input type="hidden" name="csrf" value="<%= csrf == null ? "" : csrf %>">
                    <input type="hidden" name="forget" value="true">
                    <input type="hidden" name="uid" value="<%= StringUtils.escapeForXML(contact.uid) %>">
                    <input type="submit" value="Forget">
                </form>
            </td>
        </tr>
        <% } %>
        </tbody>
    </table>
    <% if (!offAir.isEmpty()) { %>
    <br>
    <form action="samessage-settings.jsp" method="post">
        <input type="hidden" name="csrf" value="<%= csrf == null ? "" : csrf %>">
        <input type="hidden" name="forgetAll" value="true">
        <input type="submit" value="Forget everyone off the air">
        <span class="jive-description">They leave contact lists, and messages held for them go back to
        their senders. Anyone heard again is remembered again.</span>
    </form>
    <% } %>
</div>
<% } %>

<% if (SAMessageProperties.RELAYED_IDENTITIES.getValue()) {
    List<RelayedIdentities.Identity> learned = manager.relayedIdentities();
%>
<br>
<div class="jive-contentBoxHeader">Operators learned from TAK Servers</div>
<div class="jive-contentBox">
    <p>
        The beacons the TAK Servers below relay onto the mesh, kept 24 hours after each was last heard.
        A user whose XMPP nickname is one of these callsigns sends to the mesh as that operator, and
        while they are signed in the operator's beacons are re-sent with this bridge as reply address.
        <i>Delete</i> forgets an operator and stops re-sending their beacon; it is learned again the next
        time its TAK Server relays it.
    </p>
    <% if (learned.isEmpty()) { %>
    <p class="jive-description">No relayed beacon heard yet<%= manager.takServerStats().entries().isEmpty()
        ? ": no TAK Server is listed under Mesh connection." : "." %></p>
    <% } else { %>
    <table class="jive-table" cellpadding="3" cellspacing="0" border="0" width="100%">
        <thead>
        <tr><th nowrap>Callsign</th><th nowrap>Team</th><th nowrap>Role</th><th nowrap>UID</th>
            <th nowrap>Type</th><th nowrap>Position</th><th nowrap>From</th><th nowrap>Last heard</th>
            <th nowrap>XMPP user</th><th nowrap>Mesh reaches them through</th><th nowrap>CoT</th><th></th></tr>
        </thead>
        <tbody>
        <% for (RelayedIdentities.Identity id : learned) {
            Element group = id.beacon().detailChild("__group");
            Element relayedContact = id.beacon().detailChild("contact");
            String endpoint = relayedContact == null ? null : relayedContact.attributeValue("endpoint");
            JID user = manager.relayedUserFor(id.uid());
        %>
        <tr>
            <td><b><%= StringUtils.escapeHTMLTags(id.callsign()) %></b></td>
            <td><%= group == null || group.attributeValue("name") == null ? "&mdash;" : StringUtils.escapeHTMLTags(group.attributeValue("name")) %></td>
            <td><%= group == null || group.attributeValue("role") == null ? "&mdash;" : StringUtils.escapeHTMLTags(group.attributeValue("role")) %></td>
            <td><span class="jive-description"><%= StringUtils.escapeHTMLTags(id.uid()) %></span></td>
            <td><span class="jive-description"><%= StringUtils.escapeHTMLTags(String.valueOf(id.beacon().type)) %></span></td>
            <td nowrap><span class="jive-description"><%= String.format("%.5f, %.5f", id.beacon().lat, id.beacon().lon) %></span></td>
            <td nowrap><%= id.source() == null ? "&mdash;" : StringUtils.escapeHTMLTags(id.source().getHostAddress()) %></td>
            <td nowrap><span class="jive-description"><%= StringUtils.escapeHTMLTags(JiveGlobals.formatDateTime(new Date(id.lastHeard()))) %></span></td>
            <td><%= user == null ? "<span class=\"jive-description\">none signed in with this nickname</span>" : StringUtils.escapeHTMLTags(user.toBareJID()) %></td>
            <td><%= manager.relayedThroughBridge(id.uid()) ? "This bridge"
                : "The TAK Server <span class=\"jive-description\">(" + StringUtils.escapeHTMLTags(String.valueOf(endpoint)) + ")</span>" %></td>
            <td>
                <details data-key="<%= StringUtils.escapeForXML(id.uid()) %>">
                    <summary>Show</summary>
                    <pre style="white-space:pre-wrap; word-break:break-all; max-width:40em; margin:0.3em 0 0"><%= StringUtils.escapeHTMLTags(CotXml.toXml(id.beacon())) %></pre>
                </details>
            </td>
            <td nowrap>
                <form action="samessage-settings.jsp" method="post" style="margin:0">
                    <input type="hidden" name="csrf" value="<%= csrf == null ? "" : csrf %>">
                    <input type="hidden" name="forgetRelayed" value="true">
                    <input type="hidden" name="uid" value="<%= StringUtils.escapeForXML(id.uid()) %>">
                    <input type="submit" value="Delete">
                </form>
            </td>
        </tr>
        <% } %>
        </tbody>
    </table>
    <% } %>
</div>
<% } %>

<% if (manager.getBindings().size() > 0) { %>
<br>
<div class="jive-contentBoxHeader">Bridged rooms</div>
<div class="jive-contentBox">
    <table class="jive-table" cellpadding="3" cellspacing="0" border="0" width="100%">
        <thead>
        <tr><th nowrap>Room</th><th nowrap>ATAK conversation</th><th nowrap>Flow</th><th nowrap>Active</th></tr>
        </thead>
        <tbody>
        <% for (RoomBinding binding : manager.getBindings().all()) {
            String href = "muc-room-samessage.jsp?roomJID="
                + URLEncoder.encode(binding.roomJid, StandardCharsets.UTF_8);
        %>
        <tr>
            <td><a href="<%= href %>"><%= StringUtils.escapeHTMLTags(binding.roomJid) %></a></td>
            <td><%= StringUtils.escapeHTMLTags(binding.chatroom) %></td>
            <td><%= binding.direction %></td>
            <td><%= binding.enabled ? "Yes" : "No" %></td>
        </tr>
        <% } %>
        </tbody>
    </table>
</div>
<% } %>
</div>

<br>
<form action="samessage-settings.jsp" method="post">
    <input type="hidden" name="csrf" value="<%= csrf == null ? "" : csrf %>">
    <input type="hidden" name="save" value="true">

    <div class="jive-contentBoxHeader">Mesh connection</div>
    <div class="jive-contentBox">
        <table cellpadding="3" cellspacing="0" border="0" width="100%">
            <tr>
                <td width="1%" nowrap>
                    <input type="checkbox" name="enabled" id="enabled"
                           <%= SAMessageProperties.ENABLED.getValue() ? "checked" : "" %>>
                </td>
                <td>
                    <label for="enabled"><b>Run the bridge on this server</b></label><br>
                    <span class="jive-description">
                        Leave off on servers with no interface on the mesh.
                    </span>
                </td>
            </tr>
            <tr><td colspan="2">&nbsp;</td></tr>
            <tr>
                <td nowrap><label for="iface">Network interface:</label></td>
                <td>
                    <input type="text" name="iface" id="iface" size="30"
                           value="<%= StringUtils.escapeForXML(SAMessageProperties.INTERFACE.getValue()) %>">
                    <br>
                    <span class="jive-description">
                        Name or address. Empty lets the OS choose, which is usually wrong here.
                        Available: <%= StringUtils.escapeHTMLTags(String.join(" · ", MulticastTransport.available())) %>
                    </span>
                </td>
            </tr>
            <tr>
                <td nowrap><label for="saGroup">Situational awareness:</label></td>
                <td>
                    <input type="text" name="saGroup" id="saGroup" size="18"
                           value="<%= StringUtils.escapeForXML(SAMessageProperties.SA_GROUP.getValue()) %>">
                    port
                    <input type="text" name="saPort" size="6" value="<%= SAMessageProperties.SA_PORT.getValue() %>">
                    <span class="jive-description">&nbsp;ATAK default: 239.2.3.1 : 6969</span>
                </td>
            </tr>
            <tr>
                <td nowrap><label for="chatGroup">GeoChat:</label></td>
                <td>
                    <input type="text" name="chatGroup" id="chatGroup" size="18"
                           value="<%= StringUtils.escapeForXML(SAMessageProperties.CHAT_GROUP.getValue()) %>">
                    port
                    <input type="text" name="chatPort" size="6" value="<%= SAMessageProperties.CHAT_PORT.getValue() %>">
                    <span class="jive-description">&nbsp;ATAK default: 224.10.10.1 : 17012</span>
                </td>
            </tr>
            <tr>
                <td nowrap><label for="ttl">Multicast TTL:</label></td>
                <td>
                    <input type="text" name="ttl" id="ttl" size="6" value="<%= SAMessageProperties.TTL.getValue() %>">
                    <span class="jive-description">
                        &nbsp;Hops allowed. 1 confines traffic to the local segment.
                    </span>
                </td>
            </tr>
            <tr>
                <td width="1%" nowrap>
                    <input type="checkbox" name="loopback" id="loopback"
                           <%= SAMessageProperties.LOOPBACK.getValue() ? "checked" : "" %>>
                </td>
                <td>
                    <label for="loopback">Receive our own transmissions back</label><br>
                    <span class="jive-description">
                        Only if another TAK application runs on this host.
                    </span>
                </td>
            </tr>
            <%
                SAMessageManager.IgnoredSourceStats ignored = manager.ignoredSourceStats();
            %>
            <tr>
                <td nowrap><label for="ignoredSources">Ignore CoT from:</label></td>
                <td>
                    <input type="text" name="ignoredSources" id="ignoredSources" size="50"
                           value="<%= StringUtils.escapeForXML(SAMessageProperties.IGNORED_SOURCES.getValue()) %>">
                    <br>
                    <span class="jive-description">
                        IP addresses or subnets, separated by commas, e.g. <code>203.0.113.5, 198.51.100.0/24</code>.
                        Everything they send is dropped: contacts, chat, receipts. For a TAK Server relaying
                        its users onto the mesh, use <em>TAK Servers</em> below instead. Contacts already heard
                        from them are removed on save.
                        <% if (!ignored.entries().isEmpty()) { %>
                            <br>Ignoring <%= StringUtils.escapeHTMLTags(String.join(", ", ignored.entries())) %>:
                            <%= ignored.framesIgnored() %> message(s) dropped since the plugin started.
                        <% } %>
                    </span>
                    <% if (!ignored.rejected().isEmpty()) { %>
                        <br><span style="color:#a00">
                            Not an IP address or subnet, so not applied:
                            <%= StringUtils.escapeHTMLTags(String.join(", ", ignored.rejected())) %>
                        </span>
                    <% } %>
                </td>
            </tr>
            <%
                SAMessageManager.IgnoredSourceStats tak = manager.takServerStats();
                List<RelayedIdentities.Identity> relayedIds = manager.relayedIdentities();
            %>
            <tr>
                <td nowrap><label for="takServers">TAK Servers:</label></td>
                <td>
                    <input type="text" name="takServers" id="takServers" size="50"
                           value="<%= StringUtils.escapeForXML(SAMessageProperties.TAK_SERVERS.getValue()) %>">
                    <br>
                    <span class="jive-description">
                        TAK Servers relaying their users onto the mesh: IP addresses or subnets, as above.
                        Nothing they send is bridged, so their users do not appear twice; their beacons
                        are read only to name the operators below. An address listed here and under
                        <em>Ignore CoT from</em> counts as a TAK Server.
                        <% if (!tak.entries().isEmpty()) { %>
                            <br>TAK Servers <%= StringUtils.escapeHTMLTags(String.join(", ", tak.entries())) %>:
                            <%= tak.framesIgnored() %> message(s) received since the plugin started, none bridged.
                        <% } %>
                    </span>
                    <% if (!tak.entries().isEmpty()) {
                           // The listener advertises "address:port:tcp"; only the address is wanted here.
                           String bridgeEndpoint = manager.unicastStats().endpoint();
                           String bridgeAddress = bridgeEndpoint == null ? null
                               : bridgeEndpoint.substring(0, bridgeEndpoint.lastIndexOf(':', bridgeEndpoint.lastIndexOf(':') - 1));
                           String fromBridge = bridgeAddress == null ? "&lt;this server's mesh address&gt;"
                               : StringUtils.escapeHTMLTags(bridgeAddress);
                           String saGroup = StringUtils.escapeHTMLTags(SAMessageProperties.SA_GROUP.getValue());
                           String chatGroup = StringUtils.escapeHTMLTags(SAMessageProperties.CHAT_GROUP.getValue()); %>
                        <div style="margin-top:0.5em; padding:0.4em 0.6em; border-left:3px solid #c80; background:#fff8e6">
                            <b>If a TAK Server listed here also has an input listening to the mesh multicast,</b>
                            add a firewall rule <b>on the TAK Server's host</b> that drops the multicast this
                            Openfire server (<%= fromBridge %>) sends. The bridge re-sends CoT the TAK Server
                            already sent (copies of the beacons it relays, and messages sent as its operators),
                            and the TAK Server would take them back in as new traffic. A TAK Server input cannot
                            ignore one sender by itself, so the filtering has to happen in the firewall. With
                            iptables, for example:
                            <pre style="margin:0.4em 0 0">iptables -I INPUT -s <%= fromBridge %> -d <%= saGroup %> -p udp --dport <%= SAMessageProperties.SA_PORT.getValue() %> -j DROP
iptables -I INPUT -s <%= fromBridge %> -d <%= chatGroup %> -p udp --dport <%= SAMessageProperties.CHAT_PORT.getValue() %> -j DROP</pre>
                        </div>
                    <% } %>
                    <% if (!tak.rejected().isEmpty()) { %>
                        <br><span style="color:#a00">
                            Not an IP address or subnet, so not applied:
                            <%= StringUtils.escapeHTMLTags(String.join(", ", tak.rejected())) %>
                        </span>
                    <% } %>
                </td>
            </tr>
            <tr>
                <td width="1%" nowrap>
                    <input type="checkbox" name="relayedIdentities" id="relayedIdentities"
                           <%= SAMessageProperties.RELAYED_IDENTITIES.getValue() ? "checked" : "" %>>
                </td>
                <td>
                    <label for="relayedIdentities">Send as the operator a TAK Server relays</label><br>
                    <span class="jive-description">
                        A user whose XMPP nickname is the callsign of an operator a TAK Server above relays
                        sends to the mesh as that operator, so the mesh sees one HUGO, not two. While the user
                        is signed in, the operator's relayed beacons are re-sent with this bridge as the
                        reply address, so the mesh can write to them, first or in reply.
                        <% if (SAMessageProperties.RELAYED_IDENTITIES.getValue() && tak.entries().isEmpty()) { %>
                            <br><span style="color:#a00">No TAK Server is listed, so no operator can be matched.</span>
                        <% } %>
                        <% if (SAMessageProperties.RELAYED_IDENTITIES.getValue()) { %>
                            <br><%= relayedIds.size() %> relayed operator(s) heard in the last 24 hours, listed under
                            <i>Operators learned from TAK Servers</i> above.
                        <% } %>
                    </span>
                </td>
            </tr>
        </table>
    </div>

    <br>
    <div class="jive-contentBoxHeader">Behaviour</div>
    <div class="jive-contentBox">
        <table cellpadding="3" cellspacing="0" border="0" width="100%">
            <tr>
                <td width="20%" nowrap><label for="protocol">Wire format:</label></td>
                <td>
                    <%
                        String protocol = SAMessageProperties.PROTOCOL_VERSION.getValue();
                    %>
                    <select name="protocol" id="protocol">
                        <option value="auto" <%= "auto".equalsIgnoreCase(protocol) ? "selected" : "" %>>
                            Negotiate automatically
                        </option>
                        <option value="1" <%= "1".equals(protocol) ? "selected" : "" %>>
                            Always protobuf (TAK protocol v1)
                        </option>
                        <option value="0" <%= "0".equals(protocol) ? "selected" : "" %>>
                            Always XML (TAK protocol v0)
                        </option>
                    </select>
                    <br>
                    <span class="jive-description">
                        Protobuf is about a third the size of XML. Negotiation drops to XML if
                        any peer needs it.
                    </span>
                </td>
            </tr>
            <tr>
                <td nowrap><label for="egressRate">Outbound limit:</label></td>
                <td>
                    <input type="text" name="egressRate" id="egressRate" size="6"
                           value="<%= SAMessageProperties.EGRESS_MAX_PER_MINUTE.getValue() %>">
                    messages per minute, server-wide<br>
                    <span class="jive-description">
                        Excess is dropped, not queued.
                    </span>
                </td>
            </tr>
            <tr>
                <td nowrap><label for="grace">Contact grace period:</label></td>
                <td>
                    <input type="text" name="grace" id="grace" size="6"
                           value="<%= SAMessageProperties.CONTACT_STALE_GRACE_SECONDS.getValue() %>">
                    seconds<br>
                    <span class="jive-description">
                        Added to each beacon's expiry, so one lost packet does not drop a contact.
                    </span>
                </td>
            </tr>
        </table>
    </div>

    <br>
    <div class="jive-contentBoxHeader">Mesh operators in XMPP</div>
    <div class="jive-contentBox">
        <%
            String meshDomain = SAMessageProperties.MESH_SUBDOMAIN.getValue() + "."
                + XMPPServer.getInstance().getServerInfo().getXMPPDomain();
            MeshContactFeed feed = manager.getContactFeed();
        %>
        <p><span class="jive-description">
            Every operator heard on the mesh gets an XMPP address without an Openfire account:
            BLAZER is <em>blazer@<%= StringUtils.escapeHTMLTags(meshDomain) %></em>. Users can write
            to that address when <em>One-to-one chat</em> is on, whether or not the operators are
            put in contact lists.
        </span></p>
        <table cellpadding="3" cellspacing="0" border="0" width="100%">
            <tr>
                <td nowrap><label for="meshNicknameSuffix">Add after callsign:</label></td>
                <td>
                    <input type="text" name="meshNicknameSuffix" id="meshNicknameSuffix" size="16"
                           value="<%= StringUtils.escapeForXML(SAMessageProperties.MESH_NICKNAME_SUFFIX.getValue()) %>">
                    <br>
                    <span class="jive-description">
                        Operators are named by their callsign wherever Openfire shows them. This is
                        added after it, so BLAZER shows as <em>BLAZER-mesh</em>. Empty for the
                        callsign alone. The address does not change.
                    </span>
                </td>
            </tr>
            <tr>
                <td width="1%" nowrap>
                    <input type="checkbox" name="contactFeed" id="contactFeed"
                           <%= SAMessageProperties.CONTACT_FEED.getValue() ? "checked" : "" %>>
                </td>
                <td>
                    <label for="contactFeed"><b>Let TAK clients look up mesh operators</b></label><br>
                    <span class="jive-description">
                        Clients such as TAKconvo can ask <em><%= StringUtils.escapeHTMLTags(meshDomain) %></em>
                        for every operator's CoT UID, callsign and address, and be told as operators
                        come, go and change callsign. TAKconvo uses it to add the XMPP address to the
                        ATAK contacts it sees through a TAK Server. Nothing is put in contact lists.
                        <% if (feed != null) { %>
                            <b><%= feed.subscriberCount() %></b> client(s) following changes;
                            <%= feed.pushCount() %> change(s) sent.
                        <% } %>
                    </span>
                </td>
            </tr>
            <tr>
                <td nowrap><label for="contactFeedVisibleTo">Who can look them up:</label></td>
                <td>
                    <input type="text" name="contactFeedVisibleTo" id="contactFeedVisibleTo" size="40"
                           value="<%= StringUtils.escapeForXML(SAMessageProperties.CONTACT_FEED_VISIBLE_TO.getValue()) %>">
                    <br>
                    <span class="jive-description">
                        Groups whose members may look them up, comma-separated; empty means every
                        user of this server. Users of other servers never can.
                    </span>
                </td>
            </tr>
        </table>
    </div>

    <div class="jive-contentBoxHeader">Contact lists</div>
    <div class="jive-contentBox">
        <%
            String rosterProblem = MeshRosterGroup.unavailableReason();
            int sharedCount = manager.getRosterGroup().size();
        %>
        <% if (rosterProblem != null) { %>
        <p><span class="jive-description"><%= StringUtils.escapeHTMLTags(rosterProblem) %></span></p>
        <% } %>
        <table cellpadding="3" cellspacing="0" border="0" width="100%">
            <tr>
                <td width="1%" nowrap>
                    <input type="checkbox" name="rosterSharing" id="rosterSharing"
                           <%= SAMessageProperties.ROSTER_SHARING.getValue() ? "checked" : "" %>>
                </td>
                <td>
                    <label for="rosterSharing"><b>Show mesh operators in users' contact lists</b></label><br>
                    <span class="jive-description">
                        Operators appear in contact lists as they come and go. Nothing is written
                        to LDAP. Off, they stay reachable at their address all the same.
                        <% if (sharedCount >= 0) { %>
                            Sharing <b><%= sharedCount %></b> contact(s).
                        <% } %>
                    </span>
                </td>
            </tr>
            <tr>
                <td nowrap><label for="rosterGroup">Group:</label></td>
                <td>
                    <input type="text" name="rosterGroup" id="rosterGroup" size="30"
                           value="<%= StringUtils.escapeForXML(SAMessageProperties.ROSTER_GROUP.getValue()) %>">
                    <br>
                    <span class="jive-description">
                        Created on demand and owned by this plugin. Its membership is rewritten
                        to match the mesh, so do not put anything else in it.
                    </span>
                </td>
            </tr>
            <tr>
                <td nowrap><label for="rosterVisibleTo">Visible to:</label></td>
                <td>
                    <input type="text" name="rosterVisibleTo" id="rosterVisibleTo" size="40"
                           value="<%= StringUtils.escapeForXML(SAMessageProperties.ROSTER_VISIBLE_TO.getValue()) %>">
                    <br>
                    <span class="jive-description">
                        Groups whose members see the operators, comma-separated; empty means
                        everybody. LDAP group names go here and are never modified.
                    </span>
                </td>
            </tr>
        </table>
    </div>

    <div class="jive-contentBoxHeader">Operators off the air</div>
    <div class="jive-contentBox">
        <table cellpadding="3" cellspacing="0" border="0" width="100%">
            <tr>
                <td width="1%" nowrap>
                    <input type="checkbox" name="keepOffline" id="keepOffline"
                           <%= SAMessageProperties.KEEP_OFFLINE_CONTACTS.getValue() ? "checked" : "" %>>
                </td>
                <td>
                    <label for="keepOffline"><b>Keep operators in contact lists while they are off the air</b></label><br>
                    <span class="jive-description">
                        A radio dropout or a closed ATAK no longer takes an operator away: they stay
                        in contact lists as unavailable, and one-to-one messages to them wait until
                        their beacon is heard again. Remembered in Openfire's database across
                        restarts. Off, operators leave as soon as they go off the air.
                    </span>
                </td>
            </tr>
            <tr>
                <td width="1%" nowrap>&nbsp;</td>
                <td>
                    <label for="retentionDays">Forget an operator after</label>
                    <input type="text" name="retentionDays" id="retentionDays" size="5"
                           value="<%= SAMessageProperties.CONTACT_RETENTION_DAYS.getValue() %>"> days off the air
                    <span class="jive-description">(0 = never; forget them by hand above)</span>
                </td>
            </tr>
            <tr>
                <td width="1%" nowrap>&nbsp;</td>
                <td>
                    <label for="holdHours">Return a waiting message to its sender after</label>
                    <input type="text" name="holdHours" id="holdHours" size="5"
                           value="<%= SAMessageProperties.HOLD_MESSAGES_HOURS.getValue() %>"> hours
                    <span class="jive-description">(0 = for as long as the operator is remembered)</span>
                </td>
            </tr>
            <tr><td colspan="2">&nbsp;</td></tr>
            <tr>
                <td width="1%" nowrap>
                    <input type="checkbox" name="search" id="search"
                           <%= SAMessageProperties.SEARCH.getValue() ? "checked" : "" %>>
                </td>
                <td>
                    <label for="search"><b>Let users search the mesh operators</b></label><br>
                    <span class="jive-description">
                        The mesh service also becomes a user directory (XEP-0055), so a client's
                        user search finds operators by callsign or team, on the air or not. Only
                        this server's users the contact list is shared with can search it.
                    </span>
                </td>
            </tr>
        </table>
    </div>

    <br>
    <div class="jive-contentBoxHeader">One-to-one chat</div>
    <div class="jive-contentBox">
        <table cellpadding="3" cellspacing="0" border="0" width="100%">
            <tr>
                <td width="1%" nowrap>
                    <input type="checkbox" name="directMessages" id="directMessages"
                           <%= SAMessageProperties.DIRECT_MESSAGES.getValue() ? "checked" : "" %>>
                </td>
                <td>
                    <label for="directMessages"><b>Allow one-to-one chat with mesh operators</b></label><br>
                    <span class="jive-description">
                        Private chat with an operator, carried as a directed GeoChat. Needs no room
                        binding.
                        <% if (manager.getDirectMessages() != null) {
                            var dmStats = manager.getDirectMessages().stats(); %>
                            Carried <%= dmStats.toMesh() %> to the mesh,
                            <%= dmStats.toXmpp() %> back.
                        <% } %>
                    </span>
                </td>
            </tr>
            <tr><td colspan="2">&nbsp;</td></tr>
            <tr>
                <td width="1%" nowrap>
                    <input type="checkbox" name="meshPresence" id="meshPresence"
                           <%= SAMessageProperties.MESH_PRESENCE.getValue() ? "checked" : "" %>>
                </td>
                <td>
                    <label for="meshPresence"><b>Announce chatting users on the mesh</b></label><br>
                    <span class="jive-description">
                        Required for operators to reply: ATAK will not open a conversation with a
                        user it has never seen beacon. Announced only while a conversation is live.
                        They appear on operators' maps, so give them their own team below and hide
                        it in ATAK's overlay manager.
                        <%
                            var beaconStats = manager.contactBeaconStats();
                            var unicastStats = manager.unicastStats();
                        %>
                        Announcing <%= beaconStats.announced() %> user(s)<% if (beaconStats.inRooms() > 0) { %>,
                        <%= beaconStats.inRooms() %> of them for being in a bridged room<% } %>.
                        <% if (unicastStats.running()) { %>
                            Replies accepted on <%= unicastStats.endpoint() %>
                            (<%= unicastStats.received() %> received).
                        <% } else if (SAMessageProperties.MESH_PRESENCE.getValue()) { %>
                            <b>Replies cannot be delivered: the listener is not running.</b>
                        <% } %>
                    </span>
                </td>
            </tr>
            <tr>
                <td width="1%" nowrap>&nbsp;</td>
                <td>
                    <label for="meshTeam">Team:</label>
                    <input type="text" name="meshTeam" id="meshTeam" size="16"
                           value="<%= StringUtils.escapeForXML(SAMessageProperties.MESH_TEAM.getValue()) %>">
                    <span class="jive-description">
                        White, Yellow, Orange, Magenta, Red, Maroon, Purple, Dark Blue, Blue, Cyan,
                        Teal, Green, Dark Green or Brown. Pick one no operator uses.
                    </span>
                </td>
            </tr>
        </table>
    </div>

    <br>
    <div class="jive-contentBoxHeader">Delivery</div>
    <div class="jive-contentBox">
        <%
            var retry = manager.retryStats();
            var reads = manager.readStats();
        %>
        <table cellpadding="3" cellspacing="0" border="0" width="100%">
            <tr>
                <td width="1%" nowrap>
                    <input type="checkbox" name="receipts" id="receipts"
                           <%= SAMessageProperties.RECEIPTS.getValue() ? "checked" : "" %>>
                </td>
                <td>
                    <label for="receipts"><b>Bridge delivered and read receipts</b></label><br>
                    <span class="jive-description">
                        Operators' receipts reach the XMPP sender as delivery receipts and read
                        markers. An operator's one-to-one message is acknowledged to them only once
                        the user's client confirms it received, then displayed, it.
                        Sent <%= reads.deliveredSent() %> delivered and <%= reads.readSent() %> read
                        receipt(s); <%= reads.awaitingRead() %> message(s) not yet read by their
                        XMPP recipient.
                    </span>
                </td>
            </tr>
            <tr><td colspan="2">&nbsp;</td></tr>
            <tr>
                <td width="1%" nowrap>
                    <input type="checkbox" name="retryUntilRead" id="retryUntilRead"
                           <%= SAMessageProperties.RETRY_UNTIL_READ.getValue() ? "checked" : "" %>>
                </td>
                <td>
                    <label for="retryUntilRead"><b>Retransmit one-to-one messages until the operator reads them</b></label><br>
                    <span class="jive-description">
                        The same message is sent again, at a doubling interval, until a read receipt
                        arrives or the window below runs out. Retransmits give way to the outbound limit.
                        <%= retry.pending() %> awaiting a receipt; <%= retry.retransmits() %>
                        retransmit(s), <%= retry.read() %> read, <%= retry.gaveUp() %> given up.
                    </span>
                </td>
            </tr>
            <tr>
                <td width="1%" nowrap>&nbsp;</td>
                <td>
                    <label for="retryInterval">First retransmit after</label>
                    <input type="text" name="retryInterval" id="retryInterval" size="5"
                           value="<%= SAMessageProperties.RETRY_INTERVAL_SECONDS.getValue() %>"> seconds;
                    <label for="retryWindow">give up after</label>
                    <input type="text" name="retryWindow" id="retryWindow" size="6"
                           value="<%= SAMessageProperties.RETRY_WINDOW_SECONDS.getValue() %>"> seconds
                </td>
            </tr>
        </table>
    </div>

    <br>
    <input type="submit" value="Save settings">
</form>

<script>
    // Refreshes the read-only sections every 5 seconds without touching the settings form, so an
    // edit in progress is never lost. Each response mints a new CSRF token, which every form takes.
    (function () {
        var live = document.getElementById('samessage-live');
        if (!live || !window.fetch || !window.DOMParser) return;
        function refresh() {
            if (document.hidden) return;
            fetch('samessage-settings.jsp', {credentials: 'same-origin', cache: 'no-store'})
                .then(function (response) { return response.ok ? response.text() : null; })
                .then(function (html) {
                    if (!html) return;
                    var page = new DOMParser().parseFromString(html, 'text/html');
                    var fresh = page.getElementById('samessage-live');
                    if (!fresh) return; // signed out, or the bridge stopped: leave the page as it is
                    var open = [];
                    live.querySelectorAll('details[open][data-key]').forEach(function (d) {
                        open.push(d.getAttribute('data-key'));
                    });
                    live.innerHTML = fresh.innerHTML;
                    live.querySelectorAll('details[data-key]').forEach(function (d) {
                        if (open.indexOf(d.getAttribute('data-key')) >= 0) d.open = true;
                    });
                    var token = page.querySelector('input[name="csrf"]');
                    if (token) {
                        document.querySelectorAll('input[name="csrf"]').forEach(function (input) {
                            input.value = token.value;
                        });
                    }
                })
                .catch(function () { /* the next tick tries again */ });
        }
        setInterval(refresh, 5000);
    })();
</script>

<% } %>

</body>
</html>
