/*
 * This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0.
 * If a copy of the MPL was not distributed with this file, You can obtain one at
 * https://mozilla.org/MPL/2.0/.
 */

package com.matthy.oie.claude.client;

import java.awt.Color;
import java.awt.Component;
import java.awt.Desktop;
import java.awt.FlowLayout;
import java.awt.Font;
import java.net.URI;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.Map;

import javax.swing.Box;
import javax.swing.DefaultListCellRenderer;
import javax.swing.JList;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JPasswordField;
import javax.swing.JScrollPane;
import javax.swing.JSeparator;
import javax.swing.JSpinner;
import javax.swing.JTextArea;
import javax.swing.SpinnerNumberModel;
import javax.swing.SwingWorker;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mirth.connect.client.ui.AbstractSettingsPanel;
import com.mirth.connect.client.ui.PlatformUI;

import net.miginfocom.swing.MigLayout;

/**
 * Settings > AI Assistant: API keys, model, effort, tool-call limit, extra mask patterns, and
 * this month's spend from the Anthropic Cost API.
 */
public class ClaudeSettingsPanel extends AbstractSettingsPanel {

    private static final String[] EFFORTS = { "low", "medium", "high", "xhigh", "max" };
    /** Stored values (English names, used in the system prompt), shown with their own name. */
    private static final String[] LANGUAGES = { "Automatic", "English", "Dutch", "German", "French", "Spanish", "Italian", "Portuguese", "Polish", "Swedish", "Danish", "Norwegian", "Finnish" };
    private static final String[] LANGUAGE_LABELS = { "Automatic (language of the question)", "English", "Nederlands (Dutch)", "Deutsch (German)", "Français (French)", "Español (Spanish)",
            "Italiano (Italian)", "Português (Portuguese)", "Polski (Polish)", "Svenska (Swedish)", "Dansk (Danish)", "Norsk (Norwegian)", "Suomi (Finnish)" };
    /** Stored values of "Review before sending" and their labels. */
    private static final String[] REVIEWS = { "data", "all", "off" };
    /** Stored values of "Data on this server" and their labels; production is the default. */
    static final String[] DATA_TYPES = { "production", "mixed", "test" };
    static final String[] DATA_TYPE_LABELS = { "Production data only (always masked)", "Mixed data (masking can be turned off per conversation)", "Test data only (masking can be turned off)" };
    private static final String[] REVIEW_LABELS ={ "Message content, logs and events (recommended)", "Everything, including my question", "Off (send without review)" };
    /** The credit balance has no API, so the tab links to the provider's billing page instead. */
    static final String ANTHROPIC_BILLING_URL = "https://platform.claude.com/settings/billing";
    static final String OPENAI_BILLING_URL = "https://platform.openai.com/settings/organization/billing/overview";

