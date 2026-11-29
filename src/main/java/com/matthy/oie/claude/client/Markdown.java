/*
 * This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0.
 * If a copy of the MPL was not distributed with this file, You can obtain one at
 * https://mozilla.org/MPL/2.0/.
 */

package com.matthy.oie.claude.client;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Minimal Markdown to HTML 3.2 for Swing's JEditorPane: headings, paragraphs, lists, tables, code
 * blocks, bold, italic and inline code. Everything else is shown as escaped text.
 */
final class Markdown {

    private static final Pattern ORDERED = Pattern.compile("^\\s*\\d+[.)]\\s+(.*)$");
    private static final Pattern UNORDERED = Pattern.compile("^\\s*[-*+]\\s+(.*)$");
    private static final Pattern HEADING = Pattern.compile("^(#{1,6})\\s+(.*)$");
    private static final Pattern TABLE_SEPARATOR = Pattern.compile("^\\s*\\|?\\s*:?-{2,}:?\\s*(\\|\\s*:?-{2,}:?\\s*)*\\|?\\s*$");
    private static final Pattern INLINE = Pattern.compile("`([^`]+)`|\\*\\*(.+?)\\*\\*|__(.+?)__|(?<![\\w*])\\*(?!\\s)(.+?)(?<!\\s)\\*(?![\\w*])|(?<!\\w)_(?!\\s)(.+?)(?<!\\s)_(?!\\w)");

    private static final Pattern TITLE = Pattern.compile("(?m)^#\\s+(.+?)[\\s#]*$");

    private Markdown() {}

    /** A file name for a Markdown document: its first level-1 heading, else the fallback. */
    static String fileName(String markdown, String fallback) {
        Matcher m = TITLE.matcher(markdown == null ? "" : markdown);
        if (m.find()) {
            // Drop Markdown emphasis, turn characters Windows forbids into " - ", and trim dots and dashes.
            String name = m.group(1).replaceAll("\\*\\*|__|[*`]", "").replaceAll("\\s*[\\\\/:?\"<>|]+\\s*", " - ").replaceAll("\\s+", " ");
            name = name.substring(0, Math.min(100, name.length())).replaceAll("^[\\s.\\-]+|[\\s.\\-]+$", "");
            if (!name.isEmpty()) {
                return name + ".md";
            }
        }
        return fallback;
    }

    static String toHtml(String markdown) {
        return toHtml(markdown, null);
    }

    /** Link that copies code block N of the transcript (see {@link #toHtml(String, List)}). */
    static final String COPY_LINK = "copy:";

