/*
 * This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0.
 * If a copy of the MPL was not distributed with this file, You can obtain one at
 * https://mozilla.org/MPL/2.0/.
 */

package com.matthy.oie.claude.server;

import java.net.URI;
import java.util.Properties;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mirth.commons.encryption.Encryptor;

/** Plugin settings, stored as extension properties. The API keys are stored encrypted. */
public class Settings {

    static final String DEFAULT_MODEL = "claude-opus-5";
    static final String DEFAULT_EFFORT = "high";
    static final int DEFAULT_MAX_TOOL_CALLS = 25;
    /** Claude answers in the language the user writes in. */
    static final String AUTOMATIC_LANGUAGE = "Automatic";
    /** Review before sending: nothing is shown first. */
    static final String REVIEW_OFF = "off";
    /** Review before sending: message content, logs and events are shown first (the default). */
    static final String REVIEW_DATA = "data";
    /** Review before sending: the question and every tool result are shown first. */
    static final String REVIEW_ALL = "all";

    private static final String KEY_API_KEY = "apiKey";
    private static final String KEY_ADMIN_API_KEY = "adminApiKey";
    private static final String KEY_MODEL = "model";
    private static final String KEY_EFFORT = "effort";
    private static final String KEY_MAX_TOOL_CALLS = "maxToolCalls";
    private static final String KEY_MASK_PATTERNS = "maskPatterns";
    private static final String KEY_RESPONSE_LANGUAGE = "responseLanguage";
    private static final String KEY_REVIEW = "reviewBeforeSending";
    private static final String KEY_KEEP_DAYS = "keepConversationsDays";
    private static final String KEY_PROVIDER = "provider";
    private static final String KEY_BASE_URL = "baseUrl";
    private static final String KEY_API_MODE = "apiMode";
    static final String API_MODE_CHAT_COMPLETIONS = "chat-completions";
    static final String API_MODE_RESPONSES = "responses";
    private static final String KEY_DATA_TYPE = "dataType";
    private static final String KEY_MAX_RUNNING = "maxRunningQuestions";
    /** Data on this server: only test data, so users may turn masking off and their choice is kept. */
    static final String DATA_TEST = "test";
    /** Data on this server: test and real patient data; users may turn masking off, but every new conversation starts masked. */
    static final String DATA_MIXED = "mixed";
    /** Data on this server: real patient data only, so masking is always on (the default). */
    static final String DATA_PRODUCTION = "production";
    /** The model is Claude, through the Anthropic SDK (the default). */
    static final String PROVIDER_ANTHROPIC = "anthropic";
    /** The model is served by an OpenAI-compatible Chat Completions or Responses API. */
    static final String PROVIDER_OPENAI = "openai-compatible";
    /** Longest time saved conversations are kept. */
    static final int MAX_KEEP_DAYS = 365;
    /** Questions that may run at the same time on this server (each holds a thread, also while it waits for an approval). */
    static final int DEFAULT_MAX_RUNNING_QUESTIONS = 20;
    static final int MAX_RUNNING_QUESTIONS = 200;

    final String apiKey;
    /** Optional Admin API key, only used to read the organization's cost report. */
    final String adminApiKey;
    final String model;
    final String effort;
    final int maxToolCalls;
    final String maskPatterns;
    /** "Automatic", or the English name of the language Claude always answers in (e.g. "Dutch"). */
    final String responseLanguage;
    /** Which outgoing data the user sees, can edit and must approve before it goes to Claude: off, data or all. */
    final String reviewBeforeSending;
    /** Days conversations are saved on the server so they survive a restart; 0 = not saved. */
    final int keepConversationsDays;
    /** {@link #PROVIDER_ANTHROPIC} or {@link #PROVIDER_OPENAI}. */
    final String provider;
    /** API base URL of the OpenAI-compatible provider, e.g. https://api.openai.com/v1; not used for Anthropic. */
    final String baseUrl;
    /** Saved API mode; missing or unknown values use Chat Completions. */
    final String apiMode;
    /** {@link #DATA_TEST}, {@link #DATA_MIXED} or {@link #DATA_PRODUCTION}: what kind of data this OIE server holds. */
    final String dataType;
    /** Questions running at the same time on the whole server, 1 to {@value #MAX_RUNNING_QUESTIONS}. */
    final int maxRunningQuestions;

    Settings(String apiKey, String adminApiKey, String model, String effort, int maxToolCalls, String maskPatterns, String responseLanguage, String reviewBeforeSending) {
        this(apiKey, adminApiKey, model, effort, maxToolCalls, maskPatterns, responseLanguage, reviewBeforeSending, 0);
    }

