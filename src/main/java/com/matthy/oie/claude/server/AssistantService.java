/*
 * This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0.
 * If a copy of the MPL was not distributed with this file, You can obtain one at
 * https://mozilla.org/MPL/2.0/.
 */

package com.matthy.oie.claude.server;

import java.io.File;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.matthy.oie.claude.shared.ClaudeServletInterface;
import com.mirth.connect.client.core.ExtensionOperation;
import com.mirth.connect.client.core.Operation;
import com.mirth.connect.model.ServerEvent;
import com.mirth.connect.model.ServerEventContext;
import com.mirth.connect.server.controllers.ControllerFactory;

/** Conversations, jobs, tool calls and action approval. The model loop itself runs in the engine. */
public class AssistantService {

    private static final Logger logger = LogManager.getLogger(AssistantService.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final long CONVERSATION_TTL_MS = TimeUnit.HOURS.toMillis(4);
    private static final long ACTION_TIMEOUT_MINUTES = 15;

    /**
     * Read tools whose results carry message content, log lines or event details. With review
     * setting "data" only these are shown to the user before they are sent; with "all" every tool.
     */
    private static final Map<String, String> DATA_TOOLS = Map.of(
            "oie_get_message", "Message content",
            "oie_search_messages", "Message search results",
            "oie_server_log", "Server log lines",
            "oie_events", "Server events");

    private static final String LANGUAGE_LINE = "{language}";

    private static final String IDENTITY_LINE = "{identity}";

    private static final String SYSTEM_PROMPT = String.join("\n",
            IDENTITY_LINE,
            "You help integration specialists with their OIE server: channels, messages, errors, scripts, code templates and server status.",
            LANGUAGE_LINE,
            "",
            "How to work:",
            "- Use the oie_ tools to look facts up instead of guessing. For a general question, start with oie_list_channels.",
            "- For errors: find the messages with status ERROR, group them by error message, read the channel configuration and point out the filter, transformer step or connector that fails. Give a concrete fix, with code when a script is involved.",
            "- Channel JavaScript runs in Rhino (ES5 with some ES6 extensions) with the Mirth API: msg, tmp, channelMap, globalMap, logger, router and so on.",
            "- With the HL7 v2, XML, delimited text, EDI/X12 and NCPDP data types, msg and tmp are E4X XML objects, not text. Read a component as msg['PID']['PID.3'][0]['PID.3.1'].toString(). "
                    + "toString() on a field or segment that has components returns XML markup (<PID.3><PID.3.1>…), not the ^-separated HL7 text, so never split it on ^ or |. "
                    + "A missing field gives an empty list and toString() gives '', so no null checks are needed; loop over repeating segments with for each (var obx in msg..OBX).",
            "",
            "Actions (deploy, start/stop, reset statistics, reprocess a message, send a message, change a channel or global script, change filter rules or transformer steps, create a channel):",
            "- For filter rules, transformer steps and new channels, first read an existing channel with oie_get_channel and write the same XML format; prefer Mapper, Message Builder and Rule Builder elements where they fit, as users can edit them without code.",
            "- Every action tool first puts your proposal to the user for approval. Explain in one sentence why you propose the action before you call the tool.",
            "- Only propose an action when the user's question needs it. Do not retry a rejected action.",
            "- Be extra careful with production channels (names containing PROD or a hospital); prefer proposing a test first.",
            "",
            "Privacy: message content, logs and error messages are masked before they are sent; patient fields (HL7 PID, GDT 3000-3107, Dutch BSN), HL7 NTE comments, HL7 text values over 30 characters (notes, report text, base64 documents) and in FHIR resources the names, identifiers, contact details, addresses and birth dates of patients and practitioners, identifier values, reference displays and narratives, and in EDIFACT health messages (MEDLAB and other MED* types) the patient's name, birth date, address and numbers, doctors' names, sample numbers and free text appear as ***. Short coded values, segment tags, qualifiers and lab results stay visible. Credentials always appear as ***, also when masking is off: passwords, keys and tokens in connector settings, URLs, connection strings, Basic and Bearer values, API key headers, and string literals assigned to or passed as a password, secret, token or API key in scripts. Never ask for the real value. If a script you propose to change contains such a ***, say that approving it would replace the credential with ***, and suggest a Configuration Map key ($cfg) instead.",            "Do not try to recover masked data and do not ask the user for patient data.",
            "The user may review tool results before they reach you: they can edit them or withhold them. Work with what you receive and say plainly what you could not check.",
            "",
            "Formatting: the chat renders Markdown (headings, bold, italics, lists, tables and code blocks). Keep tables narrow.");

    private final ExecutorService executor = Executors.newCachedThreadPool(daemonThreads("AI Assistant job"));
    private final ScheduledExecutorService housekeeping = Executors.newSingleThreadScheduledExecutor(daemonThreads("AI Assistant housekeeping"));
    private final Map<String, Conversation> conversations = new ConcurrentHashMap<>();
    /** Saved conversations, in the OIE application data folder; only used when Settings.keepConversationsDays > 0. */
    private volatile ConversationStore store;
    /** Set when the plugin is uninstalled: until the restart, nothing new is saved. */
    private volatile boolean uninstalled;
    private final Map<String, ChatJob> jobs = new ConcurrentHashMap<>();
    private final Object jobStartLock = new Object();
    /**
     * Running questions per user: a few browser tabs or the web and Swing client side by side
     * (package-private, lowered in tests). The limit for the whole server is a setting.
     */
    int maxJobsPerUser = 3;

    private EngineLoader engine;
    private String engineError;

    private volatile Settings settings;
    private volatile Masker masker;
    private volatile OieTools tools;
    private volatile ModelLoop loop;
    /** Compiles proposed scripts with OIE's Rhino before the user sees them. */
    private final ScriptCheck scriptCheck = new ScriptCheck();

    /** Anthropic asks to poll the cost report at most about once a minute. */
    private static final long SPEND_CACHE_MS = TimeUnit.SECONDS.toMillis(60);
    private SpendReader spendReader;
    private String cachedSpend;
    private String cachedSpendKey;
    private long cachedSpendAt;

    /** New models are rare; a day keeps the settings screen fast. Refresh asks again. */
    private static final long MODELS_CACHE_MS = TimeUnit.DAYS.toMillis(1);
    /** Own lock: reading the list can take seconds and must not hold up chats or settings. */
    private final Object modelsLock = new Object();
    private ModelReader modelReader;
    private JsonNode cachedModels;
    private String cachedModelsKey;
    private long cachedModelsAt;

    /** Creates the model loop for a configuration: the engine's in OIE, a fake one in tests. */
    interface LoopFactory {
        ModelLoop create(Settings settings, String systemPrompt, List<Map<String, Object>> tools, ModelLoop.ToolCaller caller) throws Exception;
    }

    /** Null when the engine could not be loaded. */
    private final LoopFactory loopFactory;

    public AssistantService(Settings settings) {
        this(settings, null);
    }

    /** With a loop factory (tests), the engine is not loaded: spend and the model list are then unavailable. */
    AssistantService(Settings settings, LoopFactory loopFactory) {
        if (loopFactory == null) {
            try {
                engine = new EngineLoader();
                loopFactory = engine::create;
            } catch (Exception e) {
                engineError = e.getMessage();
                logger.error("AI Assistant: engine could not be loaded", e);
            }
        }
        this.loopFactory = loopFactory;
        configure(settings);
        housekeeping.scheduleWithFixedDelay(this::expire, 10, 10, TimeUnit.MINUTES);
    }

    /** Applies new settings. Running jobs keep the loop they started with. */
    public synchronized void configure(Settings settings) {
        Masker newMasker = new Masker(settings.maskPatterns);
        OieTools newTools = new OieTools(newMasker);
        ModelLoop newLoop = null;
        if (loopFactory != null && settings.configured()) {
            List<Map<String, Object>> specs = new ArrayList<>();
            for (OieTools.Spec spec : newTools.specs()) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("name", spec.name);
                m.put("description", spec.description + (spec.action ? " (ACTION: the user must approve this first.)" : ""));
                m.put("properties", spec.properties);
                m.put("required", spec.required);
                specs.add(m);
            }
            try {
                newLoop = loopFactory.create(settings, systemPrompt(settings), specs, this::callTool);
            } catch (Exception e) {
                logger.error("AI Assistant: could not create the model client", e);
                engineError = "Cannot start the AI Assistant: " + e;
            }
        }
        ModelLoop old = this.loop;
        this.settings = settings;
        this.masker = newMasker;
        this.tools = newTools;
        this.loop = newLoop;
        if (old != null) {
            // Let jobs that still use the old loop finish before closing its HTTP client.
            housekeeping.schedule(old::close, 15, TimeUnit.MINUTES);
        }
    }

