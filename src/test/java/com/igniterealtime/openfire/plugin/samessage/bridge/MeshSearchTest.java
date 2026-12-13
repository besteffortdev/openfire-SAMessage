package com.igniterealtime.openfire.plugin.samessage.bridge;

import org.dom4j.DocumentHelper;
import org.dom4j.Element;
import org.dom4j.QName;
import org.junit.jupiter.api.Test;
import org.xmpp.forms.DataForm;
import org.xmpp.forms.FormField;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The XEP-0055 search over mesh operators, in both the data-form and the legacy shape. */
class MeshSearchTest {

    private static final List<MeshSearch.Entry> OPERATORS = List.of(
        new MeshSearch.Entry("blazer@mesh.example.org", "BLAZER", "Cyan", false, 0),
        new MeshSearch.Entry("viper@mesh.example.org", "VIPER", "Red", true, 0),
        new MeshSearch.Entry("anvil@mesh.example.org", "ANVIL", "Cyan", true, 0));

    private static Element formQuery(String text) {
        DataForm form = new DataForm(DataForm.Type.submit);
        form.addField("FORM_TYPE", null, FormField.Type.hidden).addValue(MeshSearch.NS_SEARCH);
        form.addField(MeshSearch.FIELD_SEARCH, null, FormField.Type.text_single).addValue(text);
        Element query = DocumentHelper.createElement(QName.get("query", MeshSearch.NS_SEARCH));
        query.add(form.getElement().createCopy());
        return query;
    }

    private static List<Map<String, String>> items(Element answer) {
        DataForm result = new DataForm(answer.element(QName.get(DataForm.ELEMENT_NAME, DataForm.NAMESPACE)));
        List<Map<String, String>> out = new ArrayList<>();
        for (Element item : result.getElement().elements(QName.get("item", DataForm.NAMESPACE))) {
            Map<String, String> row = new LinkedHashMap<>();
            for (Element field : item.elements(QName.get("field", DataForm.NAMESPACE))) {
                row.put(field.attributeValue("var"), field.elementText(QName.get("value", DataForm.NAMESPACE)));
            }
            out.add(row);
        }
        return out;
    }

    @Test
    void theFormOffersOneSearchField() {
        Element form = MeshSearch.searchForm();
        assertNotNull(form.element("instructions"));
        assertNotNull(new DataForm(form.element(QName.get(DataForm.ELEMENT_NAME, DataForm.NAMESPACE)))
            .getField(MeshSearch.FIELD_SEARCH));
    }

    @Test
    void aBlankSearchListsEveryoneOnTheAirFirst() {
        List<Map<String, String>> rows = items(MeshSearch.answer(formQuery(""), OPERATORS));
        assertEquals(List.of("ANVIL", "VIPER", "BLAZER"), rows.stream().map(r -> r.get("name")).toList());
        assertEquals("On the air", rows.get(0).get("status"));
        assertTrue(rows.get(2).get("status").startsWith("Last heard 1970-01-01"));
    }

    @Test
    void aTeamNameFindsTheTeam() {
        List<Map<String, String>> rows = items(MeshSearch.answer(formQuery("cyan"), OPERATORS));
        assertEquals(List.of("ANVIL", "BLAZER"), rows.stream().map(r -> r.get("name")).toList());
    }

    @Test
    void everyWordMustMatch() {
        assertEquals(1, items(MeshSearch.answer(formQuery("bla cyan"), OPERATORS)).size());
        assertEquals(0, items(MeshSearch.answer(formQuery("bla red"), OPERATORS)).size());
    }

    @Test
    void aLegacySearchGetsLegacyItems() {
        Element query = DocumentHelper.createElement(QName.get("query", MeshSearch.NS_SEARCH));
        query.addElement("nick", MeshSearch.NS_SEARCH).setText("vip");
        Element answer = MeshSearch.answer(query, OPERATORS);
        List<Element> found = answer.elements("item");
        assertEquals(1, found.size());
        assertEquals("viper@mesh.example.org", found.get(0).attributeValue("jid"));
        assertEquals("VIPER", found.get(0).elementText("nick"));
    }

    @Test
    void wildcardsAndLongQueriesAreTamed() {
        assertTrue(MeshSearch.words("*").isEmpty());
        assertEquals(MeshSearch.MAX_WORDS, MeshSearch.words("a b c d e f g h i j k").size());
    }
}
