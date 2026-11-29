/*
 * This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0.
 * If a copy of the MPL was not distributed with this file, You can obtain one at
 * https://mozilla.org/MPL/2.0/.
 */

package com.matthy.oie.claude.server;

import static com.matthy.oie.claude.shared.ClaudeServletInterface.PLUGIN_POINT;

import java.util.Properties;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.config.Configurator;
import org.apache.logging.log4j.core.config.LoggerConfig;

import com.matthy.oie.claude.shared.ClaudeServletInterface;
import com.mirth.commons.encryption.Encryptor;
import com.mirth.connect.model.ExtensionPermission;
import com.mirth.connect.plugins.ServicePlugin;
import com.mirth.connect.server.controllers.ControllerFactory;

/** Server side of the AI Assistant: owns the settings and the {@link AssistantService}. */
public class ClaudeServicePlugin implements ServicePlugin {

    private static final Logger logger = LogManager.getLogger(ClaudeServicePlugin.class);

    private volatile AssistantService service;

    @Override
    public String getPluginPointName() {
        return PLUGIN_POINT;
    }

    @Override
    public void init(Properties properties) {
        // OIE's root logger is at ERROR; raise only this plugin to INFO so the per-call usage
        // lines (tokens, cache reads/writes) show up in Dashboard > Server Log, unless the admin
        // set a level for it in log4j2.properties.
        defaultToInfo("com.matthy.oie.claude");
        service = new AssistantService(load(stored(properties)));
    }

    /**
     * Sets the logger to INFO only when no level is configured for it or a parent package, so a level
     * from log4j2.properties (say WARN or OFF) wins. Returns whether it changed the level.
     */
    static boolean defaultToInfo(String loggerName) {
        if (!(LogManager.getContext(false) instanceof LoggerContext)) {
            return false;
        }
        LoggerConfig config = ((LoggerContext) LogManager.getContext(false)).getConfiguration().getLoggerConfig(loggerName);
        if (!config.getName().isEmpty()) {
            return false; // the admin's own (or a parent package's) logger: keep its level
        }
        Configurator.setLevel(loggerName, Level.INFO);
        return true;
    }

    /**
     * OIE hands init() the properties stored under the plugin's display name (plugin.xml),
     * which is "AI Assistant" since 2.0.0. The settings themselves are saved under the plugin
     * point "Claude Assistant", so read them from there; otherwise every restart or reinstall
     * would start with the defaults.
     */
    private static Properties stored(Properties given) {
        try {
            Properties saved = ControllerFactory.getFactory().createExtensionController().getPluginProperties(PLUGIN_POINT);
            if (saved != null && !saved.isEmpty()) {
                return saved;
            }
        } catch (Exception e) {
            logger.warn("AI Assistant: could not read the saved settings", e);
        }
        return given;
    }

    @Override
    public void update(Properties properties) {
        service.configure(load(properties));
    }

    @Override
    public void start() {}

    @Override
    public void stop() {
        if (service != null) {
            service.shutdown();
        }
    }

    @Override
    public Properties getDefaultProperties() {
        return Settings.defaults();
    }

    @Override
    public ExtensionPermission[] getExtensionPermissions() {
        return Permissions.all();
    }

    AssistantService service() {
        return service;
    }

    /** Stores new settings as extension properties and applies them. */
    void save(Settings settings) throws Exception {
        ControllerFactory.getFactory().createExtensionController().setPluginProperties(PLUGIN_POINT, settings.toProperties(encryptor()));
        service.configure(settings);
    }

    private Settings load(Properties properties) {
        try {
            return Settings.fromProperties(properties, encryptor());
        } catch (Exception e) {
            logger.error("AI Assistant: could not read settings, starting without API key", e);
            return Settings.fromProperties(Settings.defaults(), null);
        }
    }

    private static Encryptor encryptor() {
        return ControllerFactory.getFactory().createConfigurationController().getEncryptor();
    }
}