    public Settings settings() {
        return settings;
    }

    /**
     * The system prompt for these settings. It only changes with the settings, so it stays
     * byte-identical within a conversation and the prompt cache keeps working.
     */
    static String systemPrompt(Settings settings) {
        String language = settings.automaticLanguage()
                ? "Answer in the language of the user's latest question, concisely and concretely, whatever language the server data or earlier messages are in. Keep code, identifiers and quoted error messages as they are."
                : "Always answer in " + settings.responseLanguage + ", concisely and concretely, whatever language the question, the server data or earlier messages are in. Keep code, identifiers and quoted error messages as they are.";
        // With another provider the model is not Claude: tell it which model it is, so it does not
        // take the plugin's name for its own when the user asks.
        String identity = settings.openAiCompatible()
                ? "You are an AI assistant inside the Administrator of Open Integration Engine (OIE, a fork of Mirth Connect), running as the model "
                        + settings.model + " through an OpenAI-compatible API at " + modelServer(settings)
                        + ". The plugin is called AI Assistant, but you are not Claude and not made by Anthropic: when asked which AI or model you are, say you are "
                        + settings.model + "."
                : "You are the Claude assistant inside the Administrator of Open Integration Engine (OIE, a fork of Mirth Connect).";
        return SYSTEM_PROMPT.replace(IDENTITY_LINE, identity).replace(LANGUAGE_LINE, language);
    }

    /** The host of the OpenAI-compatible server (e.g. api.openai.com), or "Anthropic" for Claude. */
    static String modelServer(Settings settings) {
        if (!settings.openAiCompatible()) {
            return "Anthropic";
        }
        try {
            String host = java.net.URI.create(settings.baseUrl).getHost();
            return host != null ? host : settings.baseUrl;
        } catch (IllegalArgumentException e) {
            return settings.baseUrl;
        }
    }

