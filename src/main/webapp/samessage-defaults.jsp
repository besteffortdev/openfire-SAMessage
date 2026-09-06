<%--
    Rules that bridge a room automatically at creation time.

    This is how the plugin covers room *creation*: Openfire's "Create New Room" page is a core
    precompiled JSP that a plugin cannot add fields to, so instead an admin writes naming rules
    here once and matching rooms come up already bridged.
--%>
<%@ page contentType="text/html;charset=UTF-8" %>
<%@ page import="com.igniterealtime.openfire.plugin.samessage.RoomBinding" %>
<%@ page import="com.igniterealtime.openfire.plugin.samessage.RoomDefaults" %>
<%@ page import="com.igniterealtime.openfire.plugin.samessage.SAMessageManager" %>
<%@ page import="com.igniterealtime.openfire.plugin.samessage.SAMessagePlugin" %>
<%@ page import="org.jivesoftware.util.ParamUtils" %>
<%@ page import="org.jivesoftware.util.StringUtils" %>
<jsp:useBean id="webManager" class="org.jivesoftware.util.WebManager"/>
<% webManager.init(request, response, session, application, out); %>
<%
    SAMessagePlugin plugin = SAMessagePlugin.getInstance();
    SAMessageManager manager = plugin == null ? null : plugin.getManager();

    boolean save = ParamUtils.getBooleanParameter(request, "save");
    String csrf = (String) request.getAttribute("csrf");
    String errorMessage = null;
    String successMessage = null;

    if (save && (csrf == null || !csrf.equals(ParamUtils.getParameter(request, "csrf")))) {
        errorMessage = "Your session has expired. Please try again.";
        save = false;
    }

    RoomDefaults defaults = manager == null ? null : manager.getDefaults();

    if (save && defaults != null) {
        String rules = ParamUtils.getStringParameter(request, "rules", "");
        RoomBinding.Direction direction;
        try {
            direction = RoomBinding.Direction.valueOf(
                ParamUtils.getStringParameter(request, "direction", RoomBinding.Direction.BOTH.name()));
        } catch (IllegalArgumentException e) {
            direction = RoomBinding.Direction.BOTH;
        }
        defaults.setDefaults(direction, ParamUtils.getBooleanParameter(request, "occupants"));
        defaults.setRules(rules);
        successMessage = "Saved " + defaults.rules().size() + " rule(s). "
            + "These apply to rooms created from now on; existing rooms are unchanged.";
    }

    String currentRules = "";
    if (defaults != null) {
        StringBuilder sb = new StringBuilder();
        for (RoomDefaults.Rule rule : defaults.rules()) {
            sb.append(rule.pattern()).append('=').append(rule.chatroom()).append('\n');
        }
        currentRules = sb.toString();
    }
%>
<html>
<head>
    <title>ATAK Bridge Defaults</title>
    <meta name="pageID" content="samessage-defaults"/>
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
    Rooms whose name matches one of these rules are bridged to ATAK automatically the moment they
    are created — so a room created by convention needs no follow-up step. Existing rooms are
    unaffected; edit those from each room's <b>ATAK Bridge</b> page.
</p>

<form action="samessage-defaults.jsp" method="post">
    <input type="hidden" name="csrf" value="<%= csrf == null ? "" : csrf %>">
    <input type="hidden" name="save" value="true">

    <div class="jive-contentBoxHeader">Naming rules</div>
    <div class="jive-contentBox">
        <table cellpadding="3" cellspacing="0" border="0" width="100%">
            <tr>
                <td>
                    <label for="rules">One rule per line, as <b>room-name-pattern=ATAK conversation</b>.
                        <code>*</code> matches any run of characters. The first matching rule wins,
                        so list specific patterns above general ones.</label><br><br>
                    <textarea name="rules" id="rules" rows="8" cols="70"><%= StringUtils.escapeHTMLTags(currentRules) %></textarea>
                    <br>
                    <span class="jive-description">
                        For example:<br>
                        <code>cyan-*=Cyan</code><br>
                        <code>red-*=Red</code><br>
                        <code>mesh-*=All Chat Rooms</code>
                    </span>
                </td>
            </tr>
        </table>
    </div>

    <br>
    <div class="jive-contentBoxHeader">Settings applied to auto-bridged rooms</div>
    <div class="jive-contentBox">
        <table cellpadding="3" cellspacing="0" border="0" width="100%">
            <tr>
                <td width="20%" nowrap><label for="direction">Message flow:</label></td>
                <td>
                    <% RoomBinding.Direction current = defaults.defaultDirection(); %>
                    <select name="direction" id="direction">
                        <option value="BOTH" <%= current == RoomBinding.Direction.BOTH ? "selected" : "" %>>
                            Both ways
                        </option>
                        <option value="MESH_TO_XMPP" <%= current == RoomBinding.Direction.MESH_TO_XMPP ? "selected" : "" %>>
                            Mesh to the room only (listening post)
                        </option>
                        <option value="XMPP_TO_MESH" <%= current == RoomBinding.Direction.XMPP_TO_MESH ? "selected" : "" %>>
                            Room to the mesh only (broadcast)
                        </option>
                    </select>
                </td>
            </tr>
            <tr>
                <td width="1%" nowrap>
                    <input type="checkbox" name="occupants" id="occupants"
                           <%= defaults.defaultShowOccupants() ? "checked" : "" %>>
                </td>
                <td><label for="occupants">Show mesh contacts in the room's occupant list</label></td>
            </tr>
        </table>
    </div>

    <br>
    <input type="submit" value="Save rules">
</form>

<% } %>

</body>
</html>
