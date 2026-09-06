<%--
    Per-room ATAK bridge settings.

    Registered as a sub-page of muc-room-summary, so it appears in the room settings sidebar next
    to Room Settings / Occupants / User Permissions. The roomJID it operates on is carried across
    those sidebar links by the extraParams meta tag below — that is the mechanism Openfire uses to
    keep every room sub-page pointed at the same room.
--%>
<%@ page contentType="text/html;charset=UTF-8" %>
<%@ page import="com.igniterealtime.openfire.plugin.samessage.RoomBinding" %>
<%@ page import="com.igniterealtime.openfire.plugin.samessage.SAMessageManager" %>
<%@ page import="com.igniterealtime.openfire.plugin.samessage.SAMessagePlugin" %>
<%@ page import="com.igniterealtime.openfire.plugin.samessage.cot.GeoChatMessage" %>
<%@ page import="com.igniterealtime.openfire.plugin.samessage.mesh.MeshContact" %>
<%@ page import="org.jivesoftware.util.ParamUtils" %>
<%@ page import="org.jivesoftware.util.StringUtils" %>
<%@ page import="org.xmpp.packet.JID" %>
<%@ page import="java.net.URLEncoder" %>
<%@ page import="java.nio.charset.StandardCharsets" %>
<%@ page import="java.util.TreeSet" %>
<jsp:useBean id="webManager" class="org.jivesoftware.util.WebManager"/>
<% webManager.init(request, response, session, application, out); %>
<%
    SAMessagePlugin plugin = SAMessagePlugin.getInstance();
    SAMessageManager manager = plugin == null ? null : plugin.getManager();

    String roomJidParam = ParamUtils.getParameter(request, "roomJID");
    boolean save = ParamUtils.getBooleanParameter(request, "save");
    boolean unbind = ParamUtils.getBooleanParameter(request, "unbind");

    String errorMessage = null;
    String successMessage = null;

    // CSRF: PluginServlet puts a per-request token in a request attribute and validates it on
    // every non-GET. A form without the hidden field below is silently rejected.
    String csrf = (String) request.getAttribute("csrf");

    JID roomJID = null;
    String roomJid = null;
    if (roomJidParam != null && !roomJidParam.isBlank()) {
        try {
            roomJID = new JID(roomJidParam);
            roomJid = roomJID.toBareJID();
        } catch (Exception e) {
            errorMessage = "Not a valid room address: " + StringUtils.escapeHTMLTags(roomJidParam);
        }
    } else {
        errorMessage = "No room was selected.";
    }

    RoomBinding binding = null;
    if (manager != null && roomJid != null) {
        if ((save || unbind) && (csrf == null || !csrf.equals(ParamUtils.getParameter(request, "csrf")))) {
            errorMessage = "Your session has expired. Please try again.";
            save = false;
            unbind = false;
        }

        if (unbind) {
            manager.getPresenceBridge().withdrawAllFrom(roomJid);
            manager.getBindings().remove(roomJid);
            successMessage = "This room is no longer bridged to ATAK.";
        } else if (save) {
            RoomBinding edited = new RoomBinding(roomJid);
            edited.enabled = ParamUtils.getBooleanParameter(request, "enabled");
            edited.chatroom = ParamUtils.getStringParameter(request, "chatroom", "").strip();
            edited.showMeshOccupants = ParamUtils.getBooleanParameter(request, "occupants");
            edited.egressMaxPerMinute = ParamUtils.getIntParameter(request, "rate", 0);
            try {
                edited.direction = RoomBinding.Direction.valueOf(
                    ParamUtils.getStringParameter(request, "direction", RoomBinding.Direction.BOTH.name()));
            } catch (IllegalArgumentException e) {
                edited.direction = RoomBinding.Direction.BOTH;
            }

            if (edited.chatroom.isEmpty()) {
                errorMessage = "Choose an ATAK conversation for this room to follow.";
            } else {
                RoomBinding previous = manager.getBindings().forRoom(roomJid);
                manager.getBindings().save(edited);
                // A changed conversation or a switch to hidden occupants leaves stale contacts in
                // the room roster; clear them and let the next beacon re-announce the right set.
                boolean rosterChanged = previous != null
                    && (!previous.chatroom.equalsIgnoreCase(edited.chatroom)
                        || previous.showMeshOccupants != edited.showMeshOccupants
                        || previous.enabled != edited.enabled);
                if (rosterChanged) manager.getPresenceBridge().withdrawAllFrom(roomJid);
                if (edited.enabled) manager.getPresenceBridge().sendRosterTo(roomJid);
                successMessage = "Settings saved.";
            }
        }
        binding = manager.getBindings().forRoom(roomJid);
    }

    if (binding == null && roomJid != null) {
        binding = new RoomBinding(roomJid);      // unbound room: show the defaults
    }

    String extraParams = roomJid == null ? ""
        : "roomJID=" + URLEncoder.encode(roomJid, StandardCharsets.UTF_8);

    // Offer the teams actually seen on the mesh, so an admin picks a real one rather than
    // guessing at capitalisation.
    TreeSet<String> knownTeams = new TreeSet<>();
    if (manager != null) {
        for (MeshContact contact : manager.getContacts().all()) {
            if (contact.team != null && !contact.team.isBlank()) knownTeams.add(contact.team.strip());
        }
    }