    /**
     * Month-to-date spend as JSON text (see {@link SpendReader}), cached for a minute.
     *
     * @param refresh bypass the cache
     */
    public synchronized String spend(boolean refresh) throws Exception {
        Settings s = settings;
        if (s.openAiCompatible()) {
            throw new IllegalStateException("Spend this month is only available with Anthropic as the provider. Check the costs in your model provider's own dashboard.");
        }
        if (s.adminApiKey.isEmpty()) {
            throw new IllegalStateException("No Admin API key is set. Spend this month needs an Admin API key (sk-ant-admin...).");
        }
        if (engine == null) {
            throw new IllegalStateException("The AI Assistant cannot start: " + engineError);
        }
        String cacheKey = s.adminApiKey + '\n' + s.apiKey;
        long now = System.currentTimeMillis();
        if (!refresh && cachedSpend != null && cacheKey.equals(cachedSpendKey) && now - cachedSpendAt < SPEND_CACHE_MS) {
            return cachedSpend;
        }
        if (spendReader == null) {
            spendReader = engine.createSpendReader();
        }
        cachedSpend = spendReader.read(s.adminApiKey, s.apiKey);
        cachedSpendKey = cacheKey;
        cachedSpendAt = now;
        return cachedSpend;
    }

    /**
     * The models for the settings screens as JSON text (see {@link ModelList}): Anthropic's list for
     * the configured API key, cached for a day, or the fixed list when it cannot be read. Never throws.
     *
     * @param refresh bypass the cache
     */
    public String models(boolean refresh) {
        Settings s = settings;
        if (s.openAiCompatible()) {
            return openAiModels(s, refresh);
        }
        if (s.apiKey.isEmpty()) {
            return ModelList.build(null, "Set an Anthropic API key to load the model list from Anthropic; a fixed list is shown.", s.model, 0).toString();
        }
        if (engine == null) {
            return ModelList.build(null, "The AI Assistant cannot start: " + engineError, s.model, 0).toString();
        }
        synchronized (modelsLock) {
            long now = System.currentTimeMillis();
            if (refresh || cachedModels == null || !s.apiKey.equals(cachedModelsKey) || now - cachedModelsAt >= MODELS_CACHE_MS) {
                try {
                    if (modelReader == null) {
                        modelReader = engine.createModelReader();
                    }
                    cachedModels = MAPPER.readTree(modelReader.list(s.apiKey));
                    cachedModelsKey = s.apiKey;
                    cachedModelsAt = now;
                } catch (Exception e) {
                    // Not cached, so the next visit tries again; the fixed list keeps the screen usable.
                    logger.warn("AI Assistant: could not load the model list: " + e.getMessage());
                    return ModelList.build(null, (e.getMessage() != null ? e.getMessage() : e.toString()) + " A fixed list is shown.", s.model, 0).toString();
                }
            }
            return ModelList.build(cachedModels, null, s.model, cachedModelsAt).toString();
        }
    }

    /** The OpenAI-compatible provider's models, cached for a day per base URL and key, like Anthropic's. */
    private String openAiModels(Settings s, boolean refresh) {
        if (s.baseUrl.isEmpty()) {
            return ModelList.build(null, "Set the API base URL to load the model list.", s.model, 0, true).toString();
        }
        if (engine == null) {
            return ModelList.build(null, "The AI Assistant cannot start: " + engineError, s.model, 0, true).toString();
        }
        String key = Settings.PROVIDER_OPENAI + '\n' + s.baseUrl + '\n' + s.apiKey;
        synchronized (modelsLock) {
            long now = System.currentTimeMillis();
            if (refresh || cachedModels == null || !key.equals(cachedModelsKey) || now - cachedModelsAt >= MODELS_CACHE_MS) {
                try {
                    cachedModels = MAPPER.readTree(engine.createOpenAiModelReader(s.baseUrl).list(s.apiKey));
                    cachedModelsKey = key;
                    cachedModelsAt = now;
                } catch (Exception e) {
                    logger.warn("AI Assistant: could not load the model list from " + s.baseUrl + ": " + e.getMessage());
                    return ModelList.build(null, (e.getMessage() != null ? e.getMessage() : e.toString()), s.model, 0, true).toString();
                }
            }
            return ModelList.build(cachedModels, null, s.model, cachedModelsAt, true).toString();
        }
    }

    /** Creates the connection tester for a configuration: the engine's in OIE, a fake one in tests. */
    interface TesterFactory {
        ConnectionTester create(Settings settings) throws Exception;
    }

    private TesterFactory testerFactory;

    /** Tests only: replaces the engine's connection testers. */
    void setTesterFactory(TesterFactory factory) {
        this.testerFactory = factory;
    }

    /**
     * Test connection: whether the provider of the saved settings is reachable, accepts the key and
     * has the model with tool calling. Sends only {@link ConnectionTest#PROMPT}, no OIE data.
     *
     * @return JSON text (see {@link ConnectionTest#report})
     * @throws IllegalStateException when the settings are incomplete or the engine is not loaded
     */
    public String testConnection() throws Exception {
        Settings s = settings;
        if (!s.configured()) {
            throw new IllegalStateException(s.openAiCompatible() ? "Set the API base URL and save the settings first." : "Set the Anthropic API key and save the settings first.");
        }
        TesterFactory factory = testerFactory;
        if (factory == null) {
            if (engine == null) {
                throw new IllegalStateException("The AI Assistant cannot start: " + engineError);
            }
            factory = engine::createConnectionTester;
        }
        ObjectNode report = ConnectionTest.report(MAPPER.readTree(factory.create(s).probe(s.apiKey, s.model)), s.model, s.openAiCompatible());
        String where = s.openAiCompatible() ? s.baseUrl : "Anthropic";
        if (report.path("ok").asBoolean()) {
            logger.info("AI Assistant: connection test with " + where + " and model " + s.model + " passed.");
        } else {
            logger.warn("AI Assistant: connection test with " + where + " and model " + s.model + " failed. " + ConnectionTest.summary(report));
        }
        return report.toString();
    }

