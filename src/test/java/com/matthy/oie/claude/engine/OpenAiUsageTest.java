/*
 * This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0.
 * If a copy of the MPL was not distributed with this file, You can obtain one at
 * https://mozilla.org/MPL/2.0/.
 */

package com.matthy.oie.claude.engine;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/** The usage lines the OpenAI-compatible loop writes to the server log. */
public class OpenAiUsageTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static JsonNode message(String json) throws Exception {
        return MAPPER.readTree(json);
    }

    @Test
    public void cachedTokensAreReportedApartFromTheInput() throws Exception {
        SdkModelLoop.Usage question = new SdkModelLoop.Usage();
        JsonNode first = message("{\"finish_reason\":\"tool_calls\",\"response_model\":\"gpt-4.1\","
                + "\"response_usage\":{\"prompt_tokens\":1200,\"completion_tokens\":30,\"prompt_tokens_details\":{\"cached_tokens\":1024}}}");
        JsonNode second = message("{\"finish_reason\":\"stop\",\"response_model\":\"gpt-4.1\","
                + "\"response_usage\":{\"prompt_tokens\":1500,\"completion_tokens\":200}}");

        assertEquals("AI Assistant usage: conversation 3fa1c2 call 1, model gpt-4.1, input 176, cache read 1024, output 30, stop tool_calls",
                OpenAiCompatibleLoop.usageLine("3fa1c2", 1, first, question));
        assertEquals("AI Assistant usage: conversation 3fa1c2 call 2, model gpt-4.1, input 1500, cache read 0, output 200, stop stop",
                OpenAiCompatibleLoop.usageLine("3fa1c2", 2, second, question));
        assertEquals("AI Assistant usage: conversation 3fa1c2 question, 2 calls: input 1.676 (cache read 1.024, cache write 0), output 230 tokens",
                question.describe("3fa1c2"));
    }

    @Test
    public void responsesUsageKeepsCachedTokensApartFromTheInput() throws Exception {
        SdkModelLoop.Usage question = new SdkModelLoop.Usage();
        JsonNode response = message("{\"status\":\"completed\",\"model\":\"synthetic-model\",\"output\":[],"
                + "\"usage\":{\"input_tokens\":1200,\"output_tokens\":80,\"input_tokens_details\":{\"cached_tokens\":1024}}}");
        com.fasterxml.jackson.databind.node.ObjectNode reply = OpenAiCompatibleLoop.assistantMessage(response, true);
        reply.put("response_model", response.path("model").asText());
        reply.set("response_usage", response.path("usage"));

        assertEquals("AI Assistant usage: conversation 3fa1c2 call 1, model synthetic-model, input 176, cache read 1024, output 80, stop stop",
                OpenAiCompatibleLoop.usageLine("3fa1c2", 1, reply, question));
        assertEquals("AI Assistant usage: conversation 3fa1c2 question, 1 call: input 176 (cache read 1.024, cache write 0), output 80 tokens",
                question.describe("3fa1c2"));
    }

    @Test
    public void aServerWithoutUsageGetsALineThatSaysSo() throws Exception {
        SdkModelLoop.Usage question = new SdkModelLoop.Usage();
        JsonNode reply = message("{\"finish_reason\":\"stop\",\"response_model\":\"llama3.1\"}");

        assertEquals("AI Assistant usage: conversation 3fa1c2 call 1, model llama3.1, usage not reported by the model server, stop stop",
                OpenAiCompatibleLoop.usageLine("3fa1c2", 1, reply, question));
        assertEquals(1, question.calls);
    }
}
