/*
 * !++
 * QDS - Quick Data Signalling Library
 * !-
 * Copyright (C) 2002 - 2026 Devexperts LLC
 * !-
 * This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0.
 * If a copy of the MPL was not distributed with this file, You can obtain one at
 * http://mozilla.org/MPL/2.0/.
 * !__
 */
package com.devexperts.logging;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class LogFormatterControlCharsTest {

    @Test
    public void testMaskControlChars() {
        assertMasked("1234\n\r\t", "1234\n\r\t");
        assertMasked("?Some text", "\bSome text");

        assertMasked("?", "\u0000");
        assertMasked("?", "\u0001");
        assertMasked("Some text?", "Some text\u0002");
        assertMasked("?Some text?", "\bSome text\b");
        assertMasked("_?_?_?_?_", "_\u0001_\u0002_\u0003_\u0004_");

        assertMasked("\u0000 1234 ? 5678 \u0000", "\u0000 1234 \u0000 5678 \u0000", 4, 11);
    }

    @Test
    public void testRemovePrefix() {
        assertEquals("D            00.000 [t] l - Message", logFormat("Message"));
        assertEquals("D            00.000 [t] l - ?Message?", logFormat("\0Message\0"));
        assertEquals("D            00.000 Message", logFormat("\bMessage"));
        assertEquals("D            00.000 ?Message?", logFormat("\b\0Message\0"));
        assertEquals("D            00.000 ?Message\t\n\r?", logFormat("\b\0Message\t\n\r\0"));
    }

    // Utility methods

    private static void assertMasked(String expected, String test) {
        assertMasked(expected, test, 0, test.length());
    }

    private static void assertMasked(String expected, String test, int start, int end) {
        StringBuilder testBuff = new StringBuilder(test);
        LogFormatter.maskControlCharsInPlace(testBuff, start, end);
        assertEquals(expected, testBuff.toString());
    }

    private String logFormat(String message) {
        LogFormatter log = new LogFormatter();
        String logMessage = log.format('D', 0, "t", "l", message);
        return logMessage.replaceAll("\\R\\z", ""); // Remove all line separators (os-specific)
    }
}
