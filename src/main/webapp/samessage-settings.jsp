<%-- Server-wide bridge settings and live status. --%>
<%@ page contentType="text/html;charset=UTF-8" %>
<%@ page import="com.igniterealtime.openfire.plugin.samessage.RoomBinding" %>
<%@ page import="com.igniterealtime.openfire.plugin.samessage.SAMessageFileConfig" %>
<%@ page import="com.igniterealtime.openfire.plugin.samessage.SAMessageProperties" %>
<%@ page import="com.igniterealtime.openfire.plugin.samessage.bridge.GeoChatEgress" %>
<%@ page import="com.igniterealtime.openfire.plugin.samessage.bridge.GeoChatIngress" %>
<%@ page import="com.igniterealtime.openfire.plugin.samessage.bridge.MeshRosterGroup" %>
<%@ page import="com.igniterealtime.openfire.plugin.samessage.mesh.KnownContact" %>
<%@ page import="com.igniterealtime.openfire.plugin.samessage.mesh.KnownContacts" %>
<%@ page import="com.igniterealtime.openfire.plugin.samessage.mesh.MeshContact" %>
<%@ page import="com.igniterealtime.openfire.plugin.samessage.net.MulticastTransport" %>
<%@ page import="org.jivesoftware.util.JiveGlobals" %>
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
    boolean reload = ParamUtils.getBooleanParameter(request, "reload");
    boolean forget = ParamUtils.getBooleanParameter(request, "forget");
    boolean forgetAll = ParamUtils.getBooleanParameter(request, "forgetAll");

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
            setText(request, "protocol", SAMessageProperties.PROTOCOL_VERSION);
            setNumber(request, "egressRate", SAMessageProperties.EGRESS_MAX_PER_MINUTE);
            setNumber(request, "grace", SAMessageProperties.CONTACT_STALE_GRACE_SECONDS);
            setFlag(request, "rosterSharing", SAMessageProperties.ROSTER_SHARING);
            setText(request, "rosterGroup", SAMessageProperties.ROSTER_GROUP);
            setText(request, "rosterVisibleTo", SAMessageProperties.ROSTER_VISIBLE_TO);
            setFlag(request, "directMessages", SAMessageProperties.DIRECT_MESSAGES);
            setFlag(request, "meshPresence", SAMessageProperties.MESH_PRESENCE);
            setFlag(request, "meshPresenceRooms", SAMessageProperties.MESH_PRESENCE_ROOMS);
            setFlag(request, "receipts", SAMessageProperties.RECEIPTS);
            setFlag(request, "retryUntilRead", SAMessageProperties.RETRY_UNTIL_READ);
            setFlag(request, "retryRooms", SAMessageProperties.RETRY_ROOM_MESSAGES);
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
    } else if (reload && manager != null) {
        try {
            SAMessageFileConfig.IngestResult r = manager.reloadConfigFile();
            if (!r.blockPresent()) {
                successMessage = "There is no <samessage> block in "
                    + manager.getFileConfig().configFile() + ", so nothing was applied.";
            } else if (r.changes() == 0) {
                successMessage = "The configuration file was read. It already agrees with this "
                    + "server, so nothing changed.";
            } else {
                successMessage = "Applied from the configuration file: " + r.settingsUpdated()
                    + " setting(s), " + r.roomsAdded() + " room(s) added, " + r.roomsUpdated()
                    + " room(s) updated" + (r.rulesUpdated() > 0 ? ", creation rules replaced" : "")
                    + ".";
            }
        } catch (RuntimeException e) {
            errorMessage = failure("read the configuration file", e);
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
    SAMessageFileConfig fileConfig = manager.getFileConfig();
    SAMessageFileConfig.IngestResult ingest = fileConfig.lastResult();
    Long readAt = fileConfig.lastLoadedAtMillis();
%>
<br>
<div class="jive-contentBoxHeader">Configuration file</div>
<div class="jive-contentBox">
    <p>
        Everything here can also be declared in a <tt>&lt;samessage&gt;</tt> block in
        <tt><%= StringUtils.escapeHTMLTags(fileConfig.configFile().toString()) %></tt>, so a server
        can arrive already configured. Read at start-up and on the button below; settings it does
        not mention are left alone.
    </p>
    <table cellpadding="3" cellspacing="0" border="0" width="100%">
        <tr>
            <td width="20%" nowrap><b>Last read</b></td>
            <td>
                <%= readAt == null ? "Never" : StringUtils.escapeHTMLTags(JiveGlobals.formatDateTime(new Date(readAt))) %>
                <% if (readAt != null && !ingest.blockPresent()) { %>
                    <span class="jive-description">&nbsp;&mdash; no <tt>&lt;samessage&gt;</tt> block found</span>
                <% } %>
            </td>
        </tr>
        <% if (ingest.blockPresent()) { %>
        <tr>
            <td nowrap><b>Applied</b></td>
            <td>
                <%= ingest.settingsUpdated() %> setting(s),
                <%= ingest.roomsAdded() %> room(s) added,
                <%= ingest.roomsUpdated() %> room(s) updated<%= ingest.rulesUpdated() > 0
                    ? ", creation rules replaced" : "" %>
                <% if (ingest.changes() == 0) { %>
                    <span class="jive-description">&nbsp;&mdash; the file already agreed with this server</span>
                <% } %>
            </td>
        </tr>
        <% } %>
        <% if (!ingest.warnings().isEmpty()) { %>
        <tr>
            <td nowrap valign="top"><b>Not applied</b></td>
            <td>
                <ul style="margin:0; padding-left:1.2em">
                    <% for (String warning : ingest.warnings()) { %>
                    <li><span style="color:#a00"><%= StringUtils.escapeHTMLTags(warning) %></span></li>
                    <% } %>
                </ul>
            </td>
        </tr>
        <% } %>
    </table>
    <br>
    <form action="samessage-settings.jsp" method="post">
        <input type="hidden" name="csrf" value="<%= csrf == null ? "" : csrf %>">
        <input type="hidden" name="reload" value="true">
        <input type="submit" value="Read the configuration file">
    </form>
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
            <th nowrap>Status</th><th nowrap>Held</th><th>&nbsp;</th></tr>
        </thead>
        <tbody>
        <% for (MeshContact contact : manager.getContacts().all()) { %>
        <tr>
            <td><%= StringUtils.escapeHTMLTags(contact.displayName()) %></td>
            <td><%= contact.team == null ? "&mdash;" : StringUtils.escapeHTMLTags(contact.team) %></td>
            <td><%= contact.role == null ? "&mdash;" : StringUtils.escapeHTMLTags(contact.role) %></td>
            <td><span class="jive-description"><%= StringUtils.escapeHTMLTags(contact.uid) %></span></td>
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
                        Everything they send is dropped: contacts, chat, receipts. Use it for a TAK Server
                        relaying its users onto the mesh. Contacts already heard from them are removed on save.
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
                        to LDAP.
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
            <tr>
                <td nowrap><label for="meshNicknameSuffix">Add after callsign:</label></td>
                <td>
                    <input type="text" name="meshNicknameSuffix" id="meshNicknameSuffix" size="16"
                           value="<%= StringUtils.escapeForXML(SAMessageProperties.MESH_NICKNAME_SUFFIX.getValue()) %>">
                    <br>
                    <span class="jive-description">
                        Operators are named by their callsign in contact lists and user cards.
                        This is added after it, so BLAZER shows as <em>BLAZER-mesh</em>. Empty for
                        the callsign alone.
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
                    <input type="checkbox" name="meshPresenceRooms" id="meshPresenceRooms"
                           <%= SAMessageProperties.MESH_PRESENCE_ROOMS.getValue() ? "checked" : "" %>>
                    <label for="meshPresenceRooms">Also announce users while they are in a bridged room</label><br>
                    <span class="jive-description">
                        Operators see who is in the room before anyone speaks, and can open a private
                        chat with them. Only this server's users, only in rooms that relay onto the
                        mesh, and withdrawn as soon as they leave.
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
                    <input type="checkbox" name="retryRooms" id="retryRooms"
                           <%= SAMessageProperties.RETRY_ROOM_MESSAGES.getValue() ? "checked" : "" %>>
                    <label for="retryRooms">Room messages too, until anyone reads them</label><br>
                    <span class="jive-description">
                        Off by default: GeoChat clients are not known to send receipts for team or
                        All Chat Rooms messages, so each would be retransmitted for the whole window.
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

<% } %>

</body>
</html>
