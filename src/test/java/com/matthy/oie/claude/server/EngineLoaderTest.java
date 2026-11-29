/*
 * This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0.
 * If a copy of the MPL was not distributed with this file, You can obtain one at
 * https://mozilla.org/MPL/2.0/.
 */

package com.matthy.oie.claude.server;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.net.URL;

import org.junit.Test;

/**
 * The engine's class loader: the host side, the OIE API, the JDK and logging come from the parent
 * (the types that cross the boundary must be the same classes on both sides); everything else, such
 * as the Anthropic SDK, Jackson, Kotlin and OkHttp, from the engine's own jars first.
 */
public class EngineLoaderTest {

    @Test
    public void hostOieJdkAndLoggingComeFromTheParent() {
        for (String name : new String[] { "java.lang.String", "javax.net.ssl.SSLContext", "com.matthy.oie.claude.server.ModelLoop",
                "com.matthy.oie.claude.shared.ClaudeServletInterface", "com.mirth.connect.model.Channel", "org.apache.logging.log4j.Logger",
                "org.slf4j.Logger" }) {
            assertTrue(name, EngineLoader.ChildFirstClassLoader.parentFirst(name));
        }
    }

    @Test
    public void theEngineAndItsLibrariesComeFromTheEngineJarsFirst() {
        for (String name : new String[] { "com.matthy.oie.claude.engine.SdkModelLoop", "com.anthropic.client.AnthropicClient",
                "com.fasterxml.jackson.databind.ObjectMapper", "kotlin.Unit", "okhttp3.OkHttpClient" }) {
            assertFalse(name, EngineLoader.ChildFirstClassLoader.parentFirst(name));
        }
    }

    @Test
    public void childFirstLoadsItsOwnCopyButSharesTheHostTypes() throws Exception {
        // The compiled classes as the "engine jar": a class outside the parent-first packages is
        // loaded again by the engine loader, a host class is the parent's own.
        URL classes = new File(EngineLoader.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toURI().toURL();
        try (EngineLoader.ChildFirstClassLoader loader = new EngineLoader.ChildFirstClassLoader(new URL[] { classes }, EngineLoaderTest.class.getClassLoader())) {
            Class<?> engineSide = loader.loadClass("com.matthy.oie.claude.client.Markdown");
            assertNotSame(Class.forName("com.matthy.oie.claude.client.Markdown", false, EngineLoaderTest.class.getClassLoader()), engineSide);
            assertSame(loader, engineSide.getClassLoader());

            assertSame(ModelLoop.class, loader.loadClass("com.matthy.oie.claude.server.ModelLoop"));
            assertSame(String.class, loader.loadClass("java.lang.String"));
        }
    }
}
