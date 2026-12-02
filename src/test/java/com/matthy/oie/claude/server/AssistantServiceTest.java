/*
 * This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0.
 * If a copy of the MPL was not distributed with this file, You can obtain one at
 * https://mozilla.org/MPL/2.0/.
 */

package com.matthy.oie.claude.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

import com.fasterxml.jackson.databind.JsonNode;
import com.matthy.oie.claude.shared.ClaudeServletInterface;
import com.mirth.connect.client.core.ExtensionOperation;
import com.mirth.connect.client.core.Operation;
import com.mirth.connect.donkey.model.event.Event;
import com.mirth.connect.model.Channel;
import com.mirth.connect.model.ServerEvent;
import com.mirth.connect.model.ServerEventContext;
import com.mirth.connect.server.controllers.AuthorizationController;
import com.mirth.connect.server.controllers.ChannelController;
import com.mirth.connect.server.controllers.ConfigurationController;
import com.mirth.connect.server.controllers.ControllerFactory;
import com.mirth.connect.server.controllers.EngineController;
import com.mirth.connect.server.controllers.EventController;
import com.mirth.connect.server.controllers.ScriptController;

/**
 * The parts of {@link AssistantService} that protect data and control actions, with a scripted
 * model loop and Mockito fakes for the OIE controllers: the permission check per tool, the check
 * again at approval, review before sending, the audit events and cancelling.
 */
public class AssistantServiceTest {

    private static final int USER = 7;
    private static final String ADDRESS = "127.0.0.1";
    private static final long WAIT_MS = 5000;
    private static final com.fasterxml.jackson.databind.ObjectMapper MAPPER = new com.fasterxml.jackson.databind.ObjectMapper();

    private ControllerFactory previousFactory;
    private AuthorizationController authorization;
    private EventController events;
    private ChannelController channels;
    private EngineController engine;

    /** Operations the user is denied, by OIE operation name. */
    private final Set<String> denied = Collections.synchronizedSet(new java.util.HashSet<>());
    /** Results the scripted model loop received for each tool call, in order. */
    private final List<String> toolResults = new CopyOnWriteArrayList<>();
    private final List<AssistantService> services = new ArrayList<>();

    @Before
    public void installFakeControllers() throws Exception {
        authorization = mock(AuthorizationController.class);
        events = mock(EventController.class);
        channels = mock(ChannelController.class);
        engine = mock(EngineController.class);
        ConfigurationController configuration = mock(ConfigurationController.class);
        when(configuration.getServerId()).thenReturn("server-1");
        when(authorization.isUserAuthorized(any(), any(Operation.class), anyMap(), any(), anyBoolean()))
                .thenAnswer(call -> !denied.contains(((Operation) call.getArgument(1)).getName()));

        ControllerFactory factory = mock(ControllerFactory.class);
        when(factory.createAuthorizationController()).thenReturn(authorization);
        when(factory.createEventController()).thenReturn(events);
        when(factory.createChannelController()).thenReturn(channels);
        when(factory.createEngineController()).thenReturn(engine);
        when(factory.createConfigurationController()).thenReturn(configuration);
        ScriptController scripts = mock(ScriptController.class);
        when(scripts.getGlobalScripts()).thenReturn(new java.util.HashMap<>());
        when(factory.createScriptController()).thenReturn(scripts);
        previousFactory = swapFactory(factory);
    }

    @After
    public void restoreFactory() throws Exception {
        for (AssistantService service : services) {
            service.shutdown();
        }
        swapFactory(previousFactory);
    }

    private static ControllerFactory swapFactory(ControllerFactory factory) throws Exception {
        Field field = ControllerFactory.class.getDeclaredField("factory");
        field.setAccessible(true);
        ControllerFactory previous = (ControllerFactory) field.get(null);
        field.set(null, factory);
        return previous;
    }

    /** A service whose model loop calls the given tools, one after another, then answers. */
    private AssistantService service(String review, String[]... calls) {
        return service(review, Settings.DATA_PRODUCTION, calls);
    }

