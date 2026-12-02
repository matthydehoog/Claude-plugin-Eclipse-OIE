/*
 * This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0.
 * If a copy of the MPL was not distributed with this file, You can obtain one at
 * https://mozilla.org/MPL/2.0/.
 */

package com.matthy.oie.claude.server;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Best-effort masking of patient identifiers before anything is sent to the AI model. Port of mask.ts from
 * the oie-mcp-server. This is a safety net, not an anonymisation guarantee.
 */
public class Masker {

    static final String MASK = "***";

    /** GDT patient fields: number, name prefix, name, first name, birth date, title, insurance nr, residence, street. */
    private static final String GDT_IDS = "3000|3100|3101|3102|3103|3104|3105|3106|3107";

    /**
     * HL7 v2 fields masked per segment.
     * PID: identifiers, name, mother's maiden name, DOB, alias, address, phone home/business,
     * account number, SSN, driver's licence, mother's identifier, birthplace, date of death.
     * PV1: attending, referring and consulting doctor, admitting doctor, visit number, alternate visit ID.
     */
    private static final Map<String, Set<Integer>> HL7_FIELDS = Map.of(
            "PID", Set.of(2, 3, 4, 5, 6, 7, 9, 11, 13, 14, 18, 19, 20, 21, 23, 29),
            "PV1", Set.of(7, 8, 9, 17, 19, 50));

    /**
     * HL7 v2 segments that are about a person as a whole (next of kin, guarantor, insurance, merged
     * patient identifiers): every field from the given one onwards is masked, keeping only the set ID.
     */
    private static final Map<String, Integer> HL7_WHOLE_SEGMENTS = Map.of("NK1", 2, "GT1", 2, "IN1", 2, "IN2", 1, "MRG", 1);

    private static final String HL7_MASKED_SEGMENTS = "PID|PV1|NK1|GT1|IN1|IN2|MRG";

    /** Raw GDT lines: 3-digit length + 4-digit field id + content. */
    private static final Pattern GDT_RAW = Pattern.compile("(?m)^(\\d{3})(" + GDT_IDS + ")(.*)$");

    /** GDT XML as produced by the GDT data type plugin: <F3101 name="Patient name">...</F3101> */
    private static final Pattern GDT_XML = Pattern.compile("(<F(" + GDT_IDS + ")\\b[^>]*>)[\\s\\S]*?(</F\\2>)");

    /**
     * HL7 v2 as OIE XML: a field element such as <PID.5><PID.5.1>...</PID.5.1></PID.5>. HL7 field
     * numbers have no leading zero; EDIFACT XML (<PID.03>) is left to {@link EdifactMasker}.
     */
    private static final Pattern HL7_XML = Pattern.compile("(<(" + HL7_MASKED_SEGMENTS + ")\\.([1-9]\\d*)>)[\\s\\S]*?(</\\2\\.\\3>)");

    /**
     * One character of an ER7 segment: anything up to a line break or an XML-encoded one (&amp;#xd;),
     * so a segment in already-escaped text never swallows its separator.
     */
    private static final String SEGMENT_CHAR = "(?:(?!&#(?:x[dDaA]|1[03]);)[^\\r\\n])";

    /**
     * HL7 v2 ER7 segments with masked fields. Segment separator is \r, \n or both; the field
     * separator follows the segment name. It is never a letter, digit or EDIFACT delimiter, so an
     * EDIFACT segment (PID+...) is left to {@link EdifactMasker}.
     */
    private static final Pattern HL7_ER7 = Pattern.compile("(^|[\\r\\n])(" + HL7_MASKED_SEGMENTS + ")([^A-Za-z0-9\\s+:'?])(" + SEGMENT_CHAR + "*)");

    /**
     * Text values longer than this are masked in every HL7 segment: free-text notes, report text,
     * base64 documents (e.g. a PDF in OBX-5). Short coded values stay readable.
     */
    static final int HL7_MAX_TEXT = 30;

