/*
 * This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0.
 * If a copy of the MPL was not distributed with this file, You can obtain one at
 * https://mozilla.org/MPL/2.0/.
 */

package com.matthy.oie.claude.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mirth.connect.model.Channel;
import com.mirth.connect.model.Connector;
import com.mirth.connect.model.ServerEventContext;
import com.mirth.connect.model.converters.ObjectXMLSerializer;
import com.mirth.connect.server.controllers.ChannelController;
import com.mirth.connect.server.controllers.ConfigurationController;
import com.mirth.connect.server.controllers.ControllerFactory;

/** The tool set: the permission map, and the channel writes with their revision check. */
public class OieToolsTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final ServerEventContext CTX = new ServerEventContext(7);

    private ControllerFactory previousFactory;
    private ChannelController channels;
    private OieTools tools;

    @BeforeClass
    public static void initSerializer() throws Exception {
        ObjectXMLSerializer.getInstance().init("4.6.0");
    }

    @Before
    public void setUp() throws Exception {
        channels = mock(ChannelController.class);
        ConfigurationController configuration = mock(ConfigurationController.class);
        when(configuration.getChannelMetadata()).thenReturn(new HashMap<>());
        when(configuration.getChannelTags()).thenReturn(Collections.emptySet());
        ControllerFactory factory = mock(ControllerFactory.class);
        when(factory.createChannelController()).thenReturn(channels);
        when(factory.createConfigurationController()).thenReturn(configuration);
        previousFactory = swapFactory(factory);
        tools = new OieTools(new Masker(""));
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

    private static Channel channel(String id, String name, int revision) {
        Channel channel = new Channel(); // the no-argument constructor sets up the connector lists
        channel.setId(id);
        channel.setName(name);
        channel.setRevision(revision);
        channel.setDescription("Old description");
        Connector source = new Connector("Source");
        source.setMetaDataId(0);
        source.setTransportName("Channel Reader");
        channel.setSourceConnector(source);
        Connector destination = new Connector("Destination 1");
        destination.setMetaDataId(1);
        destination.setTransportName("Channel Writer");
        channel.setNextMetaDataId(1);
        channel.addDestination(destination);
        return channel;
    }

    private static ObjectNode input(String... pairs) {
        ObjectNode in = MAPPER.createObjectNode();
        for (int i = 0; i < pairs.length; i += 2) {
            in.put(pairs[i], pairs[i + 1]);
        }
        return in;
    }

    // ------------------------------------------------------------------ permission map

    @Test
    public void everyToolHasAnOiePermission() {
        // A tool missing from OPERATIONS would skip the permission check (it fails open).
        Set<String> tools = new TreeSet<>();
        for (OieTools.Spec spec : this.tools.specs()) {
            tools.add(spec.name);
        }
        assertEquals(tools, new TreeSet<>(OieTools.OPERATIONS.keySet()));
    }

    /** The server log is checked as OIE's Server Log servlet registers it: "Server Log#getMirthServerLogs". */
    @Test
    public void serverLogIsCheckedAsTheServerLogExtensionOperation() {
        com.mirth.connect.client.core.Operation log = OieTools.operation("oie_server_log");
        assertTrue(log instanceof com.mirth.connect.client.core.ExtensionOperation);
        assertEquals("Server Log#getMirthServerLogs", log.getName());
        assertEquals("getChannel", OieTools.operation("oie_get_channel").getName());
        assertFalse(OieTools.operation("oie_get_channel") instanceof com.mirth.connect.client.core.ExtensionOperation);
        assertEquals(null, OieTools.operation("oie_no_such_tool"));
        assertTrue(OieTools.OPERATIONS.keySet().containsAll(OieTools.OPERATION_EXTENSIONS.keySet()));
    }

    @Test
    public void writeToolsAreActionsAndReadToolsAreNot() {
        for (String name : new String[] { "oie_create_channel", "oie_deploy_channel", "oie_update_channel_description" }) {
            assertTrue(name, tools.isAction(name));
        }
        for (String name : new String[] { "oie_list_channels", "oie_get_channel", "oie_events" }) {
            assertFalse(name, tools.isAction(name));
        }
    }

    // ------------------------------------------------------------------ saving a changed channel

    @Test
    public void aChannelChangeIsSavedAtTheRevisionClaudeRead() throws Exception {
        Channel current = channel("ch-1", "ADT in", 3);
        when(channels.getChannelById("ch-1")).thenReturn(current);
        when(channels.updateChannel(any(), any(), anyBoolean(), any())).thenReturn(true);

        OieTools.PreparedAction action = tools.prepare("oie_update_channel_description", input("channel", "ch-1", "description", "Receives ADT"));
        String result = action.runner.run(CTX);

        assertTrue(result, result.startsWith("Description saved"));
        ArgumentCaptor<Channel> saved = ArgumentCaptor.forClass(Channel.class);
        verify(channels).updateChannel(saved.capture(), eq(CTX), eq(true), any());
        assertEquals("Receives ADT", saved.getValue().getDescription());
        assertEquals("Old description", current.getDescription()); // a copy was saved, not the cached channel
    }

    @Test
    public void aChannelChangedInTheMeantimeIsNotSaved() throws Exception {
        when(channels.getChannelById("ch-1")).thenReturn(channel("ch-1", "ADT in", 3));
        OieTools.PreparedAction action = tools.prepare("oie_update_channel_description", input("channel", "ch-1", "description", "Receives ADT"));

        // Someone saved the channel while the approval dialog was open.
        when(channels.getChannelById("ch-1")).thenReturn(channel("ch-1", "ADT in", 4));
        String result = action.runner.run(CTX);

        assertTrue(result, result.contains("has changed in the meantime (revision 4 instead of 3)"));
        verify(channels, never()).updateChannel(any(), any(), anyBoolean(), any());
    }

    // ------------------------------------------------------------------ creating a channel

    @Test
    public void aNewChannelGetsANewIdAndIsCreatedDisabled() throws Exception {
        when(channels.getChannels(null)).thenReturn(new ArrayList<>());
        when(channels.updateChannel(any(), any(), anyBoolean(), any())).thenReturn(true);
        String xml = ObjectXMLSerializer.getInstance().serialize(channel("copied-id", "Lab results out", 12));

        OieTools.PreparedAction action = tools.prepare("oie_create_channel", input("channel", xml));
        assertTrue(action.detail, action.detail.startsWith("Create channel 'Lab results out'"));
        String result = action.runner.run(CTX);

        assertTrue(result, result.contains("has been created"));
        ArgumentCaptor<Channel> created = ArgumentCaptor.forClass(Channel.class);
        // override = false: OIE refuses to overwrite an existing channel
        verify(channels).updateChannel(created.capture(), eq(CTX), eq(false), any());
        Channel channel = created.getValue();
        assertNotEquals("copied-id", channel.getId());
        assertEquals(0, (int) channel.getRevision());
        assertFalse(channel.getExportData().getMetadata().isEnabled());
    }

    @Test
    public void aChannelNameThatExistsIsRefused() throws Exception {
        List<Channel> existing = new ArrayList<>();
        existing.add(channel("ch-1", "Lab Results Out", 1));
        when(channels.getChannels(null)).thenReturn(existing);
        String xml = ObjectXMLSerializer.getInstance().serialize(channel("copied-id", "lab results out", 12));
        try {
            tools.prepare("oie_create_channel", input("channel", xml));
            fail("A duplicate name must be refused");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("already exists"));
        }
    }

    @Test
    public void aChannelCreatedByNameInTheMeantimeIsNotCreatedTwice() throws Exception {
        List<Channel> existing = new ArrayList<>();
        when(channels.getChannels(null)).thenReturn(existing);
        String xml = ObjectXMLSerializer.getInstance().serialize(channel("copied-id", "Lab results out", 12));
        OieTools.PreparedAction action = tools.prepare("oie_create_channel", input("channel", xml));

        existing.add(channel("ch-9", "Lab results out", 1));
        String result = action.runner.run(CTX);

        assertTrue(result, result.startsWith("Not created"));
        verify(channels, never()).updateChannel(any(), any(), anyBoolean(), any());
    }
}