    private AssistantService service(String review, String dataType, String[]... calls) {
        return service(new Settings("sk-test", "", null, null, 0, "", null, review, 0, null, null, dataType), calls);
    }

    private AssistantService service(Settings settings, String[]... calls) {
        AssistantService service = new AssistantService(settings, (s, prompt, tools, caller) -> new ModelLoop() {
            @Override
            public void run(ChatJob job, String userText) {
                for (String[] call : calls) {
                    if (job.isCancelled()) {
                        return;
                    }
                    try {
                        toolResults.add(caller.call(job, call[0], call[1]));
                    } catch (Exception e) {
                        toolResults.add("error: " + e.getMessage());
                    }
                }
                job.emit("text", "Done.");
            }

            @Override
            public void close() {
            }

            @Override
            public String saveHistory(Object history) {
                return null;
            }

            @Override
            public Object loadHistory(String json) {
                return null;
            }
        });
        services.add(service);
        return service;
    }

    private static void await(BooleanSupplier condition, String what) throws InterruptedException {
        long until = System.currentTimeMillis() + WAIT_MS;
        while (!condition.getAsBoolean()) {
            if (System.currentTimeMillis() > until) {
                fail("Timed out waiting for " + what);
            }
            Thread.sleep(10);
        }
    }

    private static boolean finished(ChatJob job) {
        ChatJob.State state = job.state();
        return state == ChatJob.State.DONE || state == ChatJob.State.ERROR || state == ChatJob.State.CANCELLED;
    }

    private static List<String> eventTexts(ChatJob job, String type) {
        List<String> texts = new ArrayList<>();
        for (JsonNode event : job.toJson(0).path("events")) {
            if (type.equals(event.path("type").asText())) {
                texts.add(event.path("text").asText());
            }
        }
        return texts;
    }

    private List<ServerEvent> dispatchedEvents() {
        ArgumentCaptor<Event> captor = ArgumentCaptor.forClass(Event.class);
        verify(events, org.mockito.Mockito.atLeast(0)).dispatchEvent(captor.capture());
        List<ServerEvent> serverEvents = new ArrayList<>();
        for (Event event : captor.getAllValues()) {
            serverEvents.add((ServerEvent) event);
        }
        return serverEvents;
    }

    private Channel channel() {
        Channel channel = new Channel("ch-1");
        channel.setName("ADT in");
        when(channels.getChannelById("ch-1")).thenReturn(channel);
        return channel;
    }

    /** How OIE names the plugin's confirm operation: extension point, "#", operation. */
    private static final String CONFIRM = ClaudeServletInterface.PERMISSION_GROUP + "#" + AssistantService.CONFIRM_OPERATION;

    private static final String[] DEPLOY = { "oie_deploy_channel", "{\"channel\":\"ch-1\"}" };
    private static final String[] EVENTS = { "oie_events", "{}" };

    private void someServerEvents() throws Exception {
        ServerEvent event = new ServerEvent("server-1", "Channel deployed");
        event.setLevel(ServerEvent.Level.INFORMATION);
        event.setOutcome(ServerEvent.Outcome.SUCCESS);
        event.setAttributes(Map.of("note", "Deployed by the night shift"));
        when(events.getEvents(any(), anyInt(), anyInt())).thenReturn(List.of(event));
    }

    // ------------------------------------------------------------------ permissions

    @Test
    public void aToolTheUserMayNotUseIsSkippedWithoutRunning() throws Exception {
        denied.add("getEvents");
        AssistantService service = service(Settings.REVIEW_OFF, EVENTS);
        ChatJob job = service.startChat(USER, ADDRESS, null, "What happened?", null);
        await(() -> finished(job), "the chat");

        verify(events, never()).getEvents(any(), anyInt(), anyInt());
        assertTrue(toolResults.get(0).contains("does not have the OIE permission"));
        assertTrue(eventTexts(job, "info").get(0).startsWith("Skipped oie_events"));
    }