    /** HL7 v2 ER7 NTE segments: everything after NTE-2 (the comment and its type) is masked. */
    private static final Pattern HL7_NTE_ER7 = Pattern.compile("(^|[\\r\\n])NTE(\\|[^|\\r\\n]*\\|[^|\\r\\n]*\\|)(" + SEGMENT_CHAR + "+)");

    /** HL7 v2 as OIE XML: the NTE comment <NTE.3>...</NTE.3>. */
    private static final Pattern HL7_NTE_XML = Pattern.compile("(<NTE\\.3>)[\\s\\S]*?(</NTE\\.3>)");

    /** Any HL7 v2 ER7 segment line (field separator |). */
    private static final Pattern HL7_SEGMENT = Pattern.compile("(^|[\\r\\n])([A-Z][A-Z0-9]{2}\\|)(" + SEGMENT_CHAR + "*)");

    /** A value between HL7 delimiters (| ^ ~ &) that is longer than {@link #HL7_MAX_TEXT}. */
    private static final Pattern HL7_LONG_VALUE = Pattern.compile("[^|^~&\\r\\n]{" + (HL7_MAX_TEXT + 1) + ",}");

    /** HL7 v2 as OIE XML: a leaf element such as <OBX.5.1> with more than {@link #HL7_MAX_TEXT} characters of text. */
    private static final Pattern HL7_XML_LONG = Pattern.compile("(<([A-Z][A-Z0-9]{2}\\.[1-9]\\d*(?:\\.[1-9]\\d*)*)>)([^<]{" + (HL7_MAX_TEXT + 1) + ",})(</\\2>)");

    /**
     * The field separator of an HL7 v2 message as its MSH segment declares it. The NTE and long-value
     * rules are also run with a separator other than |, but only when an MSH segment in the text
     * declares it, so other text that happens to start with three capitals is left alone.
     */
    private static final Pattern MSH_SEPARATOR = Pattern.compile("(?:^|[\\r\\n])MSH([^A-Za-z0-9\\s|+:'?\\\\])");

    /**
     * A quoted string literal in a script or JSON (group 1 is the quote, group 2 the inside, still escaped).
     * Text in a literal is written with escapes (\r for a segment separator, \" in JSON inside JSON), so
     * the rules above do not see an HL7 message or a FHIR resource in it as it really is.
     * The alternatives cannot consume an unescaped closing quote, so backtracking is unnecessary;
     * a possessive repeat also keeps long tool arguments from exhausting the regex stack.
     */
    private static final Pattern STRING_LITERAL = Pattern.compile("([\"'])((?:(?!\\1)[^\\\\\\r\\n]|\\\\.)*+)\\1");
    /** A literal worth unescaping and masking: it holds an escape, or starts with an HL7 segment. */
    private static final Pattern LITERAL_CANDIDATE = Pattern.compile("\\\\|^[A-Z][A-Z0-9]{2}\\|");

    private static final Pattern NINE_DIGITS = Pattern.compile("(?<!\\d)\\d{9}(?!\\d)");

    /**
     * XML text holding escaped content, as the tools return it: message content serialized by
     * XStream has segment separators as &amp;#xd; and transformed XML as &amp;lt;PID.5&amp;gt;.
     * Such text is unescaped, masked with every rule and escaped again.
     */
    private static final Pattern ESCAPED_TEXT = Pattern.compile(">([^<]*&(?:#x[0-9a-fA-F]+|#\\d+|lt|gt|amp|quot|apos);[^<]*)<");
    private static final Pattern ENTITY = Pattern.compile("&(?:#x([0-9a-fA-F]+)|#(\\d+)|(lt|gt|amp|quot|apos));");

    /**
     * Credentials in serialized configuration, e.g. a database reader's or SFTP connector's password.
     * true and false stay visible: settings such as passwordEnabled hold no secret.
     */
    private static final Pattern CREDENTIAL_XML = Pattern.compile("(?i)(<([\\w.]*(?:password|passphrase|secret|token|apikey)[\\w.]*)>)(?!(?:true|false)<)[^<]+(</\\2>)");
    /**
     * "password=..." in a JDBC URL or connection string, e.g. in a Database Writer's sent content or a
     * JDBC error once OIE has filled in a Configuration Map value. ${placeholders} stay visible.
     */
    private static final Pattern CREDENTIAL_PARAM = Pattern.compile("(?i)\\b((?:password|passwd|pwd)=)(?!\\$\\{|=)[^;&\\s'\"<]+");
    /** "scheme://user:password@host"; ${placeholders} stay visible. */
    private static final Pattern CREDENTIAL_URL = Pattern.compile("(://[^/:@\\s'\"<]+:)(?!\\$\\{)[^@/\\s'\"<]+@");