    /**
     * @param codeBlocks when not null, each code block's text is added to it and the block gets a
     *                   Copy link (href {@link #COPY_LINK} + its index in the list)
     */
    static String toHtml(String markdown, List<String> codeBlocks) {
        String[] lines = markdown.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1);
        StringBuilder out = new StringBuilder();
        List<String> paragraph = new ArrayList<>();
        int i = 0;
        while (i < lines.length) {
            String line = lines[i];
            String trimmed = line.trim();

            if (trimmed.startsWith("```")) {
                flush(out, paragraph);
                i = fenced(lines, i, out, codeBlocks);
                continue;
            }
            if (trimmed.isEmpty()) {
                flush(out, paragraph);
                i++;
                continue;
            }
            Matcher heading = HEADING.matcher(trimmed);
            if (heading.matches()) {
                flush(out, paragraph);
                int level = Math.min(heading.group(1).length() + 1, 5);
                out.append("<h").append(level).append('>').append(inline(heading.group(2))).append("</h").append(level).append('>');
                i++;
                continue;
            }
            if (trimmed.matches("^(-{3,}|\\*{3,}|_{3,})$")) {
                flush(out, paragraph);
                out.append("<hr>");
                i++;
                continue;
            }
            if (trimmed.startsWith("|") && i + 1 < lines.length && TABLE_SEPARATOR.matcher(lines[i + 1]).matches()) {
                flush(out, paragraph);
                out.append("<table border=\"1\" cellspacing=\"0\" cellpadding=\"3\"><tr>");
                for (String cell : cells(trimmed)) {
                    out.append("<th>").append(inline(cell)).append("</th>");
                }
                out.append("</tr>");
                i += 2;
                while (i < lines.length && lines[i].trim().startsWith("|")) {
                    out.append("<tr>");
                    for (String cell : cells(lines[i].trim())) {
                        out.append("<td>").append(inline(cell)).append("</td>");
                    }
                    out.append("</tr>");
                    i++;
                }
                out.append("</table>");
                continue;
            }
            if (UNORDERED.matcher(line).matches() || ORDERED.matcher(line).matches()) {
                flush(out, paragraph);
                boolean ordered = ORDERED.matcher(line).matches();
                Pattern item = ordered ? ORDERED : UNORDERED;
                // start: keep the number the list begins with (e.g. a list that continues after a paragraph).
                out.append(ordered ? "<ol start=\"" + trimmed.replaceAll("^(\\d+).*$", "$1") + "\">" : "<ul>");
                while (i < lines.length) {
                    Matcher m = item.matcher(lines[i]);
                    if (!m.matches()) {
                        break;
                    }
                    out.append("<li>").append(inline(m.group(1)));
                    i++;
                    // Indented continuation lines, code blocks and nested items are shown inside the
                    // same item, also after a blank line.
                    for (int n = nextFilled(lines, i); n < lines.length && Character.isWhitespace(lines[n].charAt(0)); n = nextFilled(lines, i)) {
                        i = n;
                        if (lines[i].trim().startsWith("```")) {
                            i = fenced(lines, i, out, codeBlocks);
                        } else {
                            out.append("<br>").append(inline(lines[i].trim()));
                            i++;
                        }
                    }
                    out.append("</li>");
                    // A blank line between two items does not end the list.
                    int n = nextFilled(lines, i);
                    if (n < lines.length && item.matcher(lines[n]).matches()) {
                        i = n;
                    }
                }
                out.append(ordered ? "</ol>" : "</ul>");
                continue;
            }
            paragraph.add(trimmed);
            i++;
        }
        flush(out, paragraph);
        return out.toString();
    }

    /**
     * Writes the fenced code block whose opening fence is at line {@code start} and returns the line
     * after its closing fence. Inside a list item the fence and code are indented; that indentation
     * is removed from the code.
     */
    private static int fenced(String[] lines, int start, StringBuilder out, List<String> codeBlocks) {
        int indent = indentation(lines[start]);
        StringBuilder code = new StringBuilder();
        int i = start + 1;
        while (i < lines.length && !lines[i].trim().startsWith("```")) {
            code.append(lines[i].substring(Math.min(indent, indentation(lines[i])))).append('\n');
            i++;
        }
        String text = code.toString().replaceAll("\\n$", "");
        if (codeBlocks != null) {
            codeBlocks.add(text);
            out.append("<div class=\"copy\"><a href=\"").append(COPY_LINK).append(codeBlocks.size() - 1).append("\">Copy</a></div>");
        }
        out.append("<pre>").append(escape(text)).append("</pre>");
        return i + 1; // after the closing fence
    }

    /** The first line from {@code k} on that is not blank ({@code lines.length} if there is none). */
    private static int nextFilled(String[] lines, int k) {
        while (k < lines.length && lines[k].trim().isEmpty()) {
            k++;
        }
        return k;
    }

    private static int indentation(String line) {
        int n = 0;
        while (n < line.length() && Character.isWhitespace(line.charAt(n))) {
            n++;
        }
        return n;
    }

    private static void flush(StringBuilder out, List<String> paragraph) {
        if (!paragraph.isEmpty()) {
            List<String> html = new ArrayList<>();
            for (String p : paragraph) {
                html.add(inline(p));
            }
            out.append("<p>").append(String.join("<br>", html)).append("</p>");
            paragraph.clear();
        }
    }

    private static List<String> cells(String row) {
        String r = row.trim();
        if (r.startsWith("|")) {
            r = r.substring(1);
        }
        if (r.endsWith("|")) {
            r = r.substring(0, r.length() - 1);
        }
        List<String> cells = new ArrayList<>();
        for (String c : r.split("(?<!\\\\)\\|", -1)) {
            cells.add(c.trim().replace("\\|", "|"));
        }
        return cells;
    }

    static String inline(String text) {
        Matcher m = INLINE.matcher(text);
        StringBuilder sb = new StringBuilder();
        int last = 0;
        while (m.find()) {
            sb.append(escape(text.substring(last, m.start())));
            if (m.group(1) != null) {
                sb.append("<code>").append(escape(m.group(1))).append("</code>");
            } else if (m.group(2) != null || m.group(3) != null) {
                sb.append("<b>").append(inline(m.group(2) != null ? m.group(2) : m.group(3))).append("</b>");
            } else {
                sb.append("<i>").append(inline(m.group(4) != null ? m.group(4) : m.group(5))).append("</i>");
            }
            last = m.end();
        }
        sb.append(escape(text.substring(last)));
        return sb.toString();
    }

    static String escape(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (char c : s.toCharArray()) {
            switch (c) {
                case '<': sb.append("&lt;"); break;
                case '>': sb.append("&gt;"); break;
                case '&': sb.append("&amp;"); break;
                case '"': sb.append("&quot;"); break;
                default: sb.append(c);
            }
        }
        return sb.toString();
    }
}
