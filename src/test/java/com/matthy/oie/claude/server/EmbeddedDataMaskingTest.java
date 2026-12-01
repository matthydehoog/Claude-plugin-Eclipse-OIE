/*
 * This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0.
 * If a copy of the MPL was not distributed with this file, You can obtain one at
 * https://mozilla.org/MPL/2.0/.
 */

package com.matthy.oie.claude.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Patient data written inside string literals, with another HL7 field separator, in FHIR fields
 * outside name/identifier, and in a destination's filled-in settings. Made-up data throughout.
 */
public class EmbeddedDataMaskingTest {

    private final Masker masker = new Masker("");

    private static void assertHidden(String masked, String... values) {
        for (String value : values) {
            assertFalse(value + " in: " + masked, masked.contains(value));
        }
    }

    // ------------------------------------------------------------------ HL7 in string literals

    @Test
    public void hl7InAScriptStringWithEscapedSeparators() {
        String script = "var t = \"MSH|^~\\\\&|A|B|C|D|20260101||ADT^A04|1|P|2.5.1\\rPID|1||12345^^^HOSP^MR||Jansen^Piet||19800101|M\\r\";";
        String masked = masker.mask(script);
        assertHidden(masked, "12345", "Jansen", "19800101");
        // Still a valid literal with the same escapes, and the rest of the message readable.
        assertTrue(masked, masked.startsWith("var t = \"MSH|^~\\\\&|A|B|C|D|20260101||ADT^A04|1|P|2.5.1\\rPID|1||***||***||***|M\\r\";"));
    }

    @Test
    public void hl7BuiltByConcatenationOneSegmentPerLine() {
        String script = "var t = \"MSH|^~\\\\&|A|B\\r\" +\n    \"PID|1||12345^^^HOSP^MR||Jansen^Piet||19800101|M\\r\";";
        assertHidden(masker.mask(script), "12345", "Jansen", "19800101");
        // Without escapes: a literal that starts with a segment.
        assertHidden(masker.mask("var pid = 'PID|1||12345^^^HOSP^MR||Jansen^Piet||19800101|M';"), "12345", "Jansen", "19800101");
    }

    @Test
    public void hl7InsideAJsonString() {
        String json = "{\"hl7\":\"MSH|^~\\\\&|A\\rPID|1||12345^^^HOSP^MR||Jansen^Piet||19800101|M\\r\"}";
        String masked = masker.mask(json);
        assertHidden(masked, "12345", "Jansen", "19800101");
        assertTrue(masked, masked.startsWith("{\"hl7\":\"MSH|"));
    }

    @Test
    public void scriptCodeAndOrdinaryStringsStayReadable() {
        String script = "var name = msg['PID']['PID.5']['PID.5.1'].toString();\nlogger.info(\"Done for \" + channelName + \"\\n\");\nvar x = 'it\\'s fine';";
        assertEquals(script, masker.mask(script));
    }

    // ------------------------------------------------------------------ other field separator

    @Test
    public void nteAndLongTextWithAnotherFieldSeparator() {
        String msg = "MSH#^~\\&#A#B\rPID#1##12345^^^HOSP^MR##Jansen^Piet##19800101#M\r"
                + "NTE#1#L#Called Mrs Jansen about results\rOBX#1#TX#NOTE##Patient reports dizziness since yesterday afternoon\r";
        String masked = masker.mask(msg);
        assertHidden(masked, "12345", "Called Mrs Jansen", "dizziness");
        assertTrue(masked, masked.contains("NTE#1#L#***"));
        assertTrue(masked, masked.contains("OBX#1#TX#NOTE##***"));
    }

    @Test
    public void threeCapitalsWithoutAnMshAreNotTreatedAsHl7() {
        String log = "ERR#this is a long log line about a failed connection to the archive host\r";
        assertEquals(log, masker.mask(log));
    }

    // ------------------------------------------------------------------ FHIR