    /** Names that hold a secret: a variable, object key, map key, header or setter named like this. */
    private static final String SECRET_NAME = "(?:password|passwd|pwd|passphrase|secret|token|api[_-]?key|credential|authorization|subscription[_-]?key)";
    /**
     * The inside of a quoted string literal, up to the same closing quote (group 2 is the quote). A
     * literal holding a ${placeholder} stays visible: the value is filled in from elsewhere.
     * Stop the placeholder scan at ${ or the quote so both scans can stay possessive.
     */
    private static final String LITERAL = "(?!(?:(?!\\2|\\$\\{)[^\\r\\n])*+\\$\\{)(?:(?!\\2)[^\\r\\n\\\\]|\\\\.)++\\2";
    /**
     * "Basic dXNlcjpw..." and "Bearer eyJ..." in a header value, script, log line or error. The token
     * must hold a digit, +, / or = or a capital after its first letter, so "Basic metabolic panel"
     * stays readable.
     */
    private static final Pattern AUTH_VALUE = Pattern.compile("\\b((?i:Basic|Bearer)\\s+)(?=[A-Za-z0-9+/=._~-][A-Za-z0-9+/=._~-]*?[A-Z0-9+/=])[A-Za-z0-9+/=._~-]{8,}");
    /** An API key or token header as a line of text, e.g. "X-API-Key: abc" in sent content or a log. */
    private static final Pattern HEADER_LINE = Pattern.compile("(?im)^(\\s*(?:proxy-)?(?:authorization|x-api-key|api-key|x-auth-token|x-access-token|ocp-apim-subscription-key)\\s*:\\s*+)(?!['\"]|\\(hidden\\)|[^\\r\\n]*(?:\\$\\{|\\*\\*\\*))[^\\r\\n]+");
    /** A header or parameter in serialized connector settings: the entry's name, then its (first) value. */
    private static final Pattern XML_ENTRY = Pattern.compile("(?i)(<entry>\\s*<string>[^<]*" + SECRET_NAME + "[^<]*</string>\\s*(?:<list>\\s*)?<string>)(?![^<]*\\$\\{|[^<]*\\*\\*\\*<)[^<]+(</string>)");
    /** password = 'literal', apiKey: "literal", "token": "literal", if (pwd == 'literal') */
    private static final Pattern SCRIPT_ASSIGNMENT = Pattern.compile("(?i)(\\b[\\w$]*" + SECRET_NAME + "[\\w$]*['\"]?\\s*(?::|={1,3}|!={1,2})\\s*)(['\"])" + LITERAL);
    /** A name, then a literal value: setRequestProperty('Authorization', 'Basic ...'), map.put('password', '...') */
    private static final Pattern NAMED_ARGUMENT = Pattern.compile("(?i)(['\"][\\w.-]*" + SECRET_NAME + "[\\w.-]*['\"]\\s*,\\s*)(['\"])" + LITERAL);
    /** setPassword('literal'), setApiKey("literal") */
    private static final Pattern SETTER = Pattern.compile("(?i)(\\bset[\\w$]*" + SECRET_NAME + "[\\w$]*\\s*\\(\\s*)(['\"])" + LITERAL);
    /** DatabaseConnectionFactory.createDatabaseConnection(driver, url, user, 'password') */
    private static final Pattern DB_CONNECTION = Pattern.compile("(createDatabaseConnection\\w*\\s*\\((?:(?:[^,()]++|\\([^()]*\\))*+,){3}\\s*)(['\"])" + LITERAL);

