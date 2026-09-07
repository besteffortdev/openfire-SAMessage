<%--
    Server-wide bridge settings and live status.
--%>
<%@ page contentType="text/html;charset=UTF-8" %>
<%@ page import="com.igniterealtime.openfire.plugin.samessage.RoomBinding" %>
<%@ page import="com.igniterealtime.openfire.plugin.samessage.SAMessageFileConfig" %>
<%@ page import="com.igniterealtime.openfire.plugin.samessage.SAMessageManager" %>
<%@ page import="com.igniterealtime.openfire.plugin.samessage.SAMessagePlugin" %>
<%@ page import="com.igniterealtime.openfire.plugin.samessage.SAMessageProperties" %>
<%@ page import="com.igniterealtime.openfire.plugin.samessage.bridge.GeoChatEgress" %>
<%@ page import="com.igniterealtime.openfire.plugin.samessage.bridge.GeoChatIngress" %>
<%@ page import="com.igniterealtime.openfire.plugin.samessage.mesh.MeshContact" %>
<%@ page import="com.igniterealtime.openfire.plugin.samessage.net.MulticastTransport" %>
<%@ page import="org.jivesoftware.util.JiveGlobals" %>
<%@ page import="org.jivesoftware.util.ParamUtils" %>
<%@ page import="org.jivesoftware.util.StringUtils" %>
<%@ page import="java.net.URLEncoder" %>
<%@ page import="java.nio.charset.StandardCharsets" %>
<%@ page import="java.util.Date" %>
<%@ page import="java.util.Map" %>
<jsp:useBean id="webManager" class="org.jivesoftware.util.WebManager"/>
<% webManager.init(request, response, session, application, out); %>
<%
    SAMessagePlugin plugin = SAMessagePlugin.getInstance();
    SAMessageManager manager = plugin == null ? null : plugin.getManager();

    boolean save = ParamUtils.getBooleanParameter(request, "save");
    boolean reload = ParamUtils.getBooleanParameter(request, "reload");

    // Do NOT re-validate the CSRF token here. PluginServlet has already compared the submitted
    // parameter against the copy in the HTTP session and redirected away if it did not match; it
    // then calls setCSRF(), which mints a BRAND NEW token and puts that in this request attribute
    // for the form below. So this value is never the one the browser just submitted, and comparing
    // the two rejected every single save with a bogus "session has expired". The token is
    // write-only to this page: render it into the form, never test it.
    String csrf = (String) request.getAttribute("csrf");
    String errorMessage = null;
    String successMessage = null;

    if (save && manager != null) {
        try {
            SAMessageProperties.ENABLED.setValue(ParamUtils.getBooleanParameter(request, "enabled"));
            SAMessageProperties.INTERFACE.setValue(
                ParamUtils.getStringParameter(request, "iface", "").strip());
            SAMessageProperties.SA_GROUP.setValue(
                ParamUtils.getStringParameter(request, "saGroup", "239.2.3.1").strip());
            SAMessageProperties.SA_PORT.setValue(ParamUtils.getIntParameter(request, "saPort", 6969));
            SAMessageProperties.CHAT_GROUP.setValue(
                ParamUtils.getStringParameter(request, "chatGroup", "224.10.10.1").strip());
            SAMessageProperties.CHAT_PORT.setValue(ParamUtils.getIntParameter(request, "chatPort", 17012));
            // Fall back to the property's own default rather than a literal, so the TTL declared
            // in SAMessageProperties stays the single source of truth. A hardcoded copy here
            // silently becomes the effective value whenever the field is blank or unparseable.
            SAMessageProperties.TTL.setValue(
                ParamUtils.getIntParameter(request, "ttl", SAMessageProperties.TTL.getDefaultValue()));
            SAMessageProperties.LOOPBACK.setValue(ParamUtils.getBooleanParameter(request, "loopback"));
            SAMessageProperties.PROTOCOL_VERSION.setValue(
                ParamUtils.getStringParameter(request, "protocol", "auto"));
            SAMessageProperties.EGRESS_MAX_PER_MINUTE.setValue(
                ParamUtils.getIntParameter(request, "egressRate", 60));
            SAMessageProperties.CONTACT_STALE_GRACE_SECONDS.setValue(
                ParamUtils.getIntParameter(request, "grace", 60));
            SAMessageProperties.ROSTER_SHARING.setValue(
                ParamUtils.getBooleanParameter(request, "rosterSharing"));
            SAMessageProperties.ROSTER_GROUP.setValue(
                ParamUtils.getStringParameter(request, "rosterGroup",
                    SAMessageProperties.ROSTER_GROUP.getDefaultValue()).strip());
            SAMessageProperties.ROSTER_VISIBLE_TO.setValue(
                ParamUtils.getStringParameter(request, "rosterVisibleTo", "").strip());
            SAMessageProperties.DIRECT_MESSAGES.setValue(
                ParamUtils.getBooleanParameter(request, "directMessages"));
            SAMessageProperties.MESH_PRESENCE.setValue(
                ParamUtils.getBooleanParameter(request, "meshPresence"));
            SAMessageProperties.MESH_TEAM.setValue(
                ParamUtils.getStringParameter(request, "meshTeam",
                    SAMessageProperties.MESH_TEAM.getDefaultValue()).strip());
            SAMessageProperties.CALLSIGN_FROM_NICKNAME.setValue(
                ParamUtils.getBooleanParameter(request, "callsignFromNickname"));
            // Not stripped: a suffix is appended verbatim, and " (mesh)" leading with a space is a
            // reasonable thing to want. Trailing whitespace is trimmed off the callsign anyway.
            SAMessageProperties.CALLSIGN_SUFFIX.setValue(
                ParamUtils.getStringParameter(request, "callsignSuffix", ""));

            // Rejoins the groups with the new settings, so an interface or address change takes
            // effect without reloading the plugin.
            manager.reconfigure();

            successMessage = manager.isTransportRunning()
                ? "Settings saved. The bridge is listening on the mesh."
                : SAMessageProperties.ENABLED.getValue()
                    ? "Settings saved, but the bridge could not start: " + manager.lastStartError()
                    : "Settings saved. The bridge is switched off.";
        } catch (Exception e) {
            errorMessage = "Could not apply settings: " + StringUtils.escapeHTMLTags(e.getMessage());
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
        } catch (Exception e) {
            errorMessage = "Could not read the configuration file: "
                + StringUtils.escapeHTMLTags(e.getMessage());
        }
    }