%>
<html>
<head>
    <title>ATAK Bridge</title>
    <meta name="subPageID" content="muc-room-samessage"/>
    <meta name="extraParams" content="<%= extraParams %>"/>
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
        <tr><td class="jive-icon-label"><%= successMessage %></td></tr>
    </table>
</div><br>
<% } %>

<% if (manager == null) { %>
<p>The SA Message plugin is not running.</p>
<% } else if (roomJid == null) { %>
<p>Open this page from a room in the <a href="muc-room-summary.jsp">room summary</a>.</p>
<% } else { %>

<p>
    Bridge <b><%= StringUtils.escapeHTMLTags(roomJid) %></b> to an ATAK conversation on the radio
    mesh. Messages posted here are transmitted as GeoChat, and GeoChat from the mesh appears here.
</p>

<% if (!manager.isTransportRunning()) { %>
<div class="jive-warning">
    <table cellpadding="0" cellspacing="0" border="0">
        <tr><td class="jive-icon-label">
            The bridge is not currently listening on the mesh, so these settings will have no
            effect yet. Check <a href="samessage-settings.jsp">ATAK Bridge Settings</a>.
        </td></tr>
    </table>
</div><br>
<% } %>

<form action="muc-room-samessage.jsp" method="post">
    <input type="hidden" name="csrf" value="<%= csrf == null ? "" : csrf %>">
    <input type="hidden" name="roomJID" value="<%= StringUtils.escapeForXML(roomJid) %>">
    <input type="hidden" name="save" value="true">

    <div class="jive-contentBoxHeader">Bridge this room</div>
    <div class="jive-contentBox">
        <table cellpadding="3" cellspacing="0" border="0" width="100%">
            <tr>
                <td width="1%" nowrap>
                    <input type="checkbox" name="enabled" id="enabled" <%= binding.enabled ? "checked" : "" %>>
                </td>
                <td><label for="enabled"><b>Bridge this room to ATAK</b></label></td>
            </tr>
            <tr>
                <td colspan="2">&nbsp;</td>
            </tr>
            <tr>
                <td nowrap><label for="chatroom">ATAK conversation:</label></td>
                <td>
                    <input type="text" name="chatroom" id="chatroom" size="40" list="atak-rooms"
                           value="<%= StringUtils.escapeForXML(binding.chatroom) %>">
                    <datalist id="atak-rooms">
                        <option value="<%= GeoChatMessage.ALL_CHAT_ROOMS %>">
                        <% for (String team : knownTeams) { %>
                        <option value="<%= StringUtils.escapeForXML(team) %>">
                        <% } %>
                    </datalist>
                    <br>
                    <span class="jive-description">
                        <b><%= GeoChatMessage.ALL_CHAT_ROOMS %></b> follows the broadcast everyone
                        on the mesh sees. A team name (Cyan, Red, ...) follows just that team's chat.
                        <% if (!knownTeams.isEmpty()) { %>
                        Teams currently on the mesh: <%= StringUtils.escapeHTMLTags(String.join(", ", knownTeams)) %>.
                        <% } %>
                    </span>
                </td>
            </tr>
            <tr>
                <td nowrap><label for="direction">Message flow:</label></td>
                <td>
                    <select name="direction" id="direction">
                        <option value="BOTH" <%= binding.direction == RoomBinding.Direction.BOTH ? "selected" : "" %>>
                            Both ways
                        </option>
                        <option value="MESH_TO_XMPP" <%= binding.direction == RoomBinding.Direction.MESH_TO_XMPP ? "selected" : "" %>>
                            Mesh to this room only (listening post)
                        </option>
                        <option value="XMPP_TO_MESH" <%= binding.direction == RoomBinding.Direction.XMPP_TO_MESH ? "selected" : "" %>>
                            This room to the mesh only (broadcast)
                        </option>
                    </select>
                </td>
            </tr>
            <tr>
                <td width="1%" nowrap>
                    <input type="checkbox" name="occupants" id="occupants" <%= binding.showMeshOccupants ? "checked" : "" %>>
                </td>
                <td>
                    <label for="occupants">Show mesh contacts in this room's occupant list</label><br>
                    <span class="jive-description">
                        Costs no radio bandwidth — presence is built from position beacons the
                        bridge already receives.
                    </span>
                </td>
            </tr>
            <tr>
                <td nowrap><label for="rate">Outbound limit:</label></td>
                <td>
                    <input type="text" name="rate" id="rate" size="6" value="<%= binding.egressMaxPerMinute %>">
                    messages per minute<br>
                    <span class="jive-description">
                        0 uses the server-wide limit. A radio link carries far less than this room
                        can produce, so excess messages are dropped rather than queued.
                    </span>
                </td>
            </tr>
        </table>
    </div>

    <input type="submit" value="Save settings">
</form>

<% if (manager.getBindings().forRoom(roomJid) != null) { %>
<br>
<form action="muc-room-samessage.jsp" method="post"
      onsubmit="return confirm('Stop bridging this room to ATAK?');">
    <input type="hidden" name="csrf" value="<%= csrf == null ? "" : csrf %>">
    <input type="hidden" name="roomJID" value="<%= StringUtils.escapeForXML(roomJid) %>">
    <input type="hidden" name="unbind" value="true">
    <input type="submit" value="Remove this bridge">
    <span class="jive-description">&nbsp;The room itself is not affected.</span>
</form>
<% } %>

<% } %>

</body>
</html>