    /**
     * The maps of a serialized message (channel, connector, source and response map) and its custom
     * metadata. Scripts often copy patient data into them, for example PID-3 as channelMap 'mrn', and an
     * entry is just two elements, so no other rule sees it (issue #82). Every value is
     * masked; the keys stay readable, so the model still knows which variables a channel sets.
     */
    private static final Pattern MAP_BLOCK = Pattern.compile("(<(channelMapContent|connectorMapContent|sourceMapContent|responseMapContent|metaDataMap)\\b[^>]*>)([\\s\\S]*?)(</\\2>)");
    /** One map entry: the key element, then the value (whatever follows the key up to the entry's end). */
    private static final Pattern MAP_ENTRY = Pattern.compile("(<entry>\\s*(?:<([\\w.$-]+)\\b[^>]*>[^<]*</\\2>|<[\\w.$-]+\\b[^>]*/>))([\\s\\S]*?)(</entry>)");
    /** A text node inside a map value, with the element it belongs to. */
    private static final Pattern MAP_VALUE_TEXT = Pattern.compile("(<([\\w.$-]+)\\b[^>]*>)([^<]+)(?=<)");
    /** Value text that holds no patient data and helps debugging: booleans, and a response's status. */
    private static final Pattern MAP_SAFE_TEXT = Pattern.compile("\\s*|true|false");

    private final List<Pattern> extraPatterns;

    /** @param extraPatterns regular expressions separated by ";;", masked in addition to the built-in rules */
    public Masker(String extraPatterns) {
        this.extraPatterns = new ArrayList<>();
        if (extraPatterns != null) {
            for (String p : extraPatterns.split(";;")) {
                if (!p.isBlank()) {
                    try {
                        this.extraPatterns.add(Pattern.compile(p));
                    } catch (PatternSyntaxException e) {
                        throw new IllegalArgumentException("Invalid mask pattern '" + p + "': " + e.getDescription());
                    }
                }
            }
        }
    }

    /**
     * Only credentials (issue #3): password, passphrase, secret, token and API key elements in serialized
     * configuration; password= in connection strings; user:password@ in URLs; Basic and Bearer values,
     * API key headers and secret-named header or parameter entries; and in scripts the string literals
     * assigned to, passed with or set on a secret-named variable, key or setter, and the password
     * argument of createDatabaseConnection. ${placeholders} stay visible. Also used on its own when
     * masking is off for a question: patient data may then go to the AI model, but credentials never do.
     */
    public static String maskCredentials(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        // Scripts in channel XML have their quotes escaped (&quot;, &apos;): unescape, mask, escape again.
        String out = replace(ESCAPED_TEXT, text, m -> ">" + escapeXml(maskCredentials(unescapeXml(m.group(1)))) + "<");
        String mask = Matcher.quoteReplacement(MASK);
        out = CREDENTIAL_XML.matcher(out).replaceAll("$1" + mask + "$3");
        // Before the entry and header-line rules, so "Basic ***" keeps showing the kind of credential.
        out = AUTH_VALUE.matcher(out).replaceAll("$1" + mask);
        out = XML_ENTRY.matcher(out).replaceAll("$1" + mask + "$2");
        out = CREDENTIAL_PARAM.matcher(out).replaceAll("$1" + mask);
        out = CREDENTIAL_URL.matcher(out).replaceAll("$1" + mask + "@");
        out = SCRIPT_ASSIGNMENT.matcher(out).replaceAll("$1$2" + mask + "$2");
        out = NAMED_ARGUMENT.matcher(out).replaceAll("$1$2" + mask + "$2");
        out = SETTER.matcher(out).replaceAll("$1$2" + mask + "$2");
        out = DB_CONNECTION.matcher(out).replaceAll("$1$2" + mask + "$2");
        return HEADER_LINE.matcher(out).replaceAll("$1" + mask);
    }

