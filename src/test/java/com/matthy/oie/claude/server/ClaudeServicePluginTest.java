/*
 * This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0.
 * If a copy of the MPL was not distributed with this file, You can obtain one at
 * https://mozilla.org/MPL/2.0/.
 */

package com.matthy.oie.claude.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.config.Configurator;
import org.junit.Test;

public class ClaudeServicePluginTest {

    @Test
    public void raisesAnUnconfiguredLoggerToInfo() {
        assertTrue(ClaudeServicePlugin.defaultToInfo("test.claude.unconfigured"));
        assertEquals(Level.INFO, LogManager.getLogger("test.claude.unconfigured").getLevel());
    }

    @Test
    public void keepsTheLevelTheAdminConfigured() {
        // As if log4j2.properties set the plugin's logger to WARN.
        Configurator.setLevel("test.claude.configured", Level.WARN);
        assertFalse(ClaudeServicePlugin.defaultToInfo("test.claude.configured"));
        assertEquals(Level.WARN, LogManager.getLogger("test.claude.configured").getLevel());
    }

    @Test
    public void keepsTheLevelOfAConfiguredParentPackage() {
        Configurator.setLevel("test.claudeparent", Level.OFF);
        assertFalse(ClaudeServicePlugin.defaultToInfo("test.claudeparent.plugin"));
        assertEquals(Level.OFF, LogManager.getLogger("test.claudeparent.plugin").getLevel());
    }
}