    @Test
    public void anActionIsNotProposedWithoutTheRunActionsPermission() throws Exception {
        channel();
        denied.add(CONFIRM);
        AssistantService service = service(Settings.REVIEW_OFF, DEPLOY);
        ChatJob job = service.startChat(USER, ADDRESS, null, "Deploy it", null);
        await(() -> finished(job), "the chat");

        assertNull("nothing waits for approval", job.pending());
        assertTrue(toolResults.get(0).contains(ClaudeServletInterface.PERMISSION_ACTIONS));
        verify(engine, never()).deployChannels(any(), any(), any(), any());
    }

    @Test
    public void anApprovedActionIsCheckedAgainForTheApprover() throws Exception {
        channel();
        AssistantService service = service(Settings.REVIEW_OFF, DEPLOY);
        ChatJob job = service.startChat(USER, ADDRESS, null, "Deploy it", null);
        await(() -> job.pending() != null, "the approval");

        // The role changed after Claude proposed the action.
        denied.add("deployChannels");
        String result = service.decide(job, job.pending().id, true, new ServerEventContext(USER), ADDRESS);
        await(() -> finished(job), "the chat");

        assertTrue(result.contains("does not have the OIE permission"));
        verify(engine, never()).deployChannels(any(), any(), any(), any());
        ServerEvent audit = dispatchedEvents().get(0);
        assertEquals(ServerEvent.Outcome.FAILURE, audit.getOutcome());
        assertEquals("Not authorized", audit.getAttributes().get("result"));
        assertEquals("oie_deploy_channel", audit.getAttributes().get("tool"));
    }

    /**
     * The approval dialog shows exactly what is saved on approval, unmasked, so the approver sees
     * everything they approve. The audit event, read by others too, stays masked.
     */
    @Test
    public void theApproverSeesTheChangeUnmaskedAndTheAuditStaysMasked() throws Exception {
        channel();
        String proposed = "var probe = <PID.5>{logger.error('ran')}</PID.5>;\nPID|1||12345^^^HOSP^MR||Jansen^Piet||19800101|M";
        String input = MAPPER.writeValueAsString(Map.of("channel", "ch-1", "description", proposed));
        AssistantService service = service(Settings.REVIEW_OFF, new String[] { "oie_update_channel_description", input });
        ChatJob job = service.startChat(USER, ADDRESS, null, "Describe it", null);
        await(() -> job.pending() != null, "the approval");

        JsonNode shown = job.toJson(0).path("pendingAction");
        assertTrue(shown.toString(), shown.path("detail").asText().contains("<PID.5>{logger.error('ran')}</PID.5>"));
        assertTrue(shown.toString(), shown.path("detail").asText().contains("Jansen^Piet"));
        String audited = service.auditDetail(job, job.pending());
        assertFalse(audited, audited.contains("logger.error"));
        assertFalse(audited, audited.contains("Jansen"));

        service.decide(job, job.pending().id, true, new ServerEventContext(USER), ADDRESS);
        await(() -> finished(job), "the chat");
        String detail = dispatchedEvents().get(0).getAttributes().get("detail");
        assertFalse(detail, detail.contains("Jansen"));
        assertFalse(detail, detail.contains("logger.error"));
    }

    @Test
    public void anApprovedActionRunsOnceAndIsAudited() throws Exception {
        channel();
        AssistantService service = service(Settings.REVIEW_OFF, DEPLOY);
        ChatJob job = service.startChat(USER, ADDRESS, null, "Deploy it", null);
        await(() -> job.pending() != null, "the approval");

        service.decide(job, job.pending().id, true, new ServerEventContext(USER), ADDRESS);
        await(() -> finished(job), "the chat");

        verify(engine, times(1)).deployChannels(any(), any(), any(), any());
        ServerEvent audit = dispatchedEvents().get(0);
        assertEquals(ServerEvent.Outcome.SUCCESS, audit.getOutcome());
        assertEquals(USER, (int) audit.getUserId());
        assertTrue(toolResults.get(0).contains("has been deployed"));
    }