    public String mask(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        String out = replace(ESCAPED_TEXT, text, m -> ">" + escapeXml(mask(unescapeXml(m.group(1)))) + "<");
        out = replace(STRING_LITERAL, out, this::maskLiteral);
        out = maskMaps(out);
        out = maskCredentials(out);
        out = EdifactMasker.mask(out);
        out = maskHl7Er7(out);
        out = HL7_NTE_ER7.matcher(out).replaceAll("$1NTE$2" + Matcher.quoteReplacement(MASK));
        out = replace(HL7_SEGMENT, out, m -> m.group(1) + m.group(2) + HL7_LONG_VALUE.matcher(m.group(3)).replaceAll(Matcher.quoteReplacement(MASK)));
        out = maskOtherSeparators(out);
        out = replace(HL7_XML, out, m -> maskField(m.group(2), Integer.parseInt(m.group(3))) ? m.group(1) + MASK + m.group(4) : m.group());
        out = HL7_NTE_XML.matcher(out).replaceAll("$1" + Matcher.quoteReplacement(MASK) + "$2");
        out = HL7_XML_LONG.matcher(out).replaceAll("$1" + Matcher.quoteReplacement(MASK) + "$4");
        out = GDT_RAW.matcher(out).replaceAll("$1$2" + Matcher.quoteReplacement(MASK));
        out = GDT_XML.matcher(out).replaceAll("$1" + Matcher.quoteReplacement(MASK) + "$3");
        out = FhirMasker.mask(out);
        out = replace(NINE_DIGITS, out, m -> isBsn(m.group()) ? MASK : m.group());
        for (Pattern p : extraPatterns) {
            out = p.matcher(out).replaceAll(Matcher.quoteReplacement(MASK));
        }
        return out;
    }

    /**
     * A string literal holding an HL7 message, a FHIR resource or other text written with escapes: the
     * inside is unescaped, masked with every rule and escaped again. Unchanged when nothing is masked.
     */
    private String maskLiteral(Matcher m) {
        String quote = m.group(1);
        String inside = m.group(2);
        if (!LITERAL_CANDIDATE.matcher(inside).find()) {
            return m.group();
        }
        String text = unescapeLiteral(inside);
        String masked = mask(text);
        return masked.equals(text) ? m.group() : quote + escapeLiteral(masked, quote.charAt(0)) + quote;
    }

