package com.igniterealtime.openfire.plugin.samessage;

import org.jivesoftware.openfire.container.Plugin;
import org.jivesoftware.openfire.container.PluginManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;

/**
 * Openfire entry point for the ATAK GeoChat bridge. Starts and stops the {@link SAMessageManager}
 * and exposes it to the admin console pages.
 */
public class SAMessagePlugin implements Plugin {

    private static final Logger Log = LoggerFactory.getLogger(SAMessagePlugin.class);

    private static volatile SAMessagePlugin instance;

    private SAMessageManager manager;

    /** The loaded plugin, for the admin console pages; null while it is not loaded. */
    public static SAMessagePlugin getInstance() {
        return instance;
    }

    /**
     * Starts the bridge. If that fails, whatever it had registered is withdrawn and the plugin stays
     * loaded without it: Openfire registers a plugin's admin pages only once this method returns.
     */
    @Override
    public void initializePlugin(PluginManager pluginManager, File pluginDirectory) {
        instance = this;
        SAMessageManager starting = new SAMessageManager();
        try {
            starting.start();
            manager = starting;
        } catch (RuntimeException e) {
            rollBack(starting, e);
            Log.error("SAMessage bridge failed to start; plugin is loaded but inactive", e);
        } catch (Error e) {
            rollBack(starting, e);
            instance = null;
            throw e;
        }
    }

    /** Stops what a failed start had registered; a failure while doing so is attached to the original. */
    private static void rollBack(SAMessageManager starting, Throwable cause) {
        try {
            starting.stop();
        } catch (RuntimeException | Error cleanup) {
            cause.addSuppressed(cleanup);
        }
    }

    @Override
    public void destroyPlugin() {
        if (manager != null) {
            try {
                manager.stop();
            } catch (RuntimeException e) {
                Log.warn("SAMessage bridge did not shut down cleanly", e);
            }
            manager = null;
        }
        instance = null;
    }

    /** The running bridge, or null when it failed to start. */
    public SAMessageManager getManager() {
        return manager;
    }
}
