package com.igniterealtime.openfire.plugin.samessage;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Guards the plugin's resource bundle against drift.
 *
 * <p>Openfire resolves every {@link org.jivesoftware.util.SystemProperty}'s description through
 * {@code LocaleUtils.getLocalizedPluginString}, which looks up {@code system_property.<key>} in a
 * bundle named after the plugin. Both halves fail loudly and identically: a bundle that will not
 * load logs {@code "Unable to load bundle samessage_i18n"} with a stack trace, and a key missing
 * from a bundle that does load logs {@code "Missing resource for key: ..."} — once per property,
 * on every plugin load. Fifteen of either buries the log lines that matter.</p>
 *
 * <p>Neither is a runtime failure, so nothing else catches it: the plugin loads and works. Only a
 * human reading openfire.log notices, which is exactly the kind of defect that survives for
 * months. Hence this test — it fails the build the moment a property is added without its
 * description.</p>
 *
 * <p>This is deliberately a source-and-resource text comparison rather than reflection over
 * {@code SAMessageProperties}: touching those fields runs the static initialiser, and
 * {@code SystemProperty.Builder.build()} needs a live {@code XMPPServer}.</p>
 */
class PropertyBundleTest {

    /**
     * The bundle base name Openfire computes for this plugin. Derived, not chosen:
     * {@code plugin.replaceAll("\\W", "").toLowerCase() + "_i18n"} applied to plugin.xml's
     * {@code <name>SAMessage</name>}.
     */
    private static final String BUNDLE = "samessage_i18n";

    private static final Path PROPERTIES_SOURCE =
        Path.of("src/main/java/com/igniterealtime/openfire/plugin/samessage/SAMessageProperties.java");

    /** Every string literal in that source that looks like one of our property keys. */
    private static final Pattern KEY_LITERAL = Pattern.compile("\"(plugin\\.samessage\\.[A-Za-z0-9.]+)\"");

    private static Properties loadBundle() throws IOException {
        // Loaded off the classpath, not by path, so the test also proves the file is packaged at
        // the classpath ROOT — where ResourceBundle.getBundle looks for an unqualified name. Move
        // it under i18n/ and this fails, which is the point.
        Properties bundle = new Properties();
        try (InputStream in = PropertyBundleTest.class.getClassLoader()
                .getResourceAsStream(BUNDLE + ".properties")) {
            assertNotNull(in, BUNDLE + ".properties is not on the classpath root — Openfire loads "
                + "it with ResourceBundle.getBundle(\"" + BUNDLE + "\", ...), which has no package "
                + "qualifier, so it must sit at the root of src/main/resources");
            bundle.load(in);
        }
        return bundle;
    }

    private static Set<String> declaredPropertyKeys() throws IOException {
        assertTrue(Files.isReadable(PROPERTIES_SOURCE),
            "cannot read " + PROPERTIES_SOURCE + " — tests are expected to run from the project root");
        Matcher m = KEY_LITERAL.matcher(Files.readString(PROPERTIES_SOURCE, StandardCharsets.UTF_8));
        Set<String> keys = new LinkedHashSet<>();
        while (m.find()) {
            keys.add(m.group(1));
        }
        return keys;
    }

    @Test
    @DisplayName("every registered SystemProperty has a description in the bundle")
    void everyPropertyIsDescribed() throws IOException {
        Set<String> declared = declaredPropertyKeys();
        assertFalse(declared.isEmpty(),
            "found no property keys in " + PROPERTIES_SOURCE + " — has the naming changed?");

        Properties bundle = loadBundle();

        Set<String> undescribed = new TreeSet<>();
        for (String key : declared) {
            String value = bundle.getProperty("system_property." + key);
            if (value == null || value.isBlank()) {
                undescribed.add(key);
            }
        }
        assertEquals(Set.of(), undescribed,
            "these properties have no entry in " + BUNDLE + ".properties, so each one logs "
                + "'Missing resource for key' on every plugin load; add "
                + "system_property.<key>=<description> for each");
    }

    @Test
    @DisplayName("the bundle has no entries for properties that no longer exist")
    void bundleHasNoOrphans() throws IOException {
        Set<String> declared = declaredPropertyKeys();
        Properties bundle = loadBundle();

        Set<String> orphans = new TreeSet<>();
        for (String name : bundle.stringPropertyNames()) {
            String key = name.startsWith("system_property.")
                ? name.substring("system_property.".length())
                : null;
            if (key != null && !declared.contains(key)) {
                orphans.add(name);
            }
        }
        assertEquals(Set.of(), orphans,
            "these bundle entries describe properties that are no longer registered — they are "
                + "dead weight and a sign the bundle and SAMessageProperties have drifted apart");
    }
}