    /** JavaScript and JSON string escapes: \r \n \t \b \f \v \0, \\uXXXX and \x escapes the character itself. */
    static String unescapeLiteral(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != '\\' || i + 1 == s.length()) {
                sb.append(c);
                continue;
            }
            char e = s.charAt(++i);
            switch (e) {
                case 'r': sb.append('\r'); break;
                case 'n': sb.append('\n'); break;
                case 't': sb.append('\t'); break;
                case 'b': sb.append('\b'); break;
                case 'f': sb.append('\f'); break;
                case 'v': sb.append('\u000b'); break;
                case '0': sb.append('\0'); break;
                case 'u':
                    if (i + 4 < s.length() && s.substring(i + 1, i + 5).matches("[0-9a-fA-F]{4}")) {
                        sb.append((char) Integer.parseInt(s.substring(i + 1, i + 5), 16));
                        i += 4;
                    } else {
                        sb.append(e);
                    }
                    break;
                default: sb.append(e);
            }
        }
        return sb.toString();
    }

    /** Writes text back as the inside of a literal with this quote. */
    static String escapeLiteral(String s, char quote) {
        StringBuilder sb = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\\': sb.append("\\\\"); break;
                case '\r': sb.append("\\r"); break;
                case '\n': sb.append("\\n"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c == quote) {
                        sb.append('\\').append(c);
                    } else if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
            }
        }
        return sb.toString();
    }

    /**
     * The NTE and long-value rules for HL7 messages whose MSH declares another field separator than |
     * (the person segments are found whatever the separator, see {@link #HL7_ER7}).
     */
    private static String maskOtherSeparators(String text) {
        Matcher msh = MSH_SEPARATOR.matcher(text);
        Set<String> separators = new java.util.LinkedHashSet<>();
        while (msh.find()) {
            separators.add(msh.group(1));
        }
        String out = text;
        String mask = Matcher.quoteReplacement(MASK);
        for (String sep : separators) {
            String s = Pattern.quote(sep);
            // The separator is never a letter or digit (MSH_SEPARATOR), so a backslash escapes it safely in a class.
            String notSep = "[^\\" + sep + "\\r\\n]";
            Pattern nte = Pattern.compile("(^|[\\r\\n])NTE(" + s + notSep + "*" + s + notSep + "*" + s + ")(" + SEGMENT_CHAR + "+)");
            out = nte.matcher(out).replaceAll("$1NTE$2" + mask);
            Pattern segment = Pattern.compile("(^|[\\r\\n])([A-Z][A-Z0-9]{2}" + s + ")(" + SEGMENT_CHAR + "*)");
            Pattern longValue = Pattern.compile("(?:(?!" + s + ")[^^~&\\r\\n]){" + (HL7_MAX_TEXT + 1) + ",}");
            out = replace(segment, out, m -> m.group(1) + m.group(2) + longValue.matcher(m.group(3)).replaceAll(mask));
        }
        return out;
    }

    /** Masks every value in the maps and custom metadata of serialized messages; keys stay readable. */
    static String maskMaps(String text) {
        if (text.indexOf("<entry>") < 0) {
            return text;
        }
        return replace(MAP_BLOCK, text, block -> block.group(1)
                + replace(MAP_ENTRY, block.group(3), entry -> entry.group(1) + maskMapValue(entry.group(3)) + entry.group(4))
                + block.group(4));
    }

    private static String maskMapValue(String value) {
        return replace(MAP_VALUE_TEXT, value, m -> {
            String text = m.group(3);
            boolean keep = MAP_SAFE_TEXT.matcher(text).matches() || "status".equals(m.group(2));
            return keep ? m.group() : m.group(1) + MASK;
        });
    }

    private static String maskHl7Er7(String text) {
        Matcher m = HL7_ER7.matcher(text);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String segment = m.group(2);
            String sep = m.group(3);
            String[] fields = m.group(4).split(Pattern.quote(sep), -1);
            for (int n = 1; n <= fields.length; n++) {
                if (!fields[n - 1].isEmpty() && maskField(segment, n)) {
                    fields[n - 1] = MASK;
                }
            }
            m.appendReplacement(sb, Matcher.quoteReplacement(m.group(1) + segment + sep + String.join(sep, fields)));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /** Whether field n (1-based) of this segment is masked. */
    static boolean maskField(String segment, int n) {
        Integer from = HL7_WHOLE_SEGMENTS.get(segment);
        if (from != null) {
            return n >= from;
        }
        Set<Integer> fields = HL7_FIELDS.get(segment);
        return fields != null && fields.contains(n);
    }

    static String unescapeXml(String s) {
        return replace(ENTITY, s, m -> {
            if (m.group(3) != null) {
                switch (m.group(3)) {
                    case "lt": return "<";
                    case "gt": return ">";
                    case "amp": return "&";
                    case "quot": return "\"";
                    default: return "'";
                }
            }
            try {
                return new String(Character.toChars(m.group(1) != null ? Integer.parseInt(m.group(1), 16) : Integer.parseInt(m.group(2))));
            } catch (IllegalArgumentException e) {
                return m.group();
            }
        });
    }

    /** Escapes like XStream does for text: &amp;, &lt;, &gt; and carriage return. */
    static String escapeXml(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\r", "&#xd;");
    }

    /** Dutch BSN: 9 digits passing the 11-proof. Masks some false positives, which is the safe side. */
    static boolean isBsn(String digits) {
        if ("000000000".equals(digits)) {
            return false;
        }
        int sum = 0;
        for (int i = 0; i < 8; i++) {
            sum += (digits.charAt(i) - '0') * (9 - i);
        }
        sum -= digits.charAt(8) - '0';
        return sum % 11 == 0;
    }

    private interface Replacer {
        String apply(Matcher match);
    }

    private static String replace(Pattern pattern, String text, Replacer replacer) {
        Matcher m = pattern.matcher(text);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            m.appendReplacement(sb, Matcher.quoteReplacement(replacer.apply(m)));
        }
        m.appendTail(sb);
        return sb.toString();
    }
}
