/*
 * This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0.
 * If a copy of the MPL was not distributed with this file, You can obtain one at
 * https://mozilla.org/MPL/2.0/.
 */

package com.matthy.oie.claude.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import java.lang.reflect.Field;
import java.util.Map;

import javax.servlet.http.HttpServletRequest;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.Answers;

import com.matthy.oie.claude.shared.ClaudeServletInterface;
import com.mirth.connect.client.core.api.MirthApiException;
import com.mirth.connect.server.controllers.ControllerFactory;
import com.mirth.connect.server.controllers.ExtensionController;

/** The REST layer: how the servlet turns bad input and the service's refusals into HTTP statuses. */
public class ClaudeServletTest {

    private static final int USER = 7;

    /** The servlet without MirthServlet's constructor (which needs a running server): user and restrictions are set directly. */
    static class TestServlet extends ClaudeServlet {
        int userId;
        boolean restricted;

        TestServlet() {
            super(null, null); // never called: Mockito creates the instance without a constructor
        }

        @Override
        protected int getCurrentUserId() {
            return userId;
        }

        @Override
        protected boolean doesUserHaveChannelRestrictions() {
            return restricted;
        }

        void setRequest(HttpServletRequest request) {
            this.request = request;
        }
    }

    private ControllerFactory previousFactory;
    private AssistantService service;
    private ClaudeServicePlugin plugin;
    private TestServlet servlet;

    @Before
    public void setUp() throws Exception {
        service = mock(AssistantService.class);
        plugin = mock(ClaudeServicePlugin.class);
        when(plugin.service()).thenReturn(service);
        ExtensionController extensions = mock(ExtensionController.class);
        when(extensions.getServicePlugins()).thenReturn(Map.of(ClaudeServletInterface.PLUGIN_POINT, plugin));
        ControllerFactory factory = mock(ControllerFactory.class);
        when(factory.createExtensionController()).thenReturn(extensions);
        previousFactory = swapFactory(factory);

        servlet = mock(TestServlet.class, withSettings().defaultAnswer(Answers.CALLS_REAL_METHODS));
        servlet.userId = USER;
        HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.getRemoteAddr()).thenReturn("127.0.0.1");
        servlet.setRequest(request);
    }

    @After
    public void restoreFactory() throws Exception {
        swapFactory(previousFactory);
    }

    private static ControllerFactory swapFactory(ControllerFactory factory) throws Exception {
        Field field = ControllerFactory.class.getDeclaredField("factory");
        field.setAccessible(true);
        ControllerFactory previous = (ControllerFactory) field.get(null);
        field.set(null, factory);
        return previous;
    }

    private static int status(Runnable call) {
        try {
            call.run();
        } catch (MirthApiException e) {
            return e.getResponse().getStatus();
        }
        fail("Expected an HTTP error");
        return -1;
    }

    @Test
    public void anEmptyQuestionIsABadRequest() {
        assertEquals(400, status(() -> servlet.chat("{\"message\":\"  \"}")));
    }

    @Test
    public void invalidJsonIsABadRequest() {
        assertEquals(400, status(() -> servlet.chat("{not json")));
        assertEquals(400, status(() -> servlet.confirm("job-1", "[")));
    }

    @Test
    public void usersWithChannelRestrictionsCannotChat() throws Exception {
        servlet.restricted = true;
        assertEquals(403, status(() -> servlet.chat("{\"message\":\"Which channels are there?\"}")));
        verify(service, never()).startChat(anyInt(), any(), any(), any(), any(), anyBoolean());
    }

    @Test
    public void aChatStartsForTheCurrentUser() throws Exception {
        ChatJob job = new ChatJob(new Conversation(USER), "127.0.0.1");
        when(service.startChat(eq(USER), eq("127.0.0.1"), any(), eq("Hello"), any(), eq(false))).thenReturn(job);
        String out = servlet.chat("{\"message\":\"Hello\",\"mask\":false}");
        assertTrue(out, out.contains(job.id));
    }

    @Test
    public void aBusyConversationIsAConflict() throws Exception {
        when(service.startChat(anyInt(), any(), any(), any(), any(), anyBoolean())).thenThrow(new IllegalStateException("busy"));
        assertEquals(409, status(() -> servlet.chat("{\"message\":\"Hello\"}")));
    }

    @Test
    public void anotherUsersOrAnExpiredJobIsNotFound() {
        when(service.job("job-1", USER)).thenThrow(new IllegalArgumentException("Job not found or expired."));
        assertEquals(404, status(() -> servlet.getJob("job-1", 0)));
        assertEquals(404, status(() -> servlet.confirm("job-1", "{\"actionId\":\"a\",\"approved\":true}")));
        assertEquals(404, status(() -> servlet.cancel("job-1")));
    }

    @Test
    public void aDecisionThatIsNoLongerWaitingIsAConflict() {
        ChatJob job = new ChatJob(new Conversation(USER), "127.0.0.1");
        when(service.job("job-1", USER)).thenReturn(job);
        when(service.decide(eq(job), eq("a"), eq(true), any(), eq("127.0.0.1"))).thenThrow(new IllegalStateException("This action is no longer waiting for a decision."));
        assertEquals(409, status(() -> servlet.confirm("job-1", "{\"actionId\":\"a\",\"approved\":true}")));
        org.mockito.Mockito.doThrow(new IllegalStateException("no longer waiting")).when(service).decideReview(eq(job), anyString(), anyBoolean(), any());
        assertEquals(409, status(() -> servlet.review("job-1", "{\"reviewId\":\"r\",\"approved\":true}")));
    }

    @Test
    public void settingsWithAnInvalidMaskPatternAreNotSaved() throws Exception {
        when(service.settings()).thenReturn(new Settings("sk-test", "", null, null, 0, "", null, null, 0, null, null, null));
        assertEquals(400, status(() -> servlet.setSettings("{\"maskPatterns\":\"([unclosed\"}")));
        verify(plugin, never()).save(any());
    }
}
