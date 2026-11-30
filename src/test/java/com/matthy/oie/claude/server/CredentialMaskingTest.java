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

/** Issue #3: credentials in URLs, HTTP headers and scripts, masked or with masking off. */
public class CredentialMaskingTest {

    private final Masker masker = new Masker(null);

    private static String creds(String text) {
        return Masker.maskCredentials(text);
    }

    /** The issue's "done when": SFTP URL, HTTP Sender Authorization header and a script password. */
    @Test
    public void aChannelWithAnSftpUrlAnAuthorizationHeaderAndAScriptPasswordShowsNoneOfThem() {
        String channel = "<channel>"
                + "<destinationConnectors><connector><properties class=\"com.mirth.connect.connectors.file.FileDispatcherProperties\">"
                + "<scheme>SFTP</scheme><host>sftp://lab:Sftp-S3cret@files.example.org/out</host></properties></connector>"
                + "<connector><properties class=\"com.mirth.connect.connectors.http.HttpDispatcherProperties\">"
                + "<host>https://api.example.org/orders</host>"
                + "<headers class=\"linked-hash-map\">\n  <entry>\n    <string>Authorization</string>\n    <list>\n"
                + "      <string>Basic bGFiOkh0dHAtUzNjcmV0</string>\n    </list>\n  </entry>\n"
                + "  <entry>\n    <string>X-API-Key</string>\n    <list>\n      <string>k3y-Abc-123</string>\n    </list>\n  </entry>\n"
                + "  <entry>\n    <string>Content-Type</string>\n    <list>\n      <string>application/json</string>\n    </list>\n  </entry>\n"
                + "</headers></properties></connector></destinationConnectors>"
                // XStream escapes the quotes in scripts.
                + "<script>var password = &quot;Scr1pt-S3cret&quot;;\nvar user = &quot;lab&quot;;</script>"
                + "</channel>";
        for (String out : new String[] {creds(channel), masker.mask(channel)}) {
            for (String secret : new String[] {"Sftp-S3cret", "bGFiOkh0dHAtUzNjcmV0", "k3y-Abc-123", "Scr1pt-S3cret"}) {
                assertFalse(secret + " in " + out, out.contains(secret));
            }
            assertTrue(out, out.contains("sftp://lab:***@files.example.org/out"));
            assertTrue(out, out.contains("<string>Basic ***</string>"));
            assertTrue(out, out.contains("<string>X-API-Key</string>"));
            assertTrue(out, out.contains("<string>application/json</string>"));
            // Unescaped and masked; the quotes come back as plain quotes, which XML text allows.
            assertTrue(out, out.contains("var password = \"***\";"));
            assertTrue(out, out.contains("var user = \"lab\";"));
        }
    }

    @Test
    public void scriptLiteralsNamedLikeASecretAreMasked() {
        assertEquals("var password = '***';", creds("var password = 'S3cret!';"));
        assertEquals("var dbPwd=\"***\";", creds("var dbPwd=\"S3cret!\";"));
        assertEquals("{ apiKey: '***', user: 'lab' }", creds("{ apiKey: 'k3y', user: 'lab' }"));
        assertEquals("{\"client_secret\": \"***\"}", creds("{\"client_secret\": \"abc def\"}"));
        assertEquals("if (token === '***') {", creds("if (token === 'abc123') {"));
        assertEquals("var pw = 'a\\'b'; var password = '***';", creds("var pw = 'a\\'b'; var password = 'it\\'s';"));
    }

    @Test
    public void headerAndParameterArgumentsAreMasked() {
        assertEquals("conn.setRequestProperty('Authorization', '***' + x);", creds("conn.setRequestProperty('Authorization', 'Basic ' + x);"));
        assertEquals("post.setHeader(\"X-API-Key\", \"***\");", creds("post.setHeader(\"X-API-Key\", \"k3y-123\");"));
        assertEquals("channelMap.put('password', '***');", creds("channelMap.put('password', 'S3cret!');"));
        assertEquals("ds.setPassword(\"***\");", creds("ds.setPassword(\"S3cret!\");"));
        assertEquals("client.setApiKey('***')", creds("client.setApiKey('k3y')"));
    }

    @Test
    public void thePasswordArgumentOfCreateDatabaseConnectionIsMasked() {
        assertEquals("DatabaseConnectionFactory.createDatabaseConnection('org.postgresql.Driver', 'jdbc:postgresql://db/lab', 'lab', '***');",
                creds("DatabaseConnectionFactory.createDatabaseConnection('org.postgresql.Driver', 'jdbc:postgresql://db/lab', 'lab', 'S3cret!');"));
        assertEquals("createDatabaseConnection($cfg('driver'), $cfg('url'), 'lab', \"***\")",
                creds("createDatabaseConnection($cfg('driver'), $cfg('url'), 'lab', \"S3cret!\")"));
    }

    @Test
    public void authorizationValuesAndHeaderLinesAreMasked() {
        assertEquals("Authorization: Bearer ***", creds("Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.abc"));
        assertEquals("var auth = 'Basic ***';", creds("var auth = 'Basic dXNlcjpwYXNz';"));
        assertEquals("HEADERS:\nX-API-Key: ***\nAccept: */*", creds("HEADERS:\nX-API-Key: k3y-123\nAccept: */*"));
        assertEquals("Ocp-Apim-Subscription-Key: ***", creds("Ocp-Apim-Subscription-Key: 0123abcd"));
    }

    /** Code and text that only look like a credential stay readable. */
    @Test
    public void namesValuesAndCodeWithoutALiteralStayReadable() {
        for (String text : new String[] {
                "var password = $cfg('dbPassword');",
                "var password = configurationMap.get('db.password');",
                "var password = getPassword();",
                "if (password == null) {",
                "var token = '${api.token}';",
                "jdbc:sqlserver://db;password=${lab.db.password}",
                "createDatabaseConnection(driver, url, user, password)",
                "createDatabaseConnection(driver, url, user, '${db.password}')",
                "OBX|1|ST|BMP^Basic metabolic panel||normal",
                "Basic Authentication failed for user lab",
                "Authorization: ${auth.header}",
                "Authorization: Bearer ${token}",
                "var auth = 'Bearer ${token}';",
                // As OIE serializes an HTTP Sender header filled from a variable (all 1181 in real exports).
                "<headers class=\"linked-hash-map\"><entry><string>authorization</string><list><string>Bearer ${token}</string></list></entry></headers>",
                "channelMap.put('passwordChanged', true);",
                "<string>Content-Type</string><list><string>application/json</string></list>",
                "http://host:8080/path mailto:a@b",
                "<passwordEnabled>false</passwordEnabled><useTokenAuth>true</useTokenAuth>"}) {
            assertEquals(text, creds(text));
        }
    }

    @Test
    public void maskingTwiceChangesNothing() {
        String once = creds("var password = 'S3cret!'; Authorization: Basic dXNlcjpwYXNz; sftp://a:b@c");
        assertEquals(once, creds(once));
        assertEquals(once, masker.mask(once));
    }
}
