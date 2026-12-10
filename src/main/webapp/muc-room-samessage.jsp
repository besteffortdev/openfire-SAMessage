<%--
    Per-room ATAK bridge settings, shown in the room's own settings sidebar. The extraParams meta
    tag below is how Openfire keeps every room sub-page pointed at the same room.
--%>
<%@ page contentType="text/html;charset=UTF-8" %>
<%@ page import="com.igniterealtime.openfire.plugin.samessage.RoomBinding" %>
<%@ page import="com.igniterealtime.openfire.plugin.samessage.cot.GeoChatMessage" %>
<%@ page import="com.igniterealtime.openfire.plugin.samessage.mesh.MeshContact" %>
<%@ page import="org.xmpp.packet.JID" %>
<%@ page import="java.net.URLEncoder" %>
<%@ page import="java.nio.charset.StandardCharsets" %>
<%@ page import="java.util.TreeSet" %>
<%@ include file="samessage-page.jspf" %>
<%
    String roomJidParam = ParamUtils.getParameter(request, "roomJID");
    boolean save = ParamUtils.getBooleanParameter(request, "save");
    boolean unbind = ParamUtils.getBooleanParameter(request, "unbind");

    JID roomJID = null;
    String roomJid = null;
    if (roomJidParam != null && !roomJidParam.isBlank()) {
        try {
            roomJID = new JID(roomJidParam);
            roomJid = roomJID.toBareJID();
        } catch (IllegalArgumentException notAJid) {
            errorMessage = "Not a valid room address: " + StringUtils.escapeHTMLTags(roomJidParam);
        }
    } else {
        errorMessage = "No room was selected.";
    }

    RoomBinding binding = null;
    if (manager != null && roomJid != null) {
        if (unbind) {
            try {
                manager.getPresenceBridge().withdrawAllFrom(roomJid);
                manager.getBindings().remove(roomJid);
                manager.syncRoomPresence();
                successMessage = "This room is no longer bridged to ATAK.";
            } catch (RuntimeException e) {
                errorMessage = failure("remove the bridge for this room", e);
            }
        } else if (save) {
            RoomBinding edited = new RoomBinding(roomJid);
            edited.enabled = ParamUtils.getBooleanParameter(request, "enabled");
            edited.chatroom = ParamUtils.getStringParameter(request, "chatroom", "").strip();
            edited.showMeshOccupants = ParamUtils.getBooleanParameter(request, "occupants");
            edited.egressMaxPerMinute = ParamUtils.getIntParameter(request, "rate", 0);
            try {
                edited.direction = RoomBinding.Direction.valueOf(
                    ParamUtils.getStringParameter(request, "direction", RoomBinding.Direction.BOTH.name()));
            } catch (IllegalArgumentException unknown) {
                edited.direction = RoomBinding.Direction.BOTH;
            }

            if (edited.chatroom.isEmpty()) {
                errorMessage = "Choose an ATAK conversation for this room to follow.";
            } else {
                try {
                    manager.getBindings().save(edited);
                    // Reconciles both ways, so contacts that no longer belong leave as others join.
                    manager.getPresenceBridge().syncRoom(roomJid);
                    manager.syncRoomPresence();
                    successMessage = "Settings saved.";
                } catch (RuntimeException e) {
                    errorMessage = failure("save the bridge settings for this room", e);
                }
            }
        }
        binding = manager.getBindings().forRoom(roomJid);
    }

    if (binding == null && roomJid != null) {
        binding = new RoomBinding(roomJid);      // unbound room: show the defaults
    }

    String extraParams = roomJid == null ? ""
        : "roomJID=" + URLEncoder.encode(roomJid, StandardCharsets.UTF_8);

    // Offer the teams actually seen on the mesh, so an admin need not guess at capitalisation.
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

<%@ include file="samessage-messages.jspf" %>

<% if (manager == null) { %>
<p>The ATAK bridge is not running; the Openfire log says why.</p>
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