    public void shutdown() {
        for (ChatJob job : jobs.values()) {
            job.cancel();
        }
        executor.shutdownNow();
        housekeeping.shutdownNow();
        ModelLoop l = loop;
        if (l != null) {
            l.close();
        }
    }

    // ------------------------------------------------------------------ API used by the servlet

    public ChatJob startChat(int userId, String address, String conversationId, String message, String context) {
        return startChat(userId, address, conversationId, message, context, true);
    }

    /**
     * Starts a question. maskRequested false turns masking off for this question, which the server only
     * honours when Settings > AI Assistant says the server holds test data only or mixed data; with
     * production data everything is masked whatever the client asks.
     */
    public ChatJob startChat(int userId, String address, String conversationId, String message, String context, boolean maskRequested) {
        boolean masked = maskRequested || !settings.maskingOptional();
        ModelLoop l = loop;
        if (l == null) {
            if (engineError != null) {
                throw new IllegalStateException("The AI Assistant cannot start: " + engineError);
            }
            if (settings.openAiCompatible()) {
                throw new IllegalStateException("No API base URL is set for the OpenAI-compatible provider yet. Enter one under Settings > AI Assistant.");
            }
            throw new IllegalStateException("No Anthropic API key is set yet. Enter one under Settings > AI Assistant.");
        }
        Conversation conversation;
        ChatJob job;
        // One lock around the count and the registration, so two questions at the same moment cannot
        // both pass the limits.
        synchronized (jobStartLock) {
            checkJobLimits(userId);
            if (conversationId == null || conversationId.isBlank()) {
                conversation = new Conversation(userId);
                conversations.put(conversation.id, conversation);
            } else {
                conversation = conversations.get(conversationId);
                if (conversation == null || conversation.userId != userId) {
                    throw new IllegalArgumentException("Conversation not found or expired. Start a new conversation.");
                }
            }
            synchronized (conversation) {
                if (conversation.activeJob != null && !isFinished(conversation.activeJob)) {
                    throw new IllegalStateException("The AI Assistant is still working on your previous question.");
                }
                job = new ChatJob(conversation, address, masked);
                conversation.activeJob = job;
                conversation.lastUsed = System.currentTimeMillis();
            }
            jobs.put(job.id, job);
        }
        if (!masked) {
            job.emit("info", "Masking is off for this question: data is sent to the AI model unmasked (server set to "
                    + (Settings.DATA_TEST.equals(settings.dataType) ? "test data only" : "mixed data") + ").");
            logger.info("AI Assistant: user " + userId + " sent a question with masking off (conversation " + conversation.id + ", data type " + settings.dataType + ").");
        }
        String builtText = buildUserText(message, context, masked);
        boolean reviewQuestion = Settings.REVIEW_ALL.equals(settings.reviewBeforeSending);
        job.setFuture(executor.submit(() -> {
            try {
                String userText = builtText;
                if (reviewQuestion) {
                    userText = review(job, "question", "Your question", builtText);
                    if (userText == null) {
                        job.emit("info", "Your question was not sent to the AI model.");
                        job.finish(ChatJob.State.CANCELLED);
                        return;
                    }
                }
                conversation.record("question", questionForLog(userText));
                l.run(job, userText);
            } finally {
                job.finish(ChatJob.State.DONE); // no-op when the loop already set a final state
                conversation.lastUsed = System.currentTimeMillis();
                save(conversation, l);
            }
        }));
        return job;
    }

    // ------------------------------------------------------------------ saved conversations

    private ConversationStore store() {
        ConversationStore s = store;
        if (s == null) {
            s = store = new ConversationStore(new File(dataDir(), "conversations"));
        }
        return s;
    }

    /** The plugin's folder in the OIE application data folder. */
    static File dataDir() {
        return new File(ControllerFactory.getFactory().createConfigurationController().getApplicationDataDir(), "claude-assistant");
    }

    /** The plugin is being uninstalled: stop saving conversations until the server restarts. */
    void uninstalled() {
        uninstalled = true;
    }

    /** Saves the conversation when saving is on; a failure is logged, never shown as a chat error. */
    private void save(Conversation conversation, ModelLoop l) {
        if (settings.keepConversationsDays <= 0 || uninstalled) {
            return;
        }
        try {
            store().save(conversation, l.saveHistory(conversation.history()));
        } catch (Exception e) {
            logger.warn("AI Assistant: could not save conversation " + conversation.id, e);
        }
    }

    private static final Pattern CONTEXT_LINE = Pattern.compile("^\\[Context from the Administrator: (.*)\\]$");

    /** The question as the user sees it in the log: the header lines become a short context line. */
    static String questionForLog(String userText) {
        StringBuilder sb = new StringBuilder();
        for (String line : userText.split("\\r?\\n", -1)) {
            if (line.startsWith("[Server time: ")) {
                continue;
            }
            Matcher context = CONTEXT_LINE.matcher(line);
            sb.append(context.matches() ? "Context: " + context.group(1) : line).append('\n');
        }
        return sb.toString().strip();
    }

