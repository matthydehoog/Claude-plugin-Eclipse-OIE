/*
 * This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0.
 * If a copy of the MPL was not distributed with this file, You can obtain one at
 * https://mozilla.org/MPL/2.0/.
 */

package com.matthy.oie.claude.server;

import java.io.File;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;

/**
 * Loads the engine (our SDK-facing code: the model loop and the spend reader, plus the Anthropic SDK,
 * Jackson, Kotlin and OkHttp) from the plugin's lib folder in its own child-first class loader. The
 * engine ships a newer Jackson than
 * the one on the OIE classpath, and the SDK's Kotlin reflection cannot be relocated, so isolation
 * is the only way to keep both working.
 */
final class EngineLoader {

    private static final String ENGINE_CLASS = "com.matthy.oie.claude.engine.SdkModelLoop";
    private static final String SPEND_CLASS = "com.matthy.oie.claude.engine.SdkSpendReader";
    private static final String MODELS_CLASS = "com.matthy.oie.claude.engine.SdkModelReader";
    private static final String OPENAI_ENGINE_CLASS = "com.matthy.oie.claude.engine.OpenAiCompatibleLoop";
    private static final String OPENAI_MODELS_CLASS = "com.matthy.oie.claude.engine.OpenAiModelReader";
    private static final String TESTER_CLASS = "com.matthy.oie.claude.engine.SdkConnectionTester";
    private static final String OPENAI_TESTER_CLASS = "com.matthy.oie.claude.engine.OpenAiConnectionTester";

    /** Always from the engine's parent: the JDK, the host side of this plugin and the OIE APIs it uses. */
    private static final String[] PARENT_FIRST = { "java.", "javax.", "jdk.", "sun.", "com.sun.", "org.w3c.", "org.xml.", "com.matthy.oie.claude.server.", "com.matthy.oie.claude.shared.", "com.mirth.", "org.apache.logging.", "org.slf4j." };

    private final ClassLoader loader;

    EngineLoader() throws IOException {
        File libDir = libDir();
        File[] jars = libDir.listFiles((dir, name) -> name.endsWith(".jar"));
        if (jars == null || jars.length == 0) {
            throw new IOException("No engine libraries found in " + libDir.getAbsolutePath());
        }
        List<URL> urls = new ArrayList<>();
        for (File jar : jars) {
            urls.add(jar.toURI().toURL());
        }
        loader = new ChildFirstClassLoader(urls.toArray(new URL[0]), EngineLoader.class.getClassLoader());
    }

    ModelLoop create(Settings settings, String systemPrompt, List<Map<String, Object>> tools, ModelLoop.ToolCaller caller) throws Exception {
        if (settings.openAiCompatible()) {
            return (ModelLoop) Class.forName(OPENAI_ENGINE_CLASS, true, loader)
                    .getConstructor(String.class, String.class, String.class, boolean.class, int.class, String.class, List.class, ModelLoop.ToolCaller.class)
                    .newInstance(settings.apiKey, settings.baseUrl, settings.model, Settings.API_MODE_RESPONSES.equals(settings.apiMode), settings.maxToolCalls, systemPrompt, tools, caller);
        }
        Class<?> engine = Class.forName(ENGINE_CLASS, true, loader);
        return (ModelLoop) engine.getConstructor(String.class, String.class, String.class, int.class, String.class, List.class, ModelLoop.ToolCaller.class)
                .newInstance(settings.apiKey, settings.model, settings.effort, settings.maxToolCalls, systemPrompt, tools, caller);
    }

    SpendReader createSpendReader() throws Exception {
        return (SpendReader) Class.forName(SPEND_CLASS, true, loader).getConstructor().newInstance();
    }

    ModelReader createModelReader() throws Exception {
        return (ModelReader) Class.forName(MODELS_CLASS, true, loader).getConstructor().newInstance();
    }

    /** The model list of an OpenAI-compatible provider (GET {baseUrl}/models). */
    ModelReader createOpenAiModelReader(String baseUrl) throws Exception {
        return (ModelReader) Class.forName(OPENAI_MODELS_CLASS, true, loader).getConstructor(String.class).newInstance(baseUrl);
    }

    /** Test connection for the provider of these settings. */
    ConnectionTester createConnectionTester(Settings settings) throws Exception {
        if (settings.openAiCompatible()) {
            return (ConnectionTester) Class.forName(OPENAI_TESTER_CLASS, true, loader).getConstructor(String.class, boolean.class).newInstance(settings.baseUrl, Settings.API_MODE_RESPONSES.equals(settings.apiMode));
        }
        return (ConnectionTester) Class.forName(TESTER_CLASS, true, loader).getConstructor().newInstance();
    }

    /** extensions/claude-assistant/lib, next to the server jar this class was loaded from. */
    private static File libDir() throws IOException {
        try {
            File jar = new File(EngineLoader.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            return new File(jar.getParentFile(), "lib");
        } catch (Exception e) {
            throw new IOException("Cannot determine the folder of the AI Assistant extension", e);
        }
    }

    /** Package-private for the tests. */
    static final class ChildFirstClassLoader extends URLClassLoader {

        static {
            registerAsParallelCapable();
        }

        ChildFirstClassLoader(URL[] urls, ClassLoader parent) {
            super(urls, parent);
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            synchronized (getClassLoadingLock(name)) {
                Class<?> c = findLoadedClass(name);
                if (c == null) {
                    if (parentFirst(name)) {
                        c = getParent().loadClass(name);
                    } else {
                        try {
                            c = findClass(name);
                        } catch (ClassNotFoundException e) {
                            c = getParent().loadClass(name);
                        }
                    }
                }
                if (resolve) {
                    resolveClass(c);
                }
                return c;
            }
        }

        @Override
        public URL getResource(String name) {
            URL url = findResource(name);
            return url != null ? url : super.getResource(name);
        }

        @Override
        public Enumeration<URL> getResources(String name) throws IOException {
            // Engine resources first (Kotlin builtins, service files), then the parent's.
            List<URL> all = new ArrayList<>();
            Enumeration<URL> own = findResources(name);
            while (own.hasMoreElements()) {
                all.add(own.nextElement());
            }
            ClassLoader parent = getParent();
            if (parent != null && !name.startsWith("META-INF/services/")) {
                Enumeration<URL> inherited = parent.getResources(name);
                while (inherited.hasMoreElements()) {
                    all.add(inherited.nextElement());
                }
            }
            return java.util.Collections.enumeration(all);
        }

        static boolean parentFirst(String name) {
            for (String prefix : PARENT_FIRST) {
                if (name.startsWith(prefix)) {
                    return true;
                }
            }
            return false;
        }
    }
}