%>
<html>
<head>
    <title>ATAK Bridge Settings</title>
    <meta name="pageID" content="samessage-settings"/>
</head>
<body>

<% if (errorMessage != null) { %>
<div class="jive-error">
    <table cellpadding="0" cellspacing="0" border="0">
        <tr><td class="jive-icon-label"><%= errorMessage %></td></tr>
    </table>
</div><br>
<% } %>
<% if (successMessage != null) { %>
<div class="jive-success">
    <table cellpadding="0" cellspacing="0" border="0">
        <tr><td class="jive-icon-label"><%= StringUtils.escapeHTMLTags(successMessage) %></td></tr>
    </table>
</div><br>
<% } %>

<% if (manager == null) { %>
<p>The SA Message plugin is not running.</p>
<% } else { %>

<p>
    Bridges ATAK/WinTAK GeoChat on a radio mesh into group chat rooms. Bind a room to an ATAK
    conversation from that room's <b>ATAK Bridge</b> page.
</p>

<%-- ── status ────────────────────────────────────────────────────────────── --%>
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
        // Not named 'in'/'out': 'out' is the JSP implicit JspWriter, and shadowing it
        // is a compile error rather than a warning.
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

<%-- ── openfire.xml <samessage> block ────────────────────────────────────── --%>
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

<%-- ── mesh contacts ─────────────────────────────────────────────────────── --%>
<% if (manager.getContacts().size() > 0) { %>
<br>
<div class="jive-contentBoxHeader">Contacts on the mesh</div>
<div class="jive-contentBox">
    <table class="jive-table" cellpadding="3" cellspacing="0" border="0" width="100%">
        <thead>
        <tr><th nowrap>Callsign</th><th nowrap>Team</th><th nowrap>Role</th><th nowrap>UID</th><th nowrap>Position</th></tr>
        </thead>
        <tbody>
        <% for (MeshContact contact : manager.getContacts().all()) { %>
        <tr>
            <td><%= StringUtils.escapeHTMLTags(contact.displayName()) %></td>
            <td><%= contact.team == null ? "&mdash;" : StringUtils.escapeHTMLTags(contact.team) %></td>
            <td><%= contact.role == null ? "&mdash;" : StringUtils.escapeHTMLTags(contact.role) %></td>
            <td><span class="jive-description"><%= StringUtils.escapeHTMLTags(contact.uid) %></span></td>
            <td><span class="jive-description"><%= String.format("%.5f, %.5f", contact.lat, contact.lon) %></span></td>
        </tr>
        <% } %>
        </tbody>
    </table>
</div>
<% } %>

<%-- ── bound rooms ───────────────────────────────────────────────────────── --%>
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

<%-- ── settings ──────────────────────────────────────────────────────────── --%>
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
    <div class="jive-contentBoxHeader">Contact lists and direct messages</div>
    <div class="jive-contentBox">
        <%
            String rosterProblem = com.igniterealtime.openfire.plugin.samessage.bridge.MeshRosterGroup
                .unavailableReason();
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
                        Operators on the air appear in contact lists, online or offline as they
                        come and go. Nothing is written to LDAP.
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
            <tr><td colspan="2">&nbsp;</td></tr>
            <tr>
                <td width="1%" nowrap>
                    <input type="checkbox" name="directMessages" id="directMessages"
                           <%= SAMessageProperties.DIRECT_MESSAGES.getValue() ? "checked" : "" %>>
                </td>
                <td>
                    <label for="directMessages"><b>Allow one-to-one chat with mesh operators</b></label><br>
                    <span class="jive-description">
                        Private chat with an operator, carried as a directed GeoChat. Needs no
                        room binding, so every user gets a route onto the radio.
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
                        Required for operators to reply. ATAK will not open a private conversation
                        with a user it has never seen beacon, so users are announced as ATAK
                        contacts while a conversation is live and dropped when it goes quiet.
                        They appear on operators' maps &mdash; on a mesh a contact and a map marker
                        are the same object &mdash; so put them on their own team below and hide
                        that team in ATAK's overlay manager.
                        <%
                            var beaconStats = manager.contactBeaconStats();
                            var unicastStats = manager.unicastStats();
                        %>
                        Announcing <%= beaconStats.announced() %> user(s).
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
                        One of ATAK's teams: White, Yellow, Orange, Magenta, Red, Maroon, Purple,
                        Dark Blue, Blue, Cyan, Teal, Green, Dark Green, Brown. Pick one no operator
                        uses, so hiding it hides only these contacts.
                    </span>
                </td>
            </tr>
            <tr>
                <td width="1%" nowrap>
                    <input type="checkbox" name="callsignFromNickname" id="callsignFromNickname"
                           <%= SAMessageProperties.CALLSIGN_FROM_NICKNAME.getValue() ? "checked" : "" %>>
                </td>
                <td>
                    <label for="callsignFromNickname">Use profile names as callsigns</label>
                    <span class="jive-description">
                        Operators see "Simon Gagnon" rather than "demo-user". Users with no profile
                        name keep their account name. Affects only what is displayed &mdash; ATAK
                        matches contacts by ID, so conversations in progress are unaffected.
                    </span>
                </td>
            </tr>
            <tr>
                <td width="1%" nowrap>&nbsp;</td>
                <td>
                    <label for="callsignSuffix">Add after every callsign:</label>
                    <input type="text" name="callsignSuffix" id="callsignSuffix" size="16"
                           value="<%= StringUtils.escapeForXML(SAMessageProperties.CALLSIGN_SUFFIX.getValue()) %>">
                    <span class="jive-description">
                        Applied in rooms and private chat alike, so one person has one name on the
                        air. "-mesh" shows Simon Gagnon as <em>Simon Gagnon-mesh</em>, which is how
                        an operator tells someone at a keyboard from a radio in the field. Leave
                        empty to add nothing.
                    </span>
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
