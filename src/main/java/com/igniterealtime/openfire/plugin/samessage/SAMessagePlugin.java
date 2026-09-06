package com.igniterealtime.openfire.plugin.samessage;

import org.jivesoftware.openfire.container.Plugin;
import org.jivesoftware.openfire.container.PluginManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;

/**
 * Openfire plugin entry point for the ATAK GeoChat bridge.
 *
 * <p>Openfire calls {@link #initializePlugin} when the JAR is loaded or hot-reloaded and
 * {@link #destroyPlugin} when it is unloaded. All real work is delegated to
 * {@link SAMessageManager}; this class exists to own its lifecycle and to expose it to the admin
 * console pages.</p>
 */
public class SAMessagePlugin implements Plugin {

    private static final Logger Log = LoggerFactory.getLogger(SAMessagePlugin.class);

    private static volatile SAMessagePlugin instance;

    private SAMessageManager manager;

    /** Accessible from the admin console pages: {@code SAMessagePlugin.getInstance().getManager()}. */
    public static SAMessagePlugin getInstance() {
        return instance;
    }

    @Override
    public void initializePlugin(PluginManager pluginManager, File pluginDirectory) {
        instance = this;
        manager = new SAMessageManager();
        try {
            manager.start();
        } catch (Exception e) {
            // A bridge that cannot start must not take the plugin — and with it the admin pages
            // needed to fix the configuration — down with it.
            Log.error("SAMessage bridge failed to start; plugin is loaded but inactive", e);
        }
    }

    @Override
    public void destroyPlugin() {
        if (manager != null) {
            try {
                manager.stop();
            } catch (Exception e) {
                Log.warn("SAMessage bridge did not shut down cleanly", e);
            }
            manager = null;
        }
        instance = null;
    }

    public SAMessageManager getManager() {
        return manager;
    }
}