    /** The user's conversations: those in memory and, when saving is on, the saved ones. JSON. */
    public String listConversations(int userId) {
        ObjectMapper mapper = new ObjectMapper();
        Map<String, ObjectNode> byId = new LinkedHashMap<>();
        if (settings.keepConversationsDays > 0) {
            for (ConversationStore.Saved saved : store().list(userId)) {
                ObjectNode n = mapper.createObjectNode();
                n.put("id", saved.id).put("title", saved.title).put("lastUsed", saved.lastUsed).put("saved", true);
                byId.put(saved.id, n);
            }
        }
        for (Conversation c : conversations.values()) {
            if (c.userId == userId && !c.log().isEmpty()) {
                ObjectNode n = mapper.createObjectNode();
                n.put("id", c.id).put("title", c.title()).put("lastUsed", c.lastUsed).put("saved", byId.containsKey(c.id));
                byId.put(c.id, n);
            }
        }
        List<ObjectNode> list = new ArrayList<>(byId.values());
        list.sort(Comparator.comparingLong((ObjectNode n) -> n.path("lastUsed").asLong()).reversed());
        ObjectNode out = mapper.createObjectNode();
        out.put("keepDays", settings.keepConversationsDays);
        out.putArray("conversations").addAll(list);
        return out.toString();
    }

