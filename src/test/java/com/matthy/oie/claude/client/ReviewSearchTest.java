/*
 * This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0.
 * If a copy of the MPL was not distributed with this file, You can obtain one at
 * https://mozilla.org/MPL/2.0/.
 */

package com.matthy.oie.claude.client;

import static org.junit.Assert.assertEquals;

import java.util.List;

import org.junit.Test;

public class ReviewSearchTest {

    @Test
    public void findsAllMatchesIgnoringCase() {
        assertEquals(List.of(3, 22), ReviewSearch.matches("  <statusMessage>***</statusMessage>", "STATUS"));
        assertEquals(List.of(0, 2), ReviewSearch.matches("aaaa", "aa"));
        assertEquals(List.of(), ReviewSearch.matches("abc", ""));
        assertEquals(List.of(), ReviewSearch.matches("abc", "x"));
    }

    @Test
    public void picksNextAndPreviousWithWrapAround() {
        List<Integer> m = List.of(5, 20, 40);
        assertEquals(0, ReviewSearch.pick(m, 0, true));
        assertEquals(1, ReviewSearch.pick(m, 6, true));
        assertEquals(1, ReviewSearch.pick(m, 20, true));
        assertEquals(0, ReviewSearch.pick(m, 41, true));
        assertEquals(1, ReviewSearch.pick(m, 40, false));
        assertEquals(2, ReviewSearch.pick(m, 5, false));
        assertEquals(-1, ReviewSearch.pick(List.of(), 0, true));
    }
}