    Settings(String apiKey, String adminApiKey, String model, String effort, int maxToolCalls, String maskPatterns, String responseLanguage, String reviewBeforeSending, int keepConversationsDays) {
        this(apiKey, adminApiKey, model, effort, maxToolCalls, maskPatterns, responseLanguage, reviewBeforeSending, keepConversationsDays, PROVIDER_ANTHROPIC, "", DATA_PRODUCTION);
    }

    Settings(String apiKey, String adminApiKey, String model, String effort, int maxToolCalls, String maskPatterns, String responseLanguage, String reviewBeforeSending, int keepConversationsDays, String provider, String baseUrl) {
        this(apiKey, adminApiKey, model, effort, maxToolCalls, maskPatterns, responseLanguage, reviewBeforeSending, keepConversationsDays, provider, baseUrl, DATA_PRODUCTION);
    }

    Settings(String apiKey, String adminApiKey, String model, String effort, int maxToolCalls, String maskPatterns, String responseLanguage, String reviewBeforeSending, int keepConversationsDays, String provider, String baseUrl, String dataType) {
        this(apiKey, adminApiKey, model, effort, maxToolCalls, maskPatterns, responseLanguage, reviewBeforeSending, keepConversationsDays, provider, baseUrl, dataType, DEFAULT_MAX_RUNNING_QUESTIONS);
    }

    Settings(String apiKey, String adminApiKey, String model, String effort, int maxToolCalls, String maskPatterns, String responseLanguage, String reviewBeforeSending, int keepConversationsDays, String provider, String baseUrl, String dataType, int maxRunningQuestions) {
        this(apiKey, adminApiKey, model, effort, maxToolCalls, maskPatterns, responseLanguage, reviewBeforeSending, keepConversationsDays, provider, baseUrl, dataType, maxRunningQuestions, API_MODE_CHAT_COMPLETIONS);
    }

    /** Keeps existing defaults and limits the API mode to the supported values. */
    Settings(String apiKey, String adminApiKey, String model, String effort, int maxToolCalls, String maskPatterns, String responseLanguage, String reviewBeforeSending, int keepConversationsDays, String provider, String baseUrl, String dataType, int maxRunningQuestions, String apiMode) {
        String data = blank(dataType) ? DATA_PRODUCTION : dataType.trim().toLowerCase();
        // Anything unknown counts as production data, so masking can never be turned off by mistake.
        this.dataType = data.equals(DATA_TEST) || data.equals(DATA_MIXED) ? data : DATA_PRODUCTION;
        this.provider = PROVIDER_OPENAI.equalsIgnoreCase(provider == null ? "" : provider.trim()) ? PROVIDER_OPENAI : PROVIDER_ANTHROPIC;
        this.baseUrl = baseUrl == null ? "" : baseUrl.trim().replaceAll("/+$", "");
        // Mistral supports Chat Completions only, including after switching from Responses.
        this.apiMode = !mistral(this.baseUrl) && API_MODE_RESPONSES.equalsIgnoreCase(apiMode == null ? "" : apiMode.trim())
                ? API_MODE_RESPONSES : API_MODE_CHAT_COMPLETIONS;
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        this.adminApiKey = adminApiKey == null ? "" : adminApiKey.trim();
        this.model = blank(model) ? DEFAULT_MODEL : model.trim();
        this.effort = blank(effort) ? DEFAULT_EFFORT : effort.trim().toLowerCase();
        this.maxToolCalls = maxToolCalls > 0 ? maxToolCalls : DEFAULT_MAX_TOOL_CALLS;
        this.maskPatterns = maskPatterns == null ? "" : maskPatterns;
        this.responseLanguage = blank(responseLanguage) ? AUTOMATIC_LANGUAGE : responseLanguage.trim();
        String review = blank(reviewBeforeSending) ? REVIEW_DATA : reviewBeforeSending.trim().toLowerCase();
        this.reviewBeforeSending = review.equals(REVIEW_OFF) || review.equals(REVIEW_ALL) ? review : REVIEW_DATA;
        this.keepConversationsDays = Math.max(0, Math.min(keepConversationsDays, MAX_KEEP_DAYS));
        this.maxRunningQuestions = maxRunningQuestions > 0 ? Math.min(maxRunningQuestions, MAX_RUNNING_QUESTIONS) : DEFAULT_MAX_RUNNING_QUESTIONS;
    }

