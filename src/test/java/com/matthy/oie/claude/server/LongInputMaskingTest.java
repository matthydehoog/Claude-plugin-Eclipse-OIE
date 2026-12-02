/*
 * This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0.
 * If a copy of the MPL was not distributed with this file, You can obtain one at
 * https://mozilla.org/MPL/2.0/.
 */

package com.matthy.oie.claude.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;

import org.junit.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/** Long synthetic tool arguments must retain masking without exhausting the regex stack. */
public class LongInputMaskingTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String LONG_TEXT = "x".repeat(20000);
    private final Masker masker = new Masker("");

    @Test
    public void longScriptArgumentsStayReadable() throws Exception {
        String script = "var value = '" + LONG_TEXT + "';\nlogger.info(\"Done\");";
        String arguments = JSON.createObjectNode().put("script", script).toString();

        assertEquals(arguments, masker.mask(arguments));
        assertEquals(arguments, Masker.maskCredentials(arguments));
    }

    @Test
    public void longEscapedLiteralsKeepTheirQuotesAndBackslashes() throws Exception {
        String script = "var value = \"" + Masker.escapeLiteral("escaped \"quote\" and \\".repeat(2000), '"') + "\";";
        String arguments = JSON.createObjectNode().put("script", script).toString();

        assertEquals(arguments, masker.mask(arguments));
        assertEquals(script, JSON.readTree(masker.mask(arguments)).path("script").asText());
    }

    @Test
    public void anUnterminatedLongLiteralDoesNotHideTheFollowingCredential() {
        String prefix = "var value = \"" + LONG_TEXT + ";\n";
        assertEquals(prefix + "var password = '***';", masker.mask(prefix + "var password = 'synthetic-secret';"));
    }

    @Test
    public void longCredentialLiteralsAreMaskedWithMaskingOnAndOff() {
        for (String secret : new String[] { LONG_TEXT, "escaped\\\"quote".repeat(2000) }) {
            for (String template : new String[] {
                    "var password = \"%s\";",
                    "conn.setRequestProperty('Authorization', \"%s\");",
                    "client.setApiKey(\"%s\");",
                    "createDatabaseConnection('driver', 'jdbc:example', 'user', \"%s\");" }) {
                String input = String.format(template, secret);
                String expected = String.format(template, "***");
                assertEquals(expected, Masker.maskCredentials(input));
                assertEquals(expected, masker.mask(input));
            }
        }
    }

    @Test
    public void longCredentialPlaceholdersRemainReadable() {
        for (String value : new String[] { LONG_TEXT + "${db.password}", "${db.password}" + LONG_TEXT }) {
            String script = "var password = '" + value + "';";
            assertEquals(script, Masker.maskCredentials(script));
            assertEquals(script, masker.mask(script));
        }
    }

    @Test
    public void longDatabaseArgumentsStillMaskThePassword() {
        String prefix = "createDatabaseConnection('driver', 'jdbc:example:" + LONG_TEXT + "', 'user', ";
        assertEquals(prefix + "'***')", Masker.maskCredentials(prefix + "'synthetic-secret')"));
    }

    @Test
    public void longHl7ValuesAreMaskedIncludingOtherFieldSeparators() {
        for (String separator : new String[] { "|", "#" }) {
            String header = "MSH" + separator + "^~\\&" + separator + "TEST\r";
            String message = header + "PID" + separator + "1" + separator + separator + LONG_TEXT + "\r"
                    + "OBX" + separator + "1" + separator + "TX" + separator + "NOTE" + separator + separator + LONG_TEXT + "\r"
                    + "NTE" + separator + "1" + separator + "L" + separator + LONG_TEXT + "\r";

            String masked = masker.mask(message);

            assertFalse(masked.contains(LONG_TEXT));
            assertTrue(masked.contains("PID" + separator + "1" + separator + separator + "***"));
            assertTrue(masked.contains("OBX" + separator + "1" + separator + "TX" + separator + "NOTE" + separator + separator + "***"));
            assertTrue(masked.contains("NTE" + separator + "1" + separator + "L" + separator + "***"));
        }
    }

    @Test
    public void longHl7InsideToolArgumentsIsStillMasked() throws Exception {
        String hl7 = "MSH|^~\\&|TEST\rPID|1||synthetic-id||Example^Patient\rNTE|1|L|" + LONG_TEXT + "\r";
        String arguments = JSON.createObjectNode().put("script", "var msg = \"" + Masker.escapeLiteral(hl7, '"') + "\";").toString();

        String masked = masker.mask(arguments);

        assertFalse(masked.contains("synthetic-id"));
        assertFalse(masked.contains("Example"));
        assertFalse(masked.contains(LONG_TEXT));
        assertTrue(JSON.readTree(masked).path("script").asText().contains("NTE|1|L|***"));
    }

    @Test
    public void aLongFhirFixtureInsideJsonKeepsStructureAndMasking() throws Exception {
        String fixture;
        try (java.io.InputStream input = getClass().getResourceAsStream("/fhir/patient-example.json")) {
            fixture = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
        com.fasterxml.jackson.databind.node.ObjectNode patient = (com.fasterxml.jackson.databind.node.ObjectNode) JSON.readTree(fixture);
        patient.put("syntheticPadding", LONG_TEXT);
        String arguments = JSON.createObjectNode().put("payload", patient.toString()).toString();

        JsonNode masked = JSON.readTree(JSON.readTree(masker.mask(arguments)).path("payload").asText());

        assertEquals("Patient", masked.path("resourceType").asText());
        assertEquals("male", masked.path("gender").asText());
        assertEquals("***", masked.path("name").asText());
        assertEquals(LONG_TEXT, masked.path("syntheticPadding").asText());
        assertFalse(masked.toString().contains("Chalmers"));
    }
}