    @Test
    public void patientIdAndDateOfDeath() {
        String json = "{\"resourceType\":\"Patient\",\"id\":\"H0012345\",\"deceasedDateTime\":\"2025-03-01\",\"gender\":\"female\"}";
        String masked = masker.mask(json);
        assertHidden(masked, "H0012345", "2025-03-01");
        assertTrue(masked, masked.contains("\"gender\":\"female\""));

        String xml = "<Patient xmlns=\"http://hl7.org/fhir\"><id value=\"H0012345\"/><gender value=\"female\"/><deceasedDateTime value=\"2025-03-01\"/></Patient>";
        String maskedXml = masker.mask(xml);
        assertHidden(maskedXml, "H0012345", "2025-03-01");
        assertTrue(maskedXml, maskedXml.contains("<gender value=\"female\"/>"));
    }

    @Test
    public void masterIdentifierAndReferencesToAPatient() {
        String json = "{\"resourceType\":\"DocumentReference\",\"id\":\"doc-1\",\"masterIdentifier\":{\"value\":\"DOC-H0012345\"},"
                + "\"subject\":{\"reference\":\"Patient/H0012345\"},\"custodian\":{\"reference\":\"Organization/hosp-1\"}}";
        String masked = masker.mask(json);
        assertHidden(masked, "H0012345");
        assertTrue(masked, masked.contains("\"reference\":\"Patient/***\""));
        // Only references to a person: an organization and the document's own id stay.
        assertTrue(masked, masked.contains("\"reference\":\"Organization/hosp-1\""));
        assertTrue(masked, masked.contains("\"id\":\"doc-1\""));

        String bundle = "{\"resourceType\":\"Bundle\",\"entry\":[{\"fullUrl\":\"https://fhir.example/Patient/H0012345\"}]}";
        assertTrue(masker.mask(bundle), masker.mask(bundle).contains("\"fullUrl\":\"https://fhir.example/Patient/***\""));

        String xml = "<DocumentReference xmlns=\"http://hl7.org/fhir\"><masterIdentifier><value value=\"DOC-H0012345\"/></masterIdentifier>"
                + "<subject><reference value=\"Patient/H0012345\"/></subject></DocumentReference>";
        String maskedXml = masker.mask(xml);
        assertHidden(maskedXml, "H0012345");
        assertTrue(maskedXml, maskedXml.contains("<reference value=\"Patient/***\"/>"));
    }

    @Test
    public void fhirInsideAJsonString() {
        String json = "{\"payload\":\"{\\\"resourceType\\\":\\\"Patient\\\",\\\"identifier\\\":[{\\\"value\\\":\\\"12345\\\"}],\\\"name\\\":[{\\\"family\\\":\\\"Jansen\\\"}]}\"}";
        String masked = masker.mask(json);
        assertHidden(masked, "12345", "Jansen");
        assertTrue(masked, masked.contains("\\\"resourceType\\\":\\\"Patient\\\""));
    }

    // ------------------------------------------------------------------ Sent content

    @Test
    public void filledInSettingsAreMaskedAndFixedTextStays() {
        String configured = "<com.mirth.connect.connectors.http.HttpDispatcherProperties><host>https://ehr.example/patients/${mrn}?name=${patientName}</host>"
                + "<content>${message.encodedData}</content><method>post</method></com.mirth.connect.connectors.http.HttpDispatcherProperties>";
        String sent = "<com.mirth.connect.connectors.http.HttpDispatcherProperties><host>https://ehr.example/patients/100234?name=ELENA RIVERA</host>"
                + "<content>{\"status\":\"ok\"}</content><method>post</method></com.mirth.connect.connectors.http.HttpDispatcherProperties>";
        String masked = SentValues.mask(configured, sent);
        assertEquals("<com.mirth.connect.connectors.http.HttpDispatcherProperties><host>https://ehr.example/patients/***?name=***</host>"
                + "<content>{\"status\":\"ok\"}</content><method>post</method></com.mirth.connect.connectors.http.HttpDispatcherProperties>", masked);
        // Nothing configured with a variable: unchanged.
        assertEquals(sent, SentValues.mask("<host>https://ehr.example</host>", sent));
    }
}
