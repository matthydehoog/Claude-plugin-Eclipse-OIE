/*
 * This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0.
 * If a copy of the MPL was not distributed with this file, You can obtain one at
 * https://mozilla.org/MPL/2.0/.
 */

package com.matthy.oie.claude.server;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Masks the values OIE filled into a destination's settings. A destination's Sent content is its
 * settings as XML with every ${variable} replaced by its value, e.g. an HTTP Sender URL
 * https://ehr/patients/${mrn}?name=${patientName} becomes https://ehr/patients/100234?name=ELENA RIVERA.
 * The configured settings show where those values are, so each filled-in part is masked and the
 * fixed text around it stays: https://ehr/patients/***?name=***. A ${message.*} variable (the message
 * itself, e.g. ${message.encodedData} as an HTTP body) is not masked here: the other masking rules
 * recognise the message, and the model needs its structure. Part of {@link OieTools}.
 */
final class SentValues {

    /** A text node of the configured settings that holds a ${variable}. */
    private static final Pattern TEMPLATE_TEXT = Pattern.compile(">([^<]*\\$\\{[^<]*)<");
    private static final Pattern VARIABLE = Pattern.compile("\\$\\{([^}]*)\\}");

    private SentValues() {}

    static String mask(String configured, String sent) {
        if (configured == null || sent == null || configured.indexOf("${") < 0) {
            return sent;
        }
        Set<String> templates = new LinkedHashSet<>();
        Matcher t = TEMPLATE_TEXT.matcher(configured);
        while (t.find()) {
            templates.add(t.group(1));
        }
        String out = sent;
        for (String template : templates) {
            out = maskTemplate(template, out);
        }
        return out;
    }

    /** Masks, in every text node of the sent settings that matches the template, the parts its variables filled in. */
    private static String maskTemplate(String template, String sent) {
        List<String> fixed = new ArrayList<>();
        List<Boolean> masked = new ArrayList<>();
        StringBuilder regex = new StringBuilder(">");
        Matcher v = VARIABLE.matcher(template);
        int last = 0;
        boolean any = false;
        while (v.find()) {
            fixed.add(template.substring(last, v.start()));
            regex.append(Pattern.quote(template.substring(last, v.start()))).append("([^<]*?)");
            boolean mask = !v.group(1).trim().startsWith("message.");
            masked.add(mask);
            any |= mask;
            last = v.end();
        }
        if (!any) {
            return sent;
        }
        fixed.add(template.substring(last));
        regex.append(Pattern.quote(template.substring(last))).append("<");
        Matcher m = Pattern.compile(regex.toString()).matcher(sent);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            StringBuilder replacement = new StringBuilder(">");
            for (int i = 0; i < masked.size(); i++) {
                String value = m.group(i + 1);
                replacement.append(fixed.get(i)).append(masked.get(i) && !value.isEmpty() ? Masker.MASK : value);
            }
            replacement.append(fixed.get(fixed.size() - 1)).append('<');
            m.appendReplacement(sb, Matcher.quoteReplacement(replacement.toString()));
        }
        m.appendTail(sb);
        return sb.toString();
    }
}
