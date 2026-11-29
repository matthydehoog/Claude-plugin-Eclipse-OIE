/*
 * This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0.
 * If a copy of the MPL was not distributed with this file, You can obtain one at
 * https://mozilla.org/MPL/2.0/.
 */

package com.matthy.oie.claude.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

public class MarkdownTest {

    @Test
    public void theFileNameIsTheFirstHeading() {
        assertEquals("OIE XC ORM HAGA v_2_8_5 - documentation.md",
                Markdown.fileName("Some intro\n# OIE XC ORM HAGA v_2_8_5: **documentation**\n\n## Purpose\n", "x.md"));
    }

    @Test
    public void forbiddenCharactersAndEdgesAreCleanedUp() {
        assertEquals("a - b - c.md", Markdown.fileName("# a/b:c?", "x.md"));
        assertEquals("Lab results.md", Markdown.fileName("# ...Lab results... ##", "x.md"));
    }

    @Test
    public void withoutAHeadingTheFallbackIsUsed() {
        assertEquals("x.md", Markdown.fileName("No heading\n## Only a level 2 heading", "x.md"));
        assertEquals("x.md", Markdown.fileName("# ...", "x.md"));
        assertEquals("x.md", Markdown.fileName(null, "x.md"));
    }

    @Test
    public void codeBlocksGetACopyLinkAndAreCollectedExactly() {
        List<String> blocks = new ArrayList<>();
        blocks.add("earlier answer");
        String html = Markdown.toHtml("Fix:\n\n```javascript\nif (a < b && c) {\n    return '<x>';\n}\n```\n\nDone.", blocks);
        // The block exactly as written: no fences, no language tag, no trailing newline, not escaped.
        assertEquals(List.of("earlier answer", "if (a < b && c) {\n    return '<x>';\n}"), blocks);
        assertTrue(html, html.contains("<div class=\"copy\"><a href=\"copy:1\">Copy</a></div><pre>if (a &lt; b &amp;&amp; c) {"));
    }

    @Test
    public void aCodeBlockInsideAListItemIsRenderedAsCode() {
        List<String> blocks = new ArrayList<>();
        String html = Markdown.toHtml("1. Add this step:\n   ```js\n   var x = 1;\n     if (x) { y(); }\n   ```\n2. Deploy.", blocks);
        assertEquals(List.of("var x = 1;\n  if (x) { y(); }"), blocks);
        assertFalse(html, html.contains("```"));
        assertTrue(html, html.contains("<li>Add this step:<div class=\"copy\">"));
        assertTrue(html, html.contains("</pre></li><li>Deploy.</li></ol>"));
    }

    @Test
    public void blankLinesAroundACodeBlockDoNotRestartTheNumbering() {
        // How models usually write steps with code: blank lines around the indented block.
        List<String> blocks = new ArrayList<>();
        String html = Markdown.toHtml("1. Open the transformer:\n\n   ```\n   Channels\n   ```\n\n2. Add a step:\n\n   ```\n   Add New Step\n   ```\n\n3. Deploy.", blocks);
        assertEquals(List.of("Channels", "Add New Step"), blocks);
        assertEquals(1, html.split("<ol", -1).length - 1); // one list, so the steps are numbered 1, 2, 3
        assertTrue(html, html.contains("<li>Add a step:<div class=\"copy\">"));
        assertTrue(html, html.endsWith("<li>Deploy.</li></ol>"));
    }

    @Test
    public void aListThatContinuesAfterAParagraphKeepsItsNumber() {
        String html = Markdown.toHtml("1. First\n\nSome text.\n\n2. Second");
        assertTrue(html, html.contains("<ol start=\"1\"><li>First</li></ol><p>Some text.</p><ol start=\"2\"><li>Second</li></ol>"));
    }

    @Test
    public void aParagraphAfterAListEndsTheList() {
        assertTrue(Markdown.toHtml("- a\n\nAfter.").endsWith("</ul><p>After.</p>"));
    }

    @Test
    public void withoutAListThereIsNoCopyLink() {
        assertFalse(Markdown.toHtml("```\nx\n```").contains("copy:"));
    }
}