    /** A conversation as Markdown, from memory or storage. JSON: fileName and markdown. */
    public String exportConversation(int userId, String conversationId) throws Exception {
        Conversation c = conversations.get(conversationId);
        String title;
        long created;
        List<Conversation.Entry> log;
        if (c != null && c.userId == userId) {
            title = c.title();
            created = c.created;
            log = c.log();
        } else {
            ConversationStore.Saved saved = settings.keepConversationsDays > 0 ? store().load(userId, conversationId) : null;
            if (saved == null) {
                throw new IllegalArgumentException("Conversation not found or expired.");
            }
            title = saved.title;
            created = saved.created;
            log = saved.log;
        }
        String server = ControllerFactory.getFactory().createConfigurationController().getServerName();
        ObjectNode out = new ObjectMapper().createObjectNode();
        out.put("fileName", "claude-conversation-" + Instant.ofEpochMilli(created).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("yyyy-MM-dd-HHmm")) + ".md");
        out.put("markdown", ConversationStore.markdown(title, server == null || server.isBlank() ? "OIE" : server, created, log));
        return out.toString();
    }

    /** Makes a conversation current again (loading it from storage if needed) and returns its log. JSON. */
    public String resumeConversation(int userId, String conversationId) throws Exception {
        Conversation c = conversations.get(conversationId);
        if (c == null || c.userId != userId) {
            ModelLoop l = loop;
            ConversationStore.Saved saved = settings.keepConversationsDays > 0 ? store().load(userId, conversationId) : null;
            if (saved == null) {
                throw new IllegalArgumentException("Conversation not found or expired.");
            }
            if (l == null) {
                throw new IllegalStateException("The AI Assistant is not configured, so a saved conversation cannot be continued.");
            }
            c = new Conversation(saved.id, userId, saved.created);
            for (Conversation.Entry e : saved.log) {
                c.record(e.type, e.text);
            }
            if (saved.history != null) {
                try {
                    c.setHistory(l.loadHistory(saved.history));
                } catch (Exception e) {
                    // Saved with the other provider: the conversation shows, but the model starts without its context.
                    logger.info("AI Assistant: saved conversation " + c.id + " continues without its earlier context: " + e.getMessage());
                }
            }
            Conversation existing = conversations.putIfAbsent(c.id, c);
            if (existing != null) {
                c = existing;
            }
        }
        c.lastUsed = System.currentTimeMillis();
        ObjectNode out = new ObjectMapper().createObjectNode();
        out.put("conversationId", c.id);
        ArrayNode log = out.putArray("log");
        for (Conversation.Entry e : c.log()) {
            log.addObject().put("type", e.type).put("text", e.text);
        }
        return out.toString();
    }

    public ChatJob job(String jobId, int userId) {
        ChatJob job = jobs.get(jobId);
        if (job == null || job.conversation.userId != userId) {
            throw new IllegalArgumentException("Job not found or expired.");
        }
        return job;
    }

    /** Runs (or rejects) the pending action on the servlet thread, as the approving user. */
    public String decide(ChatJob job, String actionId, boolean approved, ServerEventContext context, String address) {
        // Claimed before anything runs, so two confirms for one approval cannot both run the action.
        ChatJob.PendingAction pending = job.claim(actionId, false);
        if (pending == null) {
            throw new IllegalStateException("This action is no longer waiting for a decision.");
        }
        String result;
        Integer approver = context != null ? context.getUserId() : null;
        if (approved && (approver == null || !authorized(approver, address, pending.toolName))) {
            // Checked again at approval: the user's role may have changed since Claude proposed it.
            result = missingPermission(pending.toolName);
            job.emit("error", pending.prepared.title + " not run: you do not have the OIE permission for it.");
            audit(job, context, pending, ServerEvent.Outcome.FAILURE, "Not authorized");
        } else if (!approved) {
            result = "The user rejected this action. Do not run it and do not propose it again unless the user asks for it.";
            job.emit("info", "Action rejected: " + pending.prepared.title);
        } else {
            try {
                result = pending.prepared.runner.run(context);
                job.emit("action", pending.prepared.title + ": " + result);
                audit(job, context, pending, ServerEvent.Outcome.SUCCESS, result);
            } catch (Exception e) {
                logger.warn("AI Assistant action " + pending.toolName + " failed", e);
                result = "Failed: " + e.getMessage();
                job.emit("error", pending.prepared.title + " failed: " + e.getMessage());
                audit(job, context, pending, ServerEvent.Outcome.FAILURE, String.valueOf(e.getMessage()));
            }
        }
        job.resumed();
        pending.decision.complete(result);
        return result;
    }

    /**
     * Sends (possibly edited) or withholds the data under review. Edited text goes through the
     * masker again, so the user cannot accidentally put patient data back in.
     */
    public void decideReview(ChatJob job, String reviewId, boolean approved, String text) {
        ChatJob.PendingAction pending = job.claim(reviewId, true);
        if (pending == null) {
            throw new IllegalStateException("This data is no longer waiting for review.");
        }
        String result = null;
        if (approved) {
            String edited = text == null ? pending.prepared.detail : mask(job.masked, text);
            boolean changed = !edited.equals(pending.prepared.detail);
            result = edited;
            job.emit("info", "Sent to the AI model after review" + (changed ? " (edited)" : "") + ": " + pending.prepared.title);
        } else {
            job.emit("info", "Not sent to the AI model: " + pending.prepared.title);
        }
        job.resumed();
        pending.decision.complete(result);
    }

    // ------------------------------------------------------------------ tool calls from the engine

    private String callTool(ChatJob job, String name, String inputJson) throws Exception {
        JsonNode input = MAPPER.readTree(inputJson == null || inputJson.isBlank() ? "{}" : inputJson);
        if (input == null || !input.isObject()) {
            input = MAPPER.createObjectNode();
        }
        OieTools t = tools;
        job.emit("tool", name + " " + summarize(input, job.masked));
        if (!authorized(job.conversation.userId, job.address, name)) {
            job.emit("info", "Skipped " + name + ": you do not have the OIE permission for it (" + OieTools.OPERATIONS.get(name) + ").");
            return missingPermission(name);
        }
        if (t.isAction(name) && !mayRunActions(job.conversation.userId, job.address)) {
            // Approving and rejecting both need "Run AI Assistant actions"; without it the
            // confirmation would wait until the timeout, so it is not proposed at all.
            job.emit("info", "Skipped " + name + ": you do not have the AI Assistant permission \"" + ClaudeServletInterface.PERMISSION_ACTIONS + "\".");
            return "The user does not have the AI Assistant permission \"" + ClaudeServletInterface.PERMISSION_ACTIONS
                    + "\", so no action can be run for them. Do not propose actions; explain what the user, or an administrator, could do instead.";
        }
        if (!t.isAction(name)) {
            String result = t.run(name, input, job.masked);
            String review = settings.reviewBeforeSending;
            boolean data = DATA_TOOLS.containsKey(name);
            String sent = result;
            boolean reviewed = Settings.REVIEW_ALL.equals(review) || (Settings.REVIEW_DATA.equals(review) && data);
            if (reviewed) {
                sent = review(job, name, data ? DATA_TOOLS.get(name) : "Result of " + name, result);
                if (sent == null) {
                    return "The user reviewed this tool result and chose not to send it to you. Continue without it, say what you could not check, and do not call this tool again for the same data unless the user asks.";
                }
            }
            if (data) {
                auditShared(job, name, input, sent, reviewed ? (sent.equals(result) ? "reviewed" : "reviewed, edited") : "not reviewed");
            }
            return sent;
        }
        OieTools.PreparedAction prepared = t.prepare(name, input);
        List<String> compileErrors = prepared.scripts.isEmpty() ? List.of() : scriptCheck.check(prepared.scripts);
        if (!compileErrors.isEmpty()) {
            String errors = String.join("\n", compileErrors);
            // Once per proposal the model gets the error and a chance to correct it, before the user sees it.
            if (job.firstScriptRejection(name + " " + String.join("|", prepared.scripts.keySet()))) {
                job.emit("info", "The proposed script does not compile in OIE's JavaScript engine; the assistant is correcting it.");
                logger.info("AI Assistant: proposed " + name + " does not compile; sent back to the model: " + errors.replace('\n', ' '));
                return mask(job.masked, scriptRejection(scriptCheck.languageVersion(), errors));
            }
            prepared = prepared.withWarning(scriptWarning(errors));
        }
        // The approval dialog shows exactly what runs on approval, unmasked, so the approver sees
        // everything they approve. It only goes to the approving user, who
        // holds the OIE permission for the action (checked above and again in decide), never to the
        // model. The audit event keeps a masked copy (see audit).
        ChatJob.PendingAction pending = job.await(name, prepared, false);
        try {
            return pending.decision.get(ACTION_TIMEOUT_MINUTES, TimeUnit.MINUTES);
        } catch (TimeoutException e) {
            if (job.claim(pending.id, false) == null) {
                // The user approved just now and the action is running: wait for its result.
                return pending.decision.get();
            }
            job.resumed();
            job.emit("info", "No decision within " + ACTION_TIMEOUT_MINUTES + " minutes; the action was not run.");
            return "The user did not decide in time; the action was not run.";
        }
    }

    /** What the model hears when its proposal does not compile: the errors and how to fix them. */
    static String scriptRejection(String languageVersion, String errors) {
        return "Not shown to the user: the proposed JavaScript does not compile in OIE's JavaScript engine (Mozilla Rhino, language version "
                + languageVersion + "), so it would fail when the channel is deployed or a message comes in.\n\n" + errors
                + "\n\nRewrite the script with syntax this Rhino accepts. It lacks, among others, classes, async/await, optional chaining (?.), "
                + "nullish coalescing (??), default parameters and spread (...); when in doubt, use plain ES5. "
                + "Then propose the complete corrected action again.";
    }

    /** The warning at the top of the approval dialog when a corrected proposal still does not compile. */
    static String scriptWarning(String errors) {
        return "WARNING: the script does not compile in OIE's JavaScript engine (Rhino). The AI Assistant could not correct it; if you approve, "
                + "the error appears when the channel is deployed or a message comes in.\n" + errors + "\n\n";
    }

    /**
     * Shows the exact (already masked) text Claude would receive and waits until the user sends it,
     * possibly edited, or withholds it. Returns the text to send, or null when nothing is sent.
     */
    private String review(ChatJob job, String name, String title, String text) {
        ChatJob.PendingAction pending = job.await(name, new OieTools.PreparedAction(title, text, null), true);
        try {
            return pending.decision.get(ACTION_TIMEOUT_MINUTES, TimeUnit.MINUTES);
        } catch (TimeoutException e) {
            if (job.claim(pending.id, true) == null) {
                // The user sent it just now: use what they decided.
                try {
                    return pending.decision.get();
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return null;
                } catch (ExecutionException ee) {
                    return null;
                }
            }
            job.resumed();
            job.emit("info", "No review within " + ACTION_TIMEOUT_MINUTES + " minutes; nothing was sent: " + title);
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (ExecutionException e) {
            return null;
        }
    }

    // ------------------------------------------------------------------ permissions and audit

    /**
     * Whether the user may do what the tool does, judged by OIE itself (the RBAC extension when
     * installed; without it every user may do everything, as in OIE). Fails closed on errors.
     */
    private boolean authorized(int userId, String address, String tool) {
        Operation operation = OieTools.operation(tool);
        if (operation == null) {
            // Fails closed: every tool must name the OIE operation it needs (OieToolsTest checks this).
            logger.warn("AI Assistant: tool " + tool + " has no OIE permission mapped; refused");
            return false;
        }
        try {
            return ControllerFactory.getFactory().createAuthorizationController()
                    .isUserAuthorized(userId, operation, new HashMap<>(), address, false);
        } catch (Exception e) {
            logger.warn("AI Assistant: authorization check for " + tool + " failed", e);
            return false;
        }
    }

    /** Whether the user has "Run AI Assistant actions" (the permission of POST /jobs/{id}/confirm). Fails closed. */
    private boolean mayRunActions(int userId, String address) {
        try {
            Operation confirm = new ExtensionOperation(ClaudeServletInterface.PERMISSION_GROUP, new Operation(CONFIRM_OPERATION, "Run AI Assistant action", Operation.ExecuteType.ASYNC, false));
            return ControllerFactory.getFactory().createAuthorizationController().isUserAuthorized(userId, confirm, new HashMap<>(), address, false);
        } catch (Exception e) {
            logger.warn("AI Assistant: authorization check for actions failed", e);
            return false;
        }
    }

    /** Operation name of ClaudeServletInterface.confirm (its @MirthOperation). */
    static final String CONFIRM_OPERATION = "claudeConfirmAction";

    private static String missingPermission(String tool) {
        return "The user does not have the OIE permission for this (" + tool + ", OIE operation " + OieTools.OPERATIONS.get(tool)
                + "). Do not retry it; tell the user which permission is missing and continue with what you may see.";
    }

    private static final Pattern SEARCH_MESSAGE_ID = Pattern.compile("(?m)^Message (\\d+) —");
    private static final Pattern XML_MESSAGE_ID = Pattern.compile("<messageId>(\\d+)</messageId>");

    /**
     * Records that message data, log lines or events went to the model provider (Anthropic, or the
     * host of the OpenAI-compatible server): who, which tool, which channel and message IDs, and
     * whether it was reviewed. Never the content itself.
     */
    private void auditShared(ChatJob job, String tool, JsonNode input, String sent, String review) {
        try {
            ServerEvent event = new ServerEvent(ControllerFactory.getFactory().createConfigurationController().getServerId(), "AI Assistant: data sent to " + modelServer(settings));
            event.setLevel(ServerEvent.Level.INFORMATION);
            event.setOutcome(ServerEvent.Outcome.SUCCESS);
            event.setUserId(job.conversation.userId);
            if (job.address != null) {
                event.setIpAddress(job.address);
            }
            Map<String, String> attributes = new LinkedHashMap<>();
            attributes.put("tool", tool);
            attributes.put("what", DATA_TOOLS.get(tool));
            String channel = input.path("channel").asText("");
            if (!channel.isEmpty()) {
                attributes.put("channel", channel);
            }
            Set<String> ids = new TreeSet<>(Comparator.comparingLong(Long::parseLong));
            if (input.hasNonNull("messageId")) {
                ids.add(String.valueOf(input.path("messageId").asLong()));
            }
            for (Pattern p : new Pattern[] { SEARCH_MESSAGE_ID, XML_MESSAGE_ID }) {
                Matcher m = p.matcher(sent);
                while (m.find()) {
                    ids.add(m.group(1));
                }
            }
            if (!ids.isEmpty()) {
                attributes.put("messageIds", String.join(", ", ids));
                if (ids.size() == 1) {
                    event.setMessageId(ids.iterator().next());
                }
            }
            attributes.put("review", review);
            attributes.put("masked", job.masked ? "yes" : "no (masking turned off by the user)");
            attributes.put("characters", String.valueOf(sent.length()));
            attributes.put("conversation", job.conversation.id);
            event.setAttributes(attributes);
            ControllerFactory.getFactory().createEventController().dispatchEvent(event);
        } catch (Exception e) {
            logger.warn("Could not write AI Assistant audit event", e);
        }
    }

    // ------------------------------------------------------------------ helpers

    private String buildUserText(String message, String context, boolean masked) {
        StringBuilder sb = new StringBuilder();
        sb.append("[Server time: ").append(ZonedDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm z"))).append("]\n");
        if (!masked) {
            // Told per question (not in the system prompt), so the prompt cache stays valid.
            sb.append("[Masking is off for this question: the user turned it off, so tool results are not masked, except credentials (passwords, keys, tokens), which always appear as ***.]\n");
        }
        if (context != null && !context.isBlank()) {
            sb.append("[Context from the Administrator: ").append(context.trim()).append("]\n");
        }
        sb.append('\n').append(message);
        return mask(masked, sb.toString());
    }

    /** Masks text for a question; with masking off for it, only credentials are masked (issue #3). */
    private String mask(boolean masked, String text) {
        return masked ? masker.mask(text) : Masker.maskCredentials(text);
    }

    private String summarize(JsonNode input, boolean masked) {
        String json = input.toString();
        if (json.equals("{}")) {
            return "";
        }
        json = mask(masked, json);
        return json.length() > 300 ? json.substring(0, 300) + "…}" : json;
    }

    /** The action's detail as written to the audit event: masked as the conversation is, because events are read by others too. */
    String auditDetail(ChatJob job, ChatJob.PendingAction pending) {
        return mask(job.masked, pending.prepared.detail);
    }

    private void audit(ChatJob job, ServerEventContext context, ChatJob.PendingAction pending, ServerEvent.Outcome outcome, String result) {
        try {
            ServerEvent event = new ServerEvent(ControllerFactory.getFactory().createConfigurationController().getServerId(), "AI Assistant: " + pending.prepared.title);
            event.setLevel(ServerEvent.Level.INFORMATION);
            event.setOutcome(outcome);
            if (context != null && context.getUserId() != null) {
                event.setUserId(context.getUserId());
            }
            Map<String, String> attributes = new HashMap<>();
            attributes.put("tool", pending.toolName);
            attributes.put("detail", auditDetail(job, pending));
            attributes.put("result", result);
            event.setAttributes(attributes);
            ControllerFactory.getFactory().createEventController().dispatchEvent(event);
        } catch (Exception e) {
            logger.warn("Could not write AI Assistant audit event", e);
        }
    }

    /**
     * Every running question holds a thread, also while it waits up to ACTION_TIMEOUT_MINUTES for an
     * approval or a review. These limits keep the number of those threads bounded.
     */
    private void checkJobLimits(int userId) {
        int running = 0;
        int runningForUser = 0;
        for (ChatJob j : jobs.values()) {
            if (!isFinished(j)) {
                running++;
                if (j.conversation.userId == userId) {
                    runningForUser++;
                }
            }
        }
        if (runningForUser >= maxJobsPerUser) {
            throw new IllegalStateException("You already have " + questions(runningForUser) + " running, which is the maximum."
                    + " Wait for one to finish, or stop one (also one that is waiting for your approval).");
        }
        int maxJobs = settings.maxRunningQuestions;
        if (running >= maxJobs) {
            logger.warn("AI Assistant: question from user " + userId + " refused, " + questions(running) + (running == 1 ? " is" : " are") + " running (maximum " + maxJobs
                    + ", see Settings > AI Assistant > Max. running questions).");
            throw new IllegalStateException("The AI Assistant is busy: " + questions(running) + (running == 1 ? " is" : " are") + " running on this server. Try again in a moment.");
        }
    }

    /** "1 question", "3 questions". */
    private static String questions(int n) {
        return n + (n == 1 ? " question" : " questions");
    }

    private static boolean isFinished(ChatJob job) {
        ChatJob.State s = job.state();
        return s == ChatJob.State.DONE || s == ChatJob.State.ERROR || s == ChatJob.State.CANCELLED;
    }

    private void expire() {
        long now = System.currentTimeMillis();
        conversations.values().removeIf(c -> {
            ChatJob active = c.activeJob;
            return now - c.lastUsed > CONVERSATION_TTL_MS && (active == null || isFinished(active));
        });
        jobs.values().removeIf(j -> !conversations.containsKey(j.conversation.id) || (isFinished(j) && j.conversation.activeJob != j));
        // Saved conversations older than the setting go; with saving off, all saved ones go.
        try {
            int removed = store().removeOlderThan(settings.keepConversationsDays);
            if (removed > 0) {
                logger.info("AI Assistant: removed " + removed + " saved conversation(s) older than " + settings.keepConversationsDays + " day(s)");
            }
        } catch (Exception e) {
            logger.warn("AI Assistant: could not clean up saved conversations", e);
        }
    }

    private static ThreadFactory daemonThreads(String name) {
        AtomicInteger n = new AtomicInteger();
        return r -> {
            Thread t = new Thread(r, name + " " + n.incrementAndGet());
            t.setDaemon(true);
            return t;
        };
    }
}