    @Test
    public void twoConfirmsForOneApprovalRunTheActionOnce() throws Exception {
        channel();
        AssistantService service = service(Settings.REVIEW_OFF, DEPLOY);
        // A slow action, so the second confirm arrives while the first one is still running it.
        org.mockito.Mockito.doAnswer(invocation -> {
            Thread.sleep(300);
            return null;
        }).when(engine).deployChannels(any(), any(), any(), any());
        ChatJob job = service.startChat(USER, ADDRESS, null, "Deploy it", null);
        await(() -> job.pending() != null, "the approval");
        String actionId = job.pending().id;

        java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
        List<String> outcomes = new CopyOnWriteArrayList<>();
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            Thread t = new Thread(() -> {
                try {
                    start.await();
                    service.decide(job, actionId, true, new ServerEventContext(USER), ADDRESS);
                    outcomes.add("ran");
                } catch (IllegalStateException e) {
                    outcomes.add("refused");
                } catch (Exception e) {
                    outcomes.add("error: " + e);
                }
            });
            t.start();
            threads.add(t);
        }
        start.countDown();
        for (Thread t : threads) {
            t.join(10_000);
        }
        await(() -> finished(job), "the chat");

        assertEquals(2, outcomes.size());
        assertTrue(outcomes.toString(), outcomes.contains("ran"));
        assertTrue(outcomes.toString(), outcomes.contains("refused"));
        verify(engine, times(1)).deployChannels(any(), any(), any(), any());
        assertEquals(1, dispatchedEvents().size());
    }

    @Test
    public void aDecidedActionCannotBeDecidedAgain() throws Exception {
        channel();
        AssistantService service = service(Settings.REVIEW_OFF, DEPLOY);
        ChatJob job = service.startChat(USER, ADDRESS, null, "Deploy it", null);
        await(() -> job.pending() != null, "the approval");
        String actionId = job.pending().id;

        service.decide(job, actionId, false, new ServerEventContext(USER), ADDRESS);
        try {
            service.decide(job, actionId, true, new ServerEventContext(USER), ADDRESS);
            fail("A second decision for the same action must be refused");
        } catch (IllegalStateException expected) {
            // the rejection stands
        }
        await(() -> finished(job), "the chat");
        verify(engine, never()).deployChannels(any(), any(), any(), any());
    }

    @Test
    public void aRejectedActionDoesNotRun() throws Exception {
        channel();
        AssistantService service = service(Settings.REVIEW_OFF, DEPLOY);
        ChatJob job = service.startChat(USER, ADDRESS, null, "Deploy it", null);
        await(() -> job.pending() != null, "the approval");

        service.decide(job, job.pending().id, false, new ServerEventContext(USER), ADDRESS);
        await(() -> finished(job), "the chat");

        verify(engine, never()).deployChannels(any(), any(), any(), any());
        assertTrue(toolResults.get(0).startsWith("The user rejected this action"));
    }

    // ------------------------------------------------------------------ review before sending

    @Test
    public void aReviewIsDecidedOnce() throws Exception {
        someServerEvents();
        AssistantService service = service(Settings.REVIEW_DATA, EVENTS);
        ChatJob job = service.startChat(USER, ADDRESS, null, "What happened?", null);
        await(() -> job.pending() != null, "the review");
        String reviewId = job.pending().id;

        service.decideReview(job, reviewId, false, null);
        try {
            service.decideReview(job, reviewId, true, null);
            fail("A second decision for the same review must be refused");
        } catch (IllegalStateException expected) {
            // nothing was sent
        }
        await(() -> finished(job), "the chat");
    }

    @Test
    public void withheldDataIsNotSentAndNotAudited() throws Exception {
        someServerEvents();
        AssistantService service = service(Settings.REVIEW_DATA, EVENTS);
        ChatJob job = service.startChat(USER, ADDRESS, null, "What happened?", null);
        await(() -> job.pending() != null, "the review");
        assertTrue(job.pending().review);

        service.decideReview(job, job.pending().id, false, null);
        await(() -> finished(job), "the chat");

        assertTrue(toolResults.get(0).startsWith("The user reviewed this tool result and chose not to send it"));
        assertTrue(dispatchedEvents().isEmpty());
    }

    @Test
    public void editedDataIsMaskedAgainBeforeItIsSent() throws Exception {
        someServerEvents();
        AssistantService service = service(Settings.REVIEW_DATA, EVENTS);
        ChatJob job = service.startChat(USER, ADDRESS, null, "What happened?", null);
        await(() -> job.pending() != null, "the review");
        String shown = job.pending().prepared.detail;

        // The user pastes a patient segment back in while editing.
        service.decideReview(job, job.pending().id, true, shown + "\nPID|1||654321^^^HOSP^MR||Roe^Rick");
        await(() -> finished(job), "the chat");

        String sent = toolResults.get(0);
        assertFalse(sent.contains("Roe^Rick"));
        assertFalse(sent.contains("654321"));
        ServerEvent audit = dispatchedEvents().get(0);
        assertEquals("reviewed, edited", audit.getAttributes().get("review"));
    }

    @Test
    public void reviewingEveryQuestionCanWithholdTheQuestionItself() throws Exception {
        AssistantService service = service(Settings.REVIEW_ALL, EVENTS);
        ChatJob job = service.startChat(USER, ADDRESS, null, "What happened?", null);
        await(() -> job.pending() != null, "the review");
        assertEquals("question", job.pending().toolName);

        service.decideReview(job, job.pending().id, false, null);
        await(() -> finished(job), "the chat");

        assertEquals(ChatJob.State.CANCELLED, job.state());
        assertTrue("the model loop never ran", toolResults.isEmpty());
    }

    // ------------------------------------------------------------------ masking off (test / mixed data)

    private void anEventWithAPatient() throws Exception {
        ServerEvent event = new ServerEvent("server-1", "Message failed");
        event.setLevel(ServerEvent.Level.ERROR);
        event.setOutcome(ServerEvent.Outcome.FAILURE);
        event.setAttributes(Map.of("note", "MSH|^~\\&|LAB|HOSP\rPID|1||654321^^^HOSP^MR||Roe^Rick"));
        when(events.getEvents(any(), anyInt(), anyInt())).thenReturn(List.of(event));
    }

    @Test
    public void withProductionDataMaskingCannotBeTurnedOff() throws Exception {
        anEventWithAPatient();
        AssistantService service = service(Settings.REVIEW_OFF, Settings.DATA_PRODUCTION, EVENTS);
        ChatJob job = service.startChat(USER, ADDRESS, null, "What happened?", null, false);
        await(() -> finished(job), "the chat");

        assertTrue(job.masked);
        assertFalse(toolResults.get(0).contains("Roe^Rick"));
        assertEquals("yes", dispatchedEvents().get(0).getAttributes().get("masked"));
    }

    @Test
    public void withTestDataTheUserCanTurnMaskingOff() throws Exception {
        anEventWithAPatient();
        AssistantService service = service(Settings.REVIEW_OFF, Settings.DATA_TEST, EVENTS);
        ChatJob job = service.startChat(USER, ADDRESS, null, "What happened?", null, false);
        await(() -> finished(job), "the chat");

        assertFalse(job.masked);
        assertTrue(toolResults.get(0).contains("Roe^Rick"));
        assertTrue(eventTexts(job, "info").get(0).startsWith("Masking is off for this question"));
        assertTrue(dispatchedEvents().get(0).getAttributes().get("masked").startsWith("no"));
    }

    @Test
    public void withMixedDataMaskingIsOnUnlessTheUserTurnsItOff() throws Exception {
        anEventWithAPatient();
        AssistantService service = service(Settings.REVIEW_OFF, Settings.DATA_MIXED, EVENTS, EVENTS);
        ChatJob masked = service.startChat(USER, ADDRESS, null, "What happened?", null);
        await(() -> finished(masked), "the masked chat");
        assertTrue(masked.masked);
        assertFalse(toolResults.get(0).contains("Roe^Rick"));

        ChatJob unmasked = service.startChat(USER, ADDRESS, masked.conversation.id, "And now?", null, false);
        await(() -> finished(unmasked), "the unmasked chat");
        assertFalse(unmasked.masked);
        assertTrue(toolResults.get(toolResults.size() - 1).contains("Roe^Rick"));
    }

    // ------------------------------------------------------------------ audit

    @Test
    public void theDataAuditRecordsWhatWentOutButNotTheContent() throws Exception {
        someServerEvents();
        AssistantService service = service(Settings.REVIEW_OFF, EVENTS);
        ChatJob job = service.startChat(USER, ADDRESS, null, "What happened?", null);
        await(() -> finished(job), "the chat");

        ServerEvent audit = dispatchedEvents().get(0);
        Map<String, String> attributes = audit.getAttributes();
        assertEquals("AI Assistant: data sent to Anthropic", audit.getName());
        assertEquals(USER, (int) audit.getUserId());
        assertEquals(ADDRESS, audit.getIpAddress());
        assertEquals("oie_events", attributes.get("tool"));
        assertEquals("not reviewed", attributes.get("review"));
        assertEquals(job.conversation().id, attributes.get("conversation"));
        assertNotNull(attributes.get("characters"));
        for (String value : attributes.values()) {
            assertFalse("no content in the audit: " + value, value.contains("Channel deployed") || value.contains("night shift"));
        }
    }

    // ------------------------------------------------------------------ cancelling

    @Test
    public void cancellingWhileAnActionWaitsRunsNothing() throws Exception {
        channel();
        AssistantService service = service(Settings.REVIEW_OFF, DEPLOY, DEPLOY);
        ChatJob job = service.startChat(USER, ADDRESS, null, "Deploy it twice", null);
        await(() -> job.pending() != null, "the approval");

        job.cancel();
        await(() -> finished(job), "the chat");

        assertEquals(ChatJob.State.CANCELLED, job.state());
        verify(engine, never()).deployChannels(any(), any(), any(), any());
        assertTrue(dispatchedEvents().isEmpty());
    }

    @Test
    public void aJobBelongsToItsUser() {
        AssistantService service = service(Settings.REVIEW_OFF);
        ChatJob job = service.startChat(USER, ADDRESS, null, "Hello", null);
        try {
            service.job(job.id, USER + 1);
            fail("another user's job");
        } catch (IllegalArgumentException expected) {
            assertEquals(job, service.job(job.id, USER));
        }
    }

    /** The operation the action check uses is the plugin's confirm operation. */
    @Test
    public void runActionsIsCheckedAsTheConfirmExtensionOperation() throws Exception {
        channel();
        AssistantService service = service(Settings.REVIEW_OFF, DEPLOY);
        ChatJob job = service.startChat(USER, ADDRESS, null, "Deploy it", null);
        await(() -> job.pending() != null, "the approval");
        job.cancel();

        ArgumentCaptor<Operation> operations = ArgumentCaptor.forClass(Operation.class);
        verify(authorization, org.mockito.Mockito.atLeastOnce())
                .isUserAuthorized(any(), operations.capture(), anyMap(), anyString(), anyBoolean());
        assertTrue(operations.getAllValues().stream()
                .anyMatch(op -> op instanceof ExtensionOperation && CONFIRM.equals(op.getName())));
    }

    // ------------------------------------------------------------------ compile check of proposed scripts

    private static final String[] BAD_SCRIPT = { "oie_update_global_script", "{\"scriptType\":\"deploy\",\"script\":\"var mrn = msg?.PID;\\nreturn;\"}" };
    private static final String[] GOOD_SCRIPT = { "oie_update_global_script", "{\"scriptType\":\"deploy\",\"script\":\"logger.info('deployed');\\nreturn;\"}" };

    @Test
    public void aScriptThatDoesNotCompileGoesBackToTheModelOnce() throws Exception {
        AssistantService service = service(Settings.REVIEW_OFF, BAD_SCRIPT, BAD_SCRIPT);
        ChatJob job = service.startChat(USER, ADDRESS, null, "Change the deploy script", null);
        await(() -> job.pending() != null, "the approval");

        // First proposal: not shown, the model hears the error and the line.
        assertTrue(toolResults.get(0), toolResults.get(0).startsWith("Not shown to the user: the proposed JavaScript does not compile"));
        assertTrue(toolResults.get(0), toolResults.get(0).contains("global deploy script, line 1: "));
        assertTrue(eventTexts(job, "info").get(0).contains("does not compile"));
        // The same proposal again: shown, with the warning on top.
        String detail = job.pending().prepared.detail;
        assertTrue(detail, detail.startsWith("WARNING: the script does not compile in OIE's JavaScript engine (Rhino)."));
        assertTrue(detail, detail.contains("var mrn = msg?.PID;"));
        // The diff the dialog shows by default carries the warning too.
        String changes = job.pending().prepared.changes;
        assertTrue(changes, changes.startsWith("WARNING: the script does not compile"));
        assertTrue(changes, changes.contains("=== global deploy script\n"));
        assertTrue(changes, changes.contains("\n+ var mrn = msg?.PID;\n"));
        service.decide(job, job.pending().id, false, new ServerEventContext(USER), ADDRESS);
        await(() -> finished(job), "the chat");
    }

    @Test
    public void aLongScriptProposalIsMaskedAndStillRequiresApproval() throws Exception {
        String script = "var password = 'synthetic-secret';\nvar padding = '" + "x".repeat(20000) + "';";
        String input = MAPPER.createObjectNode().put("scriptType", "deploy").put("script", script).toString();
        AssistantService service = service(Settings.REVIEW_OFF, new String[] { "oie_update_global_script", input });
        ChatJob job = service.startChat(USER, ADDRESS, null, "Change the deploy script", null);
        await(() -> job.pending() != null, "approval of the long script");

        String summary = eventTexts(job, "tool").get(0);
        assertTrue(summary.contains("***"));
        assertFalse(summary.contains("synthetic-secret"));
        assertTrue(job.pending().prepared.detail.contains(script));
        assertTrue(toolResults.isEmpty());

        service.decide(job, job.pending().id, false, new ServerEventContext(USER), ADDRESS);
        await(() -> finished(job), "the chat after rejecting the long script");
        assertEquals(ChatJob.State.DONE, job.state());
        assertTrue(eventTexts(job, "error").isEmpty());
        assertTrue(toolResults.get(0).contains("rejected"));
    }

    @Test
    public void aScriptThatCompilesIsShownWithoutWarning() throws Exception {
        AssistantService service = service(Settings.REVIEW_OFF, GOOD_SCRIPT);
        ChatJob job = service.startChat(USER, ADDRESS, null, "Change the deploy script", null);
        await(() -> job.pending() != null, "the approval");

        assertTrue(job.pending().prepared.detail.startsWith("Global deploy script"));
        String changes = job.pending().prepared.changes;
        assertTrue(changes, changes.startsWith("Global deploy script") && changes.contains("\n+ logger.info('deployed');\n"));
        assertTrue("the job JSON carries the diff for the clients", job.toJson(0).path("pendingAction").path("changes").asText().equals(changes));
        service.decide(job, job.pending().id, false, new ServerEventContext(USER), ADDRESS);
        await(() -> finished(job), "the chat");
    }

    @Test
    public void theServiceTestsTheSavedSettingsAndSendsNoOieData() throws Exception {
        Settings settings = new Settings("sk-key", "", "gpt-x", null, 0, "", null, "off", 0, Settings.PROVIDER_OPENAI, "http://host/v1");
        AssistantService service = new AssistantService(settings, (s, prompt, tools, caller) -> null);
        services.add(service);
        List<String> calls = new ArrayList<>();
        service.setTesterFactory(s -> (key, model) -> {
            calls.add(s.baseUrl + " " + key + " " + model);
            return "{\"server\":\"host\",\"list\":{\"status\":200,\"models\":[\"gpt-x\"]},\"tool\":{\"status\":200,\"toolCalled\":true}}";
        });
        JsonNode r = new com.fasterxml.jackson.databind.ObjectMapper().readTree(service.testConnection());
        assertTrue(r.path("ok").asBoolean());
        assertEquals(List.of("http://host/v1 sk-key gpt-x"), calls);
        assertFalse(ConnectionTest.PROMPT.contains("{"));
    }

    @Test
    public void incompleteSettingsAreRefusedBeforeAnyRequest() {
        Settings settings = new Settings("", "", "claude-x", null, 0, "", null, "off", 0);
        AssistantService service = new AssistantService(settings, (s, prompt, tools, caller) -> null);
        services.add(service);
        service.setTesterFactory(s -> {
            throw new AssertionError("no request expected");
        });
        try {
            service.testConnection();
            fail();
        } catch (IllegalStateException e) {
            assertEquals("Set the Anthropic API key and save the settings first.", e.getMessage());
        } catch (Exception e) {
            fail(e.toString());
        }
    }

    // ------------------------------------------------------------------ job limits

    @Test
    public void aUserCannotRunMoreQuestionsThanTheLimit() throws Exception {
        channel();
        AssistantService service = service(Settings.REVIEW_OFF, DEPLOY);
        service.maxJobsPerUser = 2;
        List<ChatJob> waiting = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            ChatJob job = service.startChat(USER, ADDRESS, null, "Deploy it", null);
            await(() -> job.pending() != null, "the approval");
            waiting.add(job);
        }
        try {
            service.startChat(USER, ADDRESS, null, "And this?", null);
            fail("A third question must be refused");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("2 questions running"));
        }
        // Another user is not affected.
        assertNotNull(service.startChat(USER + 1, ADDRESS, null, "Mine?", null));

        // Once one is stopped, there is room again.
        waiting.get(0).cancel();
        await(() -> finished(waiting.get(0)), "the cancelled job");
        assertNotNull(service.startChat(USER, ADDRESS, null, "And now?", null));
        waiting.forEach(ChatJob::cancel);
    }

    @Test
    public void theServerRefusesQuestionsAboveTheLimitInTheSettings() throws Exception {
        channel();
        // Settings > AI Assistant > Max. running questions = 2
        AssistantService service = service(new Settings("sk-test", "", null, null, 0, "", null, Settings.REVIEW_OFF, 0, null, null, null, 2), DEPLOY);
        ChatJob first = service.startChat(USER, ADDRESS, null, "Deploy it", null);
        ChatJob second = service.startChat(USER + 1, ADDRESS, null, "Deploy it", null);
        await(() -> first.pending() != null && second.pending() != null, "the approvals");
        try {
            service.startChat(USER + 2, ADDRESS, null, "Hello", null);
            fail("The server limit must refuse the question");
        } catch (IllegalStateException e) {
            assertEquals("The AI Assistant is busy: 2 questions are running on this server. Try again in a moment.", e.getMessage());
        }
        first.cancel();
        second.cancel();
    }

    @Test
    public void finishedQuestionsDoNotCountForTheLimit() throws Exception {
        AssistantService service = service(Settings.REVIEW_OFF);
        service.maxJobsPerUser = 1;
        for (int i = 0; i < 3; i++) {
            ChatJob job = service.startChat(USER, ADDRESS, null, "Hello", null);
            await(() -> finished(job), "the chat");
        }
    }

    @Test
    public void oneRunningQuestionIsSingular() throws Exception {
        channel();
        AssistantService service = service(new Settings("sk-test", "", null, null, 0, "", null, Settings.REVIEW_OFF, 0, null, null, null, 1), DEPLOY);
        service.maxJobsPerUser = 1;
        ChatJob job = service.startChat(USER, ADDRESS, null, "Deploy it", null);
        await(() -> job.pending() != null, "the approval");
        try {
            service.startChat(USER, ADDRESS, null, "Hello", null);
            fail("The user limit must refuse the question");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage(), e.getMessage().startsWith("You already have 1 question running,"));
        }
        try {
            service.startChat(USER + 1, ADDRESS, null, "Hello", null);
            fail("The server limit must refuse the question");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage(), e.getMessage().startsWith("The AI Assistant is busy: 1 question is running"));
        }
        job.cancel();
    }
}
