/*
 * This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0.
 * If a copy of the MPL was not distributed with this file, You can obtain one at
 * https://mozilla.org/MPL/2.0/.
 */

package com.matthy.oie.claude.client;

import java.awt.Color;
import java.awt.FlowLayout;
import java.awt.Rectangle;
import java.awt.event.ActionEvent;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import java.awt.geom.Rectangle2D;
import java.util.ArrayList;
import java.util.List;

import javax.swing.AbstractAction;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.KeyStroke;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.text.BadLocationException;
import javax.swing.text.DefaultHighlighter;
import javax.swing.text.Highlighter;

/**
 * Search bar for the "Review before sending" text: case-insensitive, all matches highlighted, Enter /
 * F3 next, Shift+Enter / Shift+F3 previous, Ctrl+F in the text jumps to the search field.
 */
final class ReviewSearch {

    private static final Highlighter.HighlightPainter ALL = new DefaultHighlighter.DefaultHighlightPainter(new Color(255, 236, 140));
    private static final Highlighter.HighlightPainter CURRENT = new DefaultHighlighter.DefaultHighlightPainter(new Color(255, 165, 60));

    private final JTextArea text;
    private final JTextField field = new JTextField(20);
    private final JLabel count = new JLabel(" ");
    private final JPanel panel = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 0));
    private int current = -1;

    ReviewSearch(JTextArea text) {
        this.text = text;
        field.setToolTipText("Search in the text (Enter: next, Shift+Enter: previous)");
        JButton prev = new JButton("▲");
        prev.setToolTipText("Previous match (Shift+Enter)");
        prev.addActionListener(e -> move(false));
        JButton next = new JButton("▼");
        next.setToolTipText("Next match (Enter)");
        next.addActionListener(e -> move(true));
        panel.add(new JLabel("Search:"));
        panel.add(field);
        panel.add(prev);
        panel.add(next);
        panel.add(count);

        field.getDocument().addDocumentListener(listener(() -> {
            current = -1;
            highlight();
        }));
        // Edits move the matches: highlight again (the current one is found again from the caret).
        text.getDocument().addDocumentListener(listener(() -> {
            current = -1;
            highlight();
        }));
        bind(field, KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), "next", () -> move(true));
        bind(field, KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, InputEvent.SHIFT_DOWN_MASK), "previous", () -> move(false));
        for (JComponent c : new JComponent[] { field, text }) {
            bind(c, KeyStroke.getKeyStroke(KeyEvent.VK_F3, 0), "next", () -> move(true));
            bind(c, KeyStroke.getKeyStroke(KeyEvent.VK_F3, InputEvent.SHIFT_DOWN_MASK), "previous", () -> move(false));
        }
        bind(text, KeyStroke.getKeyStroke(KeyEvent.VK_F, InputEvent.CTRL_DOWN_MASK), "find", () -> {
            field.requestFocusInWindow();
            field.selectAll();
        });
    }

    JPanel panel() {
        return panel;
    }

    /** Start positions of every case-insensitive, non-overlapping match of query in text. */
    static List<Integer> matches(String text, String query) {
        List<Integer> out = new ArrayList<>();
        if (text == null || query == null || query.isEmpty()) {
            return out;
        }
        // Per character, so the positions stay valid for characters whose lower case is longer.
        String t = lower(text);
        String q = lower(query);
        for (int i = t.indexOf(q); i >= 0; i = t.indexOf(q, i + q.length())) {
            out.add(i);
        }
        return out;
    }

    /** The match to go to from the caret: the first at or after from (forward), else the last before it; wraps around. */
    static int pick(List<Integer> matches, int from, boolean forward) {
        if (matches.isEmpty()) {
            return -1;
        }
        if (forward) {
            for (int i = 0; i < matches.size(); i++) {
                if (matches.get(i) >= from) {
                    return i;
                }
            }
            return 0;
        }
        for (int i = matches.size() - 1; i >= 0; i--) {
            if (matches.get(i) < from) {
                return i;
            }
        }
        return matches.size() - 1;
    }

    private static String lower(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            sb.append(Character.toLowerCase(s.charAt(i)));
        }
        return sb.toString();
    }

    private void move(boolean forward) {
        List<Integer> all = matches(text.getText(), field.getText());
        if (all.isEmpty()) {
            highlight();
            return;
        }
        // From the current match, or from the caret when the user clicked or edited in between.
        int from = current >= 0 && current < all.size() ? (forward ? all.get(current) + 1 : all.get(current)) : text.getCaretPosition();
        current = pick(all, from, forward);
        int start = all.get(current);
        text.setCaretPosition(start);
        try {
            Rectangle2D r = text.modelToView2D(start);
            if (r != null) {
                Rectangle view = r.getBounds();
                view.height += text.getVisibleRect().height / 3;
                text.scrollRectToVisible(view);
            }
        } catch (BadLocationException e) {
            // keep the scroll position
        }
        highlight();
    }

    private void highlight() {
        Highlighter h = text.getHighlighter();
        h.removeAllHighlights();
        String query = field.getText();
        List<Integer> all = matches(text.getText(), query);
        if (query.isEmpty()) {
            count.setText(" ");
            return;
        }
        if (all.isEmpty()) {
            count.setText("No matches");
            return;
        }
        for (int i = 0; i < all.size(); i++) {
            try {
                h.addHighlight(all.get(i), all.get(i) + query.length(), i == current ? CURRENT : ALL);
            } catch (BadLocationException e) {
                // text changed underneath; the next update redraws
            }
        }
        count.setText(current >= 0 && current < all.size() ? (current + 1) + " of " + all.size()
                : all.size() + (all.size() == 1 ? " match" : " matches"));
    }

    private static void bind(JComponent c, KeyStroke key, String name, Runnable action) {
        c.getInputMap(JComponent.WHEN_FOCUSED).put(key, "reviewSearch." + name);
        c.getActionMap().put("reviewSearch." + name, new AbstractAction() {
            @Override
            public void actionPerformed(ActionEvent e) {
                action.run();
            }
        });
    }

    private static DocumentListener listener(Runnable changed) {
        return new DocumentListener() {
            @Override
            public void insertUpdate(DocumentEvent e) {
                changed.run();
            }

            @Override
            public void removeUpdate(DocumentEvent e) {
                changed.run();
            }

            @Override
            public void changedUpdate(DocumentEvent e) {
                changed.run();
            }
        };
    }
}