    /** The provider's billing page: Anthropic's, OpenAI's for api.openai.com, or null for other servers (e.g. Ollama). */
    static String billingUrl(boolean openAi, String baseUrl) {
        if (!openAi) {
            return ANTHROPIC_BILLING_URL;
        }
        try {
            return "api.openai.com".equalsIgnoreCase(URI.create(baseUrl == null ? "" : baseUrl.trim()).getHost()) ? OPENAI_BILLING_URL : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** Mistral's OpenAI-compatible API; the Mistral choice saves the OpenAI-compatible provider with this base URL. */
    static final String MISTRAL_BASE_URL = "https://api.mistral.ai/v1";
    /** Dropdown index of each choice; the server only knows "anthropic" and "openai-compatible". */
    static final int ANTHROPIC = 0, OPENAI_COMPATIBLE = 1, MISTRAL = 2;
    private static final String[] PROVIDERS = { "anthropic", "openai-compatible", "openai-compatible" };

    /** The dropdown choice for saved settings: Mistral when the OpenAI-compatible provider points at api.mistral.ai. */
    static int providerChoice(String provider, String baseUrl) {
        if (!PROVIDERS[OPENAI_COMPATIBLE].equals(provider)) {
            return ANTHROPIC;
        }
        try {
            return "api.mistral.ai".equalsIgnoreCase(URI.create(baseUrl == null ? "" : baseUrl.trim()).getHost()) ? MISTRAL : OPENAI_COMPATIBLE;
        } catch (IllegalArgumentException e) {
            return OPENAI_COMPATIBLE;
        }
    }

    /** The provider value saved for a dropdown choice. */
    static String storedProvider(int choice) {
        return PROVIDERS[Math.max(0, Math.min(PROVIDERS.length - 1, choice))];
    }

    private final JPasswordField apiKeyField = new JPasswordField(40);
    private final JLabel apiKeyStatus = new JLabel();
    private final JComboBox<String> providerBox = new JComboBox<>(new String[] { "Anthropic (Claude)", "OpenAI-compatible (OpenAI, Ollama, vLLM)", "Mistral" });
    private final javax.swing.JTextField baseUrlField = new javax.swing.JTextField(40);
    private final JLabel baseUrlLabel = new JLabel("API base URL:");
    private static final String[] API_MODES = { "chat-completions", "responses" };
    private final JComboBox<String> apiModeBox = new JComboBox<>(new String[] { "Chat Completions", "Responses" });
    private final JLabel apiModeLabel = new JLabel("API mode:");
    private final JLabel apiModeNoteLabel = new JLabel("");
    private final JLabel apiModeNote = new JLabel("<html>Select the API supported by your server and model. Save before testing.</html>");
    private static final String OPENAI_NOTE = "<html>For example <code>https://api.openai.com/v1</code>, <code>http://ollama-host:11434/v1</code> (Ollama) or "
            + "<code>http://vllm-host:8000/v1</code> (vLLM). The OIE server must reach it, and the model must support tool calling. "
            + "The API key may stay empty for a local server. Spend this month is only available with Anthropic.</html>";
    private static final String MISTRAL_NOTE = "<html>Mistral's API (La Plateforme). Enter a key from console.mistral.ai and choose a model that supports tool calling, "
            + "for example <code>mistral-large-latest</code> or <code>mistral-medium-latest</code>. Spend this month is only available with Anthropic.</html>";
    private final JLabel baseUrlNote = new JLabel(OPENAI_NOTE);
    private final JLabel baseUrlNoteLabel = new JLabel("");
    /** Filled from the server's model list (Anthropic's, or a fixed list); a model ID can also be typed. */
    private final JComboBox<String> modelBox = new JComboBox<>();
    private final JButton refreshModels = new JButton("Refresh list");
    private final JLabel modelNote = new JLabel(" ");
    private final JButton testConnection = new JButton("Test connection");
    private final JLabel testResult = new JLabel(" ");
    /** Display names by model ID, for the dropdown. */
    private final Map<String, String> modelNames = new HashMap<>();
    private final JComboBox<String> effortBox = new JComboBox<>(EFFORTS);
    private final JComboBox<String> languageBox = new JComboBox<>(LANGUAGE_LABELS);
    private final JSpinner maxToolCalls = new JSpinner(new SpinnerNumberModel(25, 1, 100, 1));
    private final JSpinner maxRunning = new JSpinner(new SpinnerNumberModel(20, 1, 200, 1));
    private final JComboBox<String> reviewBox = new JComboBox<>(REVIEW_LABELS);
    private final JComboBox<String> dataTypeBox = new JComboBox<>(DATA_TYPE_LABELS);
    /** Shown while "Test data only" is chosen. */
    private final JLabel testDataWarning = new JLabel("<html><b>Warning:</b> with Test data only, users can send message content, logs and events to the AI model unmasked. "
            + "Only choose this when this OIE server holds no real patient data.</html>");
    private final JSpinner keepDays =new JSpinner(new SpinnerNumberModel(0, 0, 365, 1));
    private final JTextArea maskPatterns = new JTextArea(4, 50);

    private final JPasswordField adminKeyField = new JPasswordField(40);
    private final JLabel adminKeyStatus = new JLabel();
    private final JCheckBox clearKey = new JCheckBox("Remove the API key");
    private final JCheckBox clearAdminKey = new JCheckBox("Remove the Admin API key");
    private final JLabel spendOrganization = new JLabel("–");
    private final JLabel spendWorkspace = new JLabel("");
    private final JLabel spendTokens = new JLabel("");
    private final JLabel spendNote = new JLabel(" ");
    private final JButton refreshSpend = new JButton("Refresh");
    private final JButton openBilling = new JButton("Open Billing in Console");
    private final JLabel creditsLabel = new JLabel("Credits:");
    /** Usage rows that only apply to Anthropic (Admin API key, Cost API spend). */
    private final java.util.List<JComponent> anthropicUsage = new java.util.ArrayList<>();
    /** Separator and heading of the Usage section: hidden when nothing in it applies. */
    private final java.util.List<JComponent> usageHeader = new java.util.ArrayList<>();

    private boolean loading;

    public ClaudeSettingsPanel(String tabName) {
        super(tabName);
        setLayout(new MigLayout("insets 12, novisualpadding, hidemode 3, fill", "[right][grow]"));
        setBackground(Color.WHITE);

        modelBox.setEditable(true);
        modelBox.setPrototypeDisplayValue("claude-sonnet-5-5-20990101 (Claude Sonnet 5.5)");
        modelBox.setRenderer(new DefaultListCellRenderer() {
            @Override
            public Component getListCellRendererComponent(JList<?> list, Object value, int index, boolean selected, boolean focus) {
                String id = String.valueOf(value);
                String name = modelNames.get(id);
                return super.getListCellRendererComponent(list, name == null || name.equals(id) ? id : name + "  (" + id + ")", index, selected, focus);
            }
        });
        modelNote.setForeground(new Color(0x707070));
        maskPatterns.setLineWrap(true);
        clearKey.setBackground(Color.WHITE);
        clearAdminKey.setBackground(Color.WHITE);
        spendOrganization.setFont(spendOrganization.getFont().deriveFont(Font.BOLD));
        spendNote.setForeground(new Color(0x707070));

        JPanel form = new JPanel(new MigLayout("insets 0, novisualpadding, hidemode 3", "[right][grow,fill]"));
        form.setBackground(Color.WHITE);
        form.add(new JLabel("Provider:"));
        form.add(providerBox, "wrap, w 360!");
        form.add(baseUrlLabel);
        form.add(baseUrlField, "wrap, growx");
        form.add(baseUrlNoteLabel);
        form.add(baseUrlNote, "wrap, w 600!");
        form.add(apiModeLabel);
        form.add(apiModeBox, "wrap");
        form.add(apiModeNoteLabel);
        form.add(apiModeNote, "wrap");
        form.add(new JLabel("API key:"));
        form.add(apiKeyField, "wrap, growx");
        form.add(new JLabel(""));
        form.add(leftRow(apiKeyStatus, clearKey), "wrap");
        form.add(new JLabel("Model:"));
        form.add(leftRow(modelBox, refreshModels), "wrap");
        form.add(new JLabel(""));
        form.add(modelNote, "wrap, w 600!");
        form.add(new JLabel("Connection:"));
        form.add(leftRow(testConnection, new JLabel("Tests the saved settings. Only a fixed test prompt is sent, no OIE data.")), "wrap");
        form.add(new JLabel(""));
        form.add(testResult, "wrap, w 600!");
        form.add(new JLabel("Effort:"));
        form.add(effortBox, "wrap, w 120!");
        form.add(new JLabel("Response language:"));
        form.add(languageBox, "wrap, w 260!");
        form.add(new JLabel("Max. tool calls per question:"));
        form.add(maxToolCalls, "wrap, w 80!");
        form.add(new JLabel("Max. running questions:"));
        form.add(maxRunning, "wrap, w 80!");
        form.add(new JLabel(""));
        form.add(new JLabel("<html>Questions that may run at the same time on this server, for all users together. A question that waits for an approval or review counts as running. Each user can run at most 3.</html>"), "wrap, w 600!");
        form.add(new JLabel("Review before sending:"));
        form.add(reviewBox, "wrap, w 360!");
        form.add(new JLabel(""));
        form.add(new JLabel("<html>Shows exactly what will be sent to the AI model, after masking, so each user can edit it or withhold it first.</html>"), "wrap, w 600!");
        form.add(new JLabel("Keep conversations (days):"));
        form.add(keepDays, "wrap, w 80!");
        form.add(new JLabel(""));
        form.add(new JLabel("<html>Days a conversation is kept on the server after its last use, so it can be continued after a restart of OIE (Conversations…). Only what was sent to the AI model is kept, so masked. 0 = not saved: conversations are gone 4 hours after their last use or on a restart, and saved ones are removed.</html>"), "wrap, w 600!");
        form.add(new JLabel("Data on this server:"));
        form.add(dataTypeBox, "wrap, w 360!");
        form.add(new JLabel(""));
        form.add(new JLabel("<html>Test data only: users can turn masking off in the chat window and their choice is kept. "
                + "Mixed data: users can turn masking off, but every new conversation starts masked again. "
                + "Production data only: everything is always masked. Choose test data only when this server holds no real patient data.</html>"), "wrap, w 600!");
        testDataWarning.setForeground(new java.awt.Color(0xb00020));
        testDataWarning.setVisible(false);
        form.add(new JLabel(""), "hidemode 3");
        form.add(testDataWarning, "wrap, w 600!, hidemode 3");
        form.add(new JLabel("Extra mask patterns:"), "top");
        form.add(new JScrollPane(maskPatterns), "wrap, growx, h 80!");
        form.add(new JLabel(""));
        form.add(new JLabel("<html>Regular expressions, separated by <code>;;</code>. They are masked in addition to the built-in rules "
                + "(HL7 PID, NTE and text over 30 characters, GDT 3000-3107, BSN).<br>The API keys are stored encrypted on the server and never sent back to the Administrator. "
                + "Leave a key field empty to keep the current key; after changing the provider or the API base URL, enter the key again.</html>"), "wrap, w 600!");

        form.add(header(new JSeparator()), "span, growx, gaptop 12, gapbottom 6, wrap");
        form.add(header(new JLabel("<html><b>Usage</b></html>")), "span, left, wrap");
        form.add(anthropic(new JLabel("Admin API key (optional):")));
        form.add(anthropic(adminKeyField), "wrap, growx");
        form.add(anthropic(new JLabel("")));
        // Own left-aligned rows: the checkbox and button sit next to their text instead of being
        // pushed to the edge of the stretched column, and hiding the checkbox cannot drop a "wrap".
        form.add(anthropic(leftRow(adminKeyStatus, clearAdminKey)), "wrap");
        form.add(anthropic(new JLabel("Spend this month:")));
        form.add(anthropic(leftRow(spendOrganization, refreshSpend)), "wrap");
        form.add(anthropic(new JLabel("")));
        form.add(anthropic(spendWorkspace), "wrap");
        form.add(anthropic(new JLabel("Tokens this month:")));
        form.add(anthropic(spendTokens), "wrap");
        form.add(creditsLabel);
        form.add(openBilling, "wrap, growx 0");
        form.add(anthropic(new JLabel("")));
        form.add(anthropic(spendNote), "wrap, w 600!");
        form.add(anthropic(new JLabel("")));
        form.add(anthropic(new JLabel("<html>Spend comes from the Anthropic Cost API and needs an Admin API key (<code>sk-ant-admin…</code>, "
                + "created by an organization admin in the Console). It is in USD, since the 1st of the month (UTC), and runs up to about "
                + "5 minutes behind. The credit balance is not available through the API; the button opens the Console's billing page.</html>")), "wrap, w 600!");
        add(form, "growx, top");

        DocumentListener changed = new DocumentListener() {
            public void insertUpdate(DocumentEvent e) { markChanged(); }
            public void removeUpdate(DocumentEvent e) { markChanged(); }
            public void changedUpdate(DocumentEvent e) { markChanged(); }
        };
        apiKeyField.getDocument().addDocumentListener(changed);
        baseUrlField.getDocument().addDocumentListener(changed);
        // The billing button depends on the base URL (OpenAI's page only for api.openai.com).
        baseUrlField.getDocument().addDocumentListener(new DocumentListener() {
            public void insertUpdate(DocumentEvent e) { showProviderFields(); }
            public void removeUpdate(DocumentEvent e) { showProviderFields(); }
            public void changedUpdate(DocumentEvent e) { showProviderFields(); }
        });
        providerBox.addActionListener(e -> {
            if (!loading) {
                if (providerBox.getSelectedIndex() == MISTRAL) {
                    baseUrlField.setText(MISTRAL_BASE_URL);
                } else if (MISTRAL_BASE_URL.equals(baseUrlField.getText().trim())) {
                    baseUrlField.setText("");
                }
            }
            showProviderFields();
            markChanged();
        });
        adminKeyField.getDocument().addDocumentListener(changed);
        maskPatterns.getDocument().addDocumentListener(changed);
        modelBox.addActionListener(e -> markChanged());
        apiModeBox.addActionListener(e -> markChanged());
        effortBox.addActionListener(e -> markChanged());
        languageBox.addActionListener(e -> markChanged());
        maxToolCalls.addChangeListener(e -> markChanged());
        maxRunning.addChangeListener(e -> markChanged());
        reviewBox.addActionListener(e -> markChanged());
        dataTypeBox.addActionListener(e -> {
            markChanged();
            updateTestDataWarning();
        });
        keepDays.addChangeListener(e -> markChanged());
        clearKey.addActionListener(e -> markChanged());
        clearAdminKey.addActionListener(e -> markChanged());
        refreshSpend.addActionListener(e -> loadSpend(true));
        refreshModels.addActionListener(e -> loadModels(true));
        testConnection.addActionListener(e -> testConnection());
        openBilling.addActionListener(e -> openBilling());
    }

    private boolean openAiSelected() {
        return providerBox.getSelectedIndex() != ANTHROPIC;
    }

    private <T extends JComponent> T anthropic(T component) {
        anthropicUsage.add(component);
        return component;
    }

    private <T extends JComponent> T header(T component) {
        usageHeader.add(component);
        return component;
    }

    /**
     * The base URL only applies to an OpenAI-compatible provider; the Admin API key and spend only
     * to Anthropic. The billing button opens the selected provider's page, or is hidden when there is none.
     */
    private void showProviderFields() {
        boolean openAi = openAiSelected();
        baseUrlLabel.setVisible(openAi);
        baseUrlField.setVisible(openAi);
        baseUrlNoteLabel.setVisible(openAi);
        baseUrlNote.setVisible(openAi);
        apiModeLabel.setVisible(providerBox.getSelectedIndex() == OPENAI_COMPATIBLE);
        apiModeBox.setVisible(providerBox.getSelectedIndex() == OPENAI_COMPATIBLE);
        apiModeNoteLabel.setVisible(providerBox.getSelectedIndex() == OPENAI_COMPATIBLE);
        apiModeNote.setVisible(providerBox.getSelectedIndex() == OPENAI_COMPATIBLE);
        boolean mistral = providerBox.getSelectedIndex() == MISTRAL;
        baseUrlField.setEditable(!mistral);
        baseUrlNote.setText(mistral ? MISTRAL_NOTE : OPENAI_NOTE);
        anthropicUsage.forEach(c -> c.setVisible(!openAi));
        boolean billing = billingUrl(openAi, baseUrlField.getText()) != null;
        creditsLabel.setVisible(billing);
        openBilling.setVisible(billing);
        openBilling.setText(openAi ? "Open Billing at OpenAI" : "Open Billing in Console"); // no billing page for Mistral or local servers
        usageHeader.forEach(c -> c.setVisible(!openAi || billing));
        revalidate();
        repaint();
    }

    private void markChanged() {
        if (!loading) {
            setSaveEnabled(true);
        }
    }

    /** Shows the warning while "Test data only" is chosen (also right after loading the settings). */
    private void updateTestDataWarning() {
        testDataWarning.setVisible("test".equals(DATA_TYPES[Math.max(0, dataTypeBox.getSelectedIndex())]));
        revalidate();
        repaint();
    }

    @Override
    public void doRefresh() {
        if (PlatformUI.MIRTH_FRAME.alertRefresh()) {
            return;
        }
        final String workingId = getFrame().startWorking("Loading " + getTabName() + " settings...");
        new SwingWorker<JsonNode, Void>() {
            @Override
            protected JsonNode doInBackground() throws Exception {
                return ClaudeApi.settings();
            }

            @Override
            protected void done() {
                try {
                    show(get());
                } catch (Exception e) {
                    getFrame().alertError(getFrame(), "Loading settings failed: " + ClaudeApi.message(e));
                } finally {
                    getFrame().stopWorking(workingId);
                }
            }
        }.execute();
    }

    @Override
    public boolean doSave() {
        final ObjectNode body = ClaudeApi.MAPPER.createObjectNode();
        body.put("apiKey", new String(apiKeyField.getPassword()).trim());
        body.put("provider", storedProvider(providerBox.getSelectedIndex()));
        body.put("baseUrl", providerBox.getSelectedIndex() == MISTRAL ? MISTRAL_BASE_URL : baseUrlField.getText().trim());
        body.put("apiMode", providerBox.getSelectedIndex() == MISTRAL ? API_MODES[0] : API_MODES[Math.max(0, apiModeBox.getSelectedIndex())]);
        body.put("adminApiKey", new String(adminKeyField.getPassword()).trim());
        body.put("clearApiKey", clearKey.isSelected());
        body.put("clearAdminApiKey", clearAdminKey.isSelected());
        body.put("model", String.valueOf(modelBox.getSelectedItem()).trim());
        body.put("effort", String.valueOf(effortBox.getSelectedItem()));
        body.put("responseLanguage", LANGUAGES[Math.max(0, languageBox.getSelectedIndex())]);
        body.put("maxToolCalls", (Integer) maxToolCalls.getValue());
        body.put("maxRunningQuestions", (Integer) maxRunning.getValue());
        body.put("reviewBeforeSending", REVIEWS[Math.max(0, reviewBox.getSelectedIndex())]);
        body.put("keepConversationsDays", (Integer) keepDays.getValue());
        body.put("dataType", DATA_TYPES[Math.max(0, dataTypeBox.getSelectedIndex())]);
        body.put("maskPatterns", maskPatterns.getText().trim());

        final String workingId = getFrame().startWorking("Saving " + getTabName() + " settings...");
        new SwingWorker<JsonNode, Void>() {
            @Override
            protected JsonNode doInBackground() throws Exception {
                return ClaudeApi.saveSettings(body);
            }

            @Override
            protected void done() {
                try {
                    show(get());
                } catch (Exception e) {
                    getFrame().alertError(getFrame(), "Saving failed: " + ClaudeApi.message(e));
                    setSaveEnabled(true);
                } finally {
                    getFrame().stopWorking(workingId);
                }
            }
        }.execute();
        return true;
    }

    private void show(JsonNode s) {
        loading = true;
        try {
            apiKeyField.setText("");
            testResult.setText(" ");
            providerBox.setSelectedIndex(providerChoice(s.path("provider").asText(""), s.path("baseUrl").asText("")));
            baseUrlField.setText(s.path("baseUrl").asText(""));
            apiModeBox.setSelectedIndex(Math.max(0, java.util.Arrays.asList(API_MODES).indexOf(s.path("apiMode").asText("chat-completions"))));
            showProviderFields();
            boolean keySet = s.path("apiKeySet").asBoolean();
            apiKeyStatus.setText(keySet ? "Set: " + s.path("apiKeyHint").asText() : "No API key set yet.");
            clearKey.setSelected(false);
            clearKey.setVisible(keySet);
            adminKeyField.setText("");
            clearAdminKey.setSelected(false);
            boolean adminSet = s.path("adminApiKeySet").asBoolean();
            adminKeyStatus.setText(adminSet ? "Set: " + s.path("adminApiKeyHint").asText() : "No Admin API key set.");
            clearAdminKey.setVisible(adminSet);
            modelBox.setSelectedItem(s.path("model").asText(""));
            effortBox.setSelectedItem(s.path("effort").asText("high"));
            languageBox.setSelectedIndex(Math.max(0, java.util.Arrays.asList(LANGUAGES).indexOf(s.path("responseLanguage").asText("Automatic"))));
            maxToolCalls.setValue(s.path("maxToolCalls").asInt(25));
            maxRunning.setValue(Math.max(1, Math.min(200, s.path("maxRunningQuestions").asInt(20))));
            reviewBox.setSelectedIndex(Math.max(0, java.util.Arrays.asList(REVIEWS).indexOf(s.path("reviewBeforeSending").asText("data"))));
            keepDays.setValue(Math.max(0, Math.min(365, s.path("keepConversationsDays").asInt(0))));
        dataTypeBox.setSelectedIndex(Math.max(0, java.util.Arrays.asList(DATA_TYPES).indexOf(s.path("dataType").asText("production"))));
            maskPatterns.setText(s.path("maskPatterns").asText(""));
            setSaveEnabled(false);
        } finally {
            loading = false;
        }
        loadModels(false);
        boolean openAi = PROVIDERS[OPENAI_COMPATIBLE].equals(s.path("provider").asText(""));
        refreshSpend.setEnabled(!openAi && s.path("adminApiKeySet").asBoolean());
        if (openAi) {
            showSpend(null, "Spend this month is only available with Anthropic as the provider.");
        } else if (s.path("adminApiKeySet").asBoolean()) {
            loadSpend(false);
        } else {
            showSpend(null, "Set an Admin API key to show the spend this month.");
        }
    }

    /** Test connection: always the saved settings, so unsaved changes must be saved first. */
    private void testConnection() {
        if (isSaveEnabled()) {
            testResult.setText("<html><font color='#b35900'>Save the settings first: the test uses the saved settings.</font></html>");
            return;
        }
        testResult.setText("Testing the connection…");
        testConnection.setEnabled(false);
        new SwingWorker<JsonNode, Void>() {
            @Override
            protected JsonNode doInBackground() throws Exception {
                return ClaudeApi.testConnection();
            }

            @Override
            protected void done() {
                testConnection.setEnabled(true);
                try {
                    testResult.setText(testResultHtml(get()));
                } catch (Exception e) {
                    testResult.setText("<html><font color='#b00020'>" + Markdown.escape(ClaudeApi.message(e)) + "</font></html>");
                }
            }
        }.execute();
    }

    /** One line per check: a coloured mark, the check's name and its message. */
    static String testResultHtml(JsonNode report) {
        StringBuilder html = new StringBuilder("<html>");
        for (JsonNode check : report.path("checks")) {
            String status = check.path("status").asText();
            String mark = "ok".equals(status) ? "<font color='#1a7f37'>&#10004;</font>"
                    : "failed".equals(status) ? "<font color='#b00020'>&#10008;</font>"
                    : "warning".equals(status) ? "<font color='#b35900'>!</font>" : "<font color='#707070'>&ndash;</font>";
            html.append(mark).append(" <b>").append(Markdown.escape(check.path("label").asText())).append(":</b> ")
                    .append(Markdown.escape(check.path("message").asText())).append("<br>");
        }
        return html.append("</html>").toString();
    }

    private void loadModels(boolean refresh) {
        modelNote.setText("Loading the model list…");
        refreshModels.setEnabled(false);
        new SwingWorker<JsonNode, Void>() {
            @Override
            protected JsonNode doInBackground() throws Exception {
                return ClaudeApi.models(refresh);
            }

            @Override
            protected void done() {
                refreshModels.setEnabled(true);
                try {
                    showModels(get());
                } catch (Exception e) {
                    modelNote.setText("<html>The model list could not be loaded: " + Markdown.escape(ClaudeApi.message(e)) + " Type a model ID.</html>");
                }
            }
        }.execute();
    }

    /** Fills the dropdown and keeps what is selected or typed, without marking the settings as changed. */
    private void showModels(JsonNode list) {
        Object current = modelBox.isEditable() ? modelBox.getEditor().getItem() : modelBox.getSelectedItem();
        boolean wasLoading = loading;
        loading = true;
        try {
            modelNames.clear();
            modelBox.removeAllItems();
            for (JsonNode m : list.path("models")) {
                String id = m.path("id").asText();
                String name = m.path("displayName").asText(id);
                modelNames.put(id, m.path("unlisted").asBoolean() ? name + " – not in the list" : name);
                modelBox.addItem(id);
            }
            modelBox.setSelectedItem(current == null ? "" : String.valueOf(current).trim());
        } finally {
            loading = wasLoading;
        }
        String text;
        if (list.hasNonNull("warning")) {
            text = "<html><font color='#b35900'>" + Markdown.escape(list.path("warning").asText()) + "</font></html>";
        } else if ("anthropic".equals(list.path("source").asText())) {
            text = list.path("models").size() + " models from Anthropic" + updated(list.path("fetchedAt").asText("")) + ". You can also type a model ID.";
        } else if ("openai-compatible".equals(list.path("source").asText())) {
            text = list.path("models").size() + " models from the model server" + updated(list.path("fetchedAt").asText("")) + ". Choose one that supports tool calling, or type a model ID.";
        } else {
            text = "<html>" + Markdown.escape(list.path("note").asText("A fixed list is shown.")) + " You can also type a model ID.</html>";
        }
        modelNote.setText(text);
    }

    private static String updated(String fetchedAt) {
        try {
            return ", updated " + DateTimeFormatter.ofPattern("d MMM HH:mm").withZone(ZoneId.systemDefault()).format(Instant.parse(fetchedAt));
        } catch (Exception e) {
            return "";
        }
    }

    private void loadSpend(boolean refresh) {
        spendOrganization.setText("Loading…");
        spendNote.setText(" ");
        refreshSpend.setEnabled(false);
        new SwingWorker<JsonNode, Void>() {
            @Override
            protected JsonNode doInBackground() throws Exception {
                return ClaudeApi.spend(refresh);
            }

            @Override
            protected void done() {
                refreshSpend.setEnabled(true);
                try {
                    showSpend(get(), null);
                } catch (Exception e) {
                    showSpend(null, ClaudeApi.message(e));
                }
            }
        }.execute();
    }

    private void showSpend(JsonNode spend, String problem) {
        if (spend == null) {
            spendOrganization.setText("–");
            spendWorkspace.setText("");
            spendTokens.setText("");
            spendNote.setText(problem == null ? " " : "<html>" + Markdown.escape(problem) + "</html>");
            return;
        }
        spendTokens.setText(tokens(spend.path("tokens")));
        spendOrganization.setText("$" + spend.path("organizationUsd").asText("0.00") + "  (organization, since " + spend.path("monthStart").asText() + ")");
        if (spend.has("workspaceUsd")) {
            spendWorkspace.setText("of which workspace '" + spend.path("workspaceName").asText("?") + "' (the plugin's API key): $" + spend.path("workspaceUsd").asText("0.00"));
        } else {
            spendWorkspace.setText("");
        }
        if (spend.has("workspaceUsd")) {
            spendNote.setText(" ");
        } else if (spend.has("pluginKeyName")) {
            spendNote.setText("The plugin's API key has no workspace of its own, so only the organization total is shown.");
        } else {
            spendNote.setText("The plugin's API key was not found in this organization, so only the organization total is shown.");
        }
    }

    /** e.g. "1.2M input + 18.4M from the cache (94%), 0.3M written to the cache, 0.2M output (the plugin's API key)" */
    static String tokens(JsonNode t) {
        if (t.isMissingNode() || t.isNull()) {
            return "–";
        }
        long input = t.path("input").asLong();
        long read = t.path("cacheRead").asLong();
        long total = input + read + t.path("cacheWrite").asLong();
        String share = total == 0 ? "" : " (" + Math.round(100.0 * read / total) + "% of the input)";
        return compact(input) + " input, " + compact(read) + " read from the cache" + share + ", " + compact(t.path("cacheWrite").asLong()) + " written to the cache, "
                + compact(t.path("output").asLong()) + " output" + ("pluginKey".equals(t.path("scope").asText()) ? " (the plugin's API key)" : " (organization)");
    }

    static String compact(long n) {
        if (n >= 1_000_000) {
            return String.format(java.util.Locale.ROOT, "%.1fM", n / 1_000_000.0);
        }
        if (n >= 1_000) {
            return String.format(java.util.Locale.ROOT, "%.1fk", n / 1_000.0);
        }
        return String.valueOf(n);
    }

    private static JPanel leftRow(JComponent first, JComponent second) {
        JPanel row = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 0));
        row.setBackground(Color.WHITE);
        row.add(first);
        row.add(Box.createHorizontalStrut(12));
        row.add(second);
        return row;
    }

    private void openBilling() {
        String url = billingUrl(openAiSelected(), baseUrlField.getText());
        if (url == null) {
            return;
        }
        try {
            Desktop.getDesktop().browse(new URI(url));
        } catch (Exception e) {
            getFrame().alertInformation(getFrame(), "Open this page in your browser to see the credit balance:\n" + url);
        }
    }
}
