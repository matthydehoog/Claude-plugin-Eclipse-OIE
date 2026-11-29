/*
 * This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0.
 * If a copy of the MPL was not distributed with this file, You can obtain one at
 * https://mozilla.org/MPL/2.0/.
 */

package com.matthy.oie.claude.engine;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;

import java.net.URL;
import java.net.URLClassLoader;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * Issue #101: the servlet thread gets its own class loader back, whatever fails. Test connection and
 * Refresh list run all their work, building the client included, inside {@code withEngineLoader}.
 */
public class ClassLoaderRestoreTest {

    private static final String BASE_URL = "oie.claude.baseUrl";

    private final ClassLoader servletLoader = new URLClassLoader(new URL[0], null);
    private ClassLoader original;
    private String originalBaseUrl;

    @Before
    public void setUp() {
        original = Thread.currentThread().getContextClassLoader();
        originalBaseUrl = System.getProperty(BASE_URL);
        Thread.currentThread().setContextClassLoader(servletLoader);
    }

    @After
    public void tearDown() {
        Thread.currentThread().setContextClassLoader(original);
        if (originalBaseUrl == null) {
            System.clearProperty(BASE_URL);
        } else {
            System.setProperty(BASE_URL, originalBaseUrl);
        }
    }

    @Test
    public void theWorkRunsWithTheEngineLoader() throws Exception {
        ClassLoader during = SdkModelLoop.withEngineLoader(() -> Thread.currentThread().getContextClassLoader());
        assertSame(SdkModelLoop.class.getClassLoader(), during);
        assertSame(servletLoader, Thread.currentThread().getContextClassLoader());
    }

    @Test
    public void theLoaderIsRestoredWhenTheWorkThrows() {
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> SdkModelLoop.withEngineLoader(() -> { throw new IllegalStateException("client could not be built"); }));
        assertEquals("client could not be built", e.getMessage());
        assertSame(servletLoader, Thread.currentThread().getContextClassLoader());
    }

    @Test
    public void testConnectionRestoresTheLoaderWhenItFails() {
        System.setProperty(BASE_URL, "::not a url::");
        assertThrows(Exception.class, () -> new SdkConnectionTester().probe("sk-ant-test", "claude-test"));
        assertSame(servletLoader, Thread.currentThread().getContextClassLoader());
    }

    @Test
    public void modelListRestoresTheLoaderWhenItFails() {
        System.setProperty(BASE_URL, "::not a url::");
        assertThrows(Exception.class, () -> new SdkModelReader().list("sk-ant-test"));
        assertSame(servletLoader, Thread.currentThread().getContextClassLoader());
    }
}
