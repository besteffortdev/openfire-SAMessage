package com.igniterealtime.openfire.plugin.samessage.bridge;

import org.dom4j.DocumentHelper;
import org.dom4j.Element;
import org.dom4j.QName;
import org.xmpp.forms.DataForm;
import org.xmpp.forms.FormField;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The user search (XEP-0055) the mesh component answers when searching is on: every operator the
 * bridge knows, on the air or not. The form and results match the sister federation plugin's
 * directory, so a client that searches one searches the other the same way.
 */
public final class MeshSearch {

    public static final String NS_SEARCH = "jabber:iq:search";

    /** Most matches one search returns; the result says how many there were in all. */
    static final int MAX_RESULTS = 200;

    /** Longest search text read, and most words taken from it, so one search stays cheap. */
    static final int MAX_QUERY_LENGTH = 256;
    static final int MAX_WORDS = 8;

    static final String FIELD_SEARCH = "search";
    private static final String FORM_TYPE = "FORM_TYPE";

    /** The XEP-0055 fields a client without data forms may fill; all are matched the same way. */
    private static final List<String> LEGACY_FIELDS = List.of("first", "last", "nick", "email");

    private static final String INSTRUCTIONS = "Find ATAK operators by callsign or team. Leave it "
        + "blank, or type *, to list everyone.";

    private static final DateTimeFormatter SEEN =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'", Locale.ROOT).withZone(ZoneOffset.UTC);

    /** One operator as a search sees them. */
    public record Entry(String jid, String callsign, String team, boolean onAir, long lastSeen) {

        /** "On the air", or when they were last heard. */
        String status() {
            return onAir ? "On the air" : "Last heard " + SEEN.format(Instant.ofEpochMilli(lastSeen));
        }
    }

    /** The matches of one search: the first {@link #MAX_RESULTS} in order, and how many there were in all. */
    record Matches(List<Entry> shown, int total) {
    }

    /** On the air first, then by callsign, then by address. */
    private static final Comparator<Entry> ORDER = Comparator
        .comparing((Entry e) -> !e.onAir())
        .thenComparing(Entry::callsign, String.CASE_INSENSITIVE_ORDER)
        .thenComparing(Entry::jid);

    private MeshSearch() {
    }

    /** The search form: a data form, plus the legacy {@code nick} field for clients without data forms. */
    static Element searchForm() {
        Element query = DocumentHelper.createElement(QName.get("query", NS_SEARCH));
        query.addElement("instructions", NS_SEARCH).setText(INSTRUCTIONS);
        query.addElement("nick", NS_SEARCH);
        DataForm form = new DataForm(DataForm.Type.form);
        form.setTitle("ATAK mesh operators");
        form.addInstruction(INSTRUCTIONS);
        form.addField(FORM_TYPE, null, FormField.Type.hidden).addValue(NS_SEARCH);
        form.addField(FIELD_SEARCH, "Callsign or team", FormField.Type.text_single);
        query.add(form.getElement().createCopy());
        return query;
    }

    /** Answers a submitted search, as a data form if it came as one, otherwise as legacy items. */
    static Element answer(Element query, List<Entry> operators) {
        Element form = query == null ? null : query.element(QName.get(DataForm.ELEMENT_NAME, DataForm.NAMESPACE));
        List<String> words = form != null ? formWords(form) : legacyWords(query);
        Matches matches = find(operators, words, MAX_RESULTS);
        return form != null ? formResult(matches) : legacyResult(matches);
    }

    static List<String> formWords(Element form) {
        FormField field = new DataForm(form).getField(FIELD_SEARCH);
        return words(field == null ? null : field.getFirstValue());
    }

    static List<String> legacyWords(Element query) {
        StringBuilder text = new StringBuilder();
        if (query != null) {
            for (String field : LEGACY_FIELDS) {
                String value = query.elementText(field);
                if (value != null) text.append(value).append(' ');
            }
        }
        return words(text.toString());
    }

    /** The lower-cased words of a search, without wildcards; none means everyone. */
    static List<String> words(String text) {
        List<String> out = new ArrayList<>();
        if (text == null) return out;
        String capped = text.length() > MAX_QUERY_LENGTH ? text.substring(0, MAX_QUERY_LENGTH) : text;
        for (String w : capped.replace('*', ' ').toLowerCase(Locale.ROOT).split("\\s+")) {
            if (!w.isEmpty() && out.size() < MAX_WORDS) out.add(w);
        }
        return out;
    }

    /** The operators whose callsign, team or address contains every word, in order, at most {@code max}. */
    static Matches find(List<Entry> operators, List<String> words, int max) {
        List<Entry> all = new ArrayList<>();
        for (Entry e : operators) {
            if (containsAll(e, words)) all.add(e);
        }
        all.sort(ORDER);
        return new Matches(List.copyOf(all.subList(0, Math.min(max, all.size()))), all.size());
    }

    private static boolean containsAll(Entry e, List<String> words) {
        for (String w : words) {
            if (!contains(e.callsign(), w) && !contains(e.team(), w) && !contains(e.jid(), w)) return false;
        }
        return true;
    }

    private static boolean contains(String text, String word) {
        return text != null && text.toLowerCase(Locale.ROOT).contains(word);
    }

    /** The data-form result; its title says so when there were more matches than it lists. */
    static Element formResult(Matches matches) {
        DataForm form = new DataForm(DataForm.Type.result);
        if (matches.total() > matches.shown().size()) {
            form.setTitle("First " + matches.shown().size() + " of " + matches.total()
                + " matches. Type more of the callsign to narrow the search.");
        }
        form.addField(FORM_TYPE, null, FormField.Type.hidden).addValue(NS_SEARCH);
        form.addReportedField("jid", "Address", FormField.Type.jid_single);
        form.addReportedField("name", "Callsign", FormField.Type.text_single);
        form.addReportedField("team", "Team", FormField.Type.text_single);
        form.addReportedField("status", "Status", FormField.Type.text_single);
        for (Entry e : matches.shown()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("jid", e.jid());
            item.put("name", e.callsign());
            item.put("team", e.team() == null ? "" : e.team());
            item.put("status", e.status());
            form.addItemFields(item);
        }
        Element query = DocumentHelper.createElement(QName.get("query", NS_SEARCH));
        query.add(form.getElement().createCopy());
        return query;
    }

    /** The legacy result: one {@code <item jid=…>} per match, with the callsign as its {@code nick}. */
    static Element legacyResult(Matches matches) {
        Element query = DocumentHelper.createElement(QName.get("query", NS_SEARCH));
        for (Entry e : matches.shown()) {
            Element item = query.addElement("item", NS_SEARCH);
            item.addAttribute("jid", e.jid());
            item.addElement("nick", NS_SEARCH).setText(e.callsign());
        }
        return query;
    }
}