    private static boolean mistral(String baseUrl) {
        try {
            return "api.mistral.ai".equalsIgnoreCase(URI.create(baseUrl).getHost());
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    boolean openAiCompatible() {
        return PROVIDER_OPENAI.equals(provider);
    }

    /** Whether a question can be sent: Anthropic needs an API key, an OpenAI-compatible provider a base URL (the key is optional for local servers). */
    boolean configured() {
        return openAiCompatible() ? !baseUrl.isEmpty() : !apiKey.isEmpty();
    }

    /** Whether users may turn masking off for their questions: with test data only or mixed data, never with production data. */
    boolean maskingOptional() {
        return !DATA_PRODUCTION.equals(dataType);
    }

    /**
     * Whether the user's choice to turn masking off is kept for new conversations (test data only). With
     * mixed data masking is switched on again at every new conversation.
     */
    boolean maskingChoiceKept() {
        return DATA_TEST.equals(dataType);
    }

    boolean automaticLanguage() {
        return AUTOMATIC_LANGUAGE.equalsIgnoreCase(responseLanguage);
    }

    static Properties defaults() {
        Properties p = new Properties();
        p.setProperty(KEY_API_KEY, "");
        p.setProperty(KEY_ADMIN_API_KEY, "");
        p.setProperty(KEY_MODEL, DEFAULT_MODEL);
        p.setProperty(KEY_EFFORT, DEFAULT_EFFORT);
        p.setProperty(KEY_MAX_TOOL_CALLS, String.valueOf(DEFAULT_MAX_TOOL_CALLS));
        p.setProperty(KEY_MASK_PATTERNS, "");
        p.setProperty(KEY_RESPONSE_LANGUAGE, AUTOMATIC_LANGUAGE);
        p.setProperty(KEY_REVIEW, REVIEW_DATA);
        p.setProperty(KEY_KEEP_DAYS, "0");
        p.setProperty(KEY_PROVIDER, PROVIDER_ANTHROPIC);
        p.setProperty(KEY_BASE_URL, "");
        p.setProperty(KEY_API_MODE, API_MODE_CHAT_COMPLETIONS);
        p.setProperty(KEY_DATA_TYPE, DATA_PRODUCTION);
        p.setProperty(KEY_MAX_RUNNING, String.valueOf(DEFAULT_MAX_RUNNING_QUESTIONS));
        return p;
    }

    static Settings fromProperties(Properties p, Encryptor encryptor) {
        return new Settings(decrypt(p.getProperty(KEY_API_KEY, ""), encryptor), decrypt(p.getProperty(KEY_ADMIN_API_KEY, ""), encryptor), p.getProperty(KEY_MODEL), p.getProperty(KEY_EFFORT), parseInt(p.getProperty(KEY_MAX_TOOL_CALLS)), p.getProperty(KEY_MASK_PATTERNS), p.getProperty(KEY_RESPONSE_LANGUAGE), p.getProperty(KEY_REVIEW), parseInt(p.getProperty(KEY_KEEP_DAYS)), p.getProperty(KEY_PROVIDER), p.getProperty(KEY_BASE_URL), p.getProperty(KEY_DATA_TYPE), parseInt(p.getProperty(KEY_MAX_RUNNING)), p.getProperty(KEY_API_MODE));
    }

    Properties toProperties(Encryptor encryptor) {
        Properties p = new Properties();
        p.setProperty(KEY_API_KEY, apiKey.isEmpty() ? "" : encryptor.encrypt(apiKey));
        p.setProperty(KEY_ADMIN_API_KEY, adminApiKey.isEmpty() ? "" : encryptor.encrypt(adminApiKey));
        p.setProperty(KEY_MODEL, model);
        p.setProperty(KEY_EFFORT, effort);
        p.setProperty(KEY_MAX_TOOL_CALLS, String.valueOf(maxToolCalls));
        p.setProperty(KEY_MASK_PATTERNS, maskPatterns);
        p.setProperty(KEY_RESPONSE_LANGUAGE, responseLanguage);
        p.setProperty(KEY_REVIEW, reviewBeforeSending);
        p.setProperty(KEY_KEEP_DAYS, String.valueOf(keepConversationsDays));
        p.setProperty(KEY_PROVIDER, provider);
        p.setProperty(KEY_BASE_URL, baseUrl);
        p.setProperty(KEY_API_MODE, apiMode);
        p.setProperty(KEY_DATA_TYPE, dataType);
        p.setProperty(KEY_MAX_RUNNING, String.valueOf(maxRunningQuestions));
        return p;
    }

    /**
     * Applies a settings update from the client. An absent or empty key keeps the current one, unless
     * the key would then go to another place: when the provider or (for an OpenAI-compatible provider)
     * the base URL changes, the stored key is removed and must be entered again. clearApiKey and
     * clearAdminApiKey remove a key.
     */
    Settings merge(JsonNode update) {
        String newKey = update.path(KEY_API_KEY).asText("");
        String newAdminKey = update.path(KEY_ADMIN_API_KEY).asText("");
        String admin = update.path("clearAdminApiKey").asBoolean(false) ? "" : newAdminKey.isBlank() ? adminApiKey : newAdminKey;
        String newProvider = update.path(KEY_PROVIDER).asText(provider);
        String newBaseUrl = update.path(KEY_BASE_URL).asText(baseUrl);
        String key = newKey;
        if (key.isBlank() && !update.path("clearApiKey").asBoolean(false) && endpoint(newProvider, newBaseUrl).equals(endpoint(provider, baseUrl))) {
            key = apiKey;
        }
        return new Settings(key, admin, update.path(KEY_MODEL).asText(model), update.path(KEY_EFFORT).asText(effort), update.path(KEY_MAX_TOOL_CALLS).asInt(maxToolCalls), update.path(KEY_MASK_PATTERNS).asText(maskPatterns), update.path(KEY_RESPONSE_LANGUAGE).asText(responseLanguage), update.path(KEY_REVIEW).asText(reviewBeforeSending), update.path(KEY_KEEP_DAYS).asInt(keepConversationsDays), newProvider, newBaseUrl, update.path(KEY_DATA_TYPE).asText(dataType), update.path(KEY_MAX_RUNNING).asInt(maxRunningQuestions), update.path(KEY_API_MODE).asText(apiMode));
    }

    /**
     * Where the API key is sent: Anthropic (its address does not come from the settings), or an
     * OpenAI-compatible provider at its base URL. Normalized as the constructor does.
     */
    static String endpoint(String provider, String baseUrl) {
        boolean openAi = PROVIDER_OPENAI.equalsIgnoreCase(provider == null ? "" : provider.trim());
        return openAi ? PROVIDER_OPENAI + ' ' + (baseUrl == null ? "" : baseUrl.trim().replaceAll("/+$", "")) : PROVIDER_ANTHROPIC;
    }

    void writeTo(ObjectNode node) {
        node.put("apiKeySet", !apiKey.isEmpty());
        node.put("apiKeyHint", hint(apiKey));
        node.put("adminApiKeySet", !adminApiKey.isEmpty());
        node.put("adminApiKeyHint", hint(adminApiKey));
        node.put(KEY_MODEL, model);
        node.put(KEY_EFFORT, effort);
        node.put(KEY_MAX_TOOL_CALLS, maxToolCalls);
        node.put(KEY_MASK_PATTERNS, maskPatterns);
        node.put(KEY_RESPONSE_LANGUAGE, responseLanguage);
        node.put(KEY_REVIEW, reviewBeforeSending);
        node.put(KEY_KEEP_DAYS, keepConversationsDays);
        node.put(KEY_PROVIDER, provider);
        node.put(KEY_BASE_URL, baseUrl);
        node.put(KEY_API_MODE, apiMode);
        node.put(KEY_DATA_TYPE, dataType);
        node.put(KEY_MAX_RUNNING, maxRunningQuestions);
        node.put("maskingOptional", maskingOptional());
        node.put("maskingChoiceKept", maskingChoiceKept());
    }

    /** Shortest key that gets a hint (its first 7 and last 4 characters); shorter keys would show too much of themselves. */
    static final int MIN_HINT_LENGTH = 32;

    /**
     * A hint to recognise the key by. Any user with "Use AI Assistant" can read it, so a key of
     * fewer than {@link #MIN_HINT_LENGTH} characters gets none (Anthropic and OpenAI keys are far longer).
     */
    static String hint(String key) {
        if (key.isEmpty()) {
            return "";
        }
        return key.length() >= MIN_HINT_LENGTH ? key.substring(0, 7) + "…" + key.substring(key.length() - 4) : "(not shown)";
    }

    private static String decrypt(String stored, Encryptor encryptor) {
        return blank(stored) ? "" : encryptor.decrypt(stored);
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }

    private static int parseInt(String s) {
        try {
            return Integer.parseInt(s.trim());
        } catch (RuntimeException e) {
            return 0;
        }
    }
}
