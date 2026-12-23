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
package com.devexperts.qd.kit;

import com.devexperts.io.BufferedInputPart;
import com.devexperts.io.ByteArrayInput;
import com.devexperts.io.ByteArrayOutput;
import com.devexperts.qd.SymbolCodec;
import org.junit.Test;

import java.io.IOException;

import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class PentaCodecSymbolLengthTest {

    private static final int CESU_PREFIX = 0xFD;
    private static final int UTF_PREFIX = 0xFC;

    @Test
    public void testCesuSymbolLengthBeyondInput() throws IOException {
        checkSymbolLengthBeyondInput(CESU_PREFIX);
    }

    @Test
    public void testUtfSymbolLengthBeyondInput() throws IOException {
        checkSymbolLengthBeyondInput(UTF_PREFIX);
    }

    private static void checkSymbolLengthBeyondInput(int prefix) throws IOException {
        ByteArrayOutput out = new ByteArrayOutput();
        out.writeByte(prefix);
        // Integer.MAX_VALUE passes the codec's own range check, and a char array of that length
        // exceeds the VM limit, so an unchecked length fails the same way on any heap size.
        out.writeCompactLong(Integer.MAX_VALUE);
        out.write(new byte[] {'A', 'B', 'C', 'D'});

        ByteArrayInput source = new ByteArrayInput(out.toByteArray());
        // QTP parser uses BufferedInputPart to control boundaries of a parsed message during processing
        source.mark();
        BufferedInputPart in = new BufferedInputPart(source, out.getPosition());
        SymbolCodec.Reader reader = PentaCodec.INSTANCE.createReader();
        IOException exception = assertThrows(IOException.class, () -> reader.readSymbol(in, null));
        assertTrue(exception.getMessage().startsWith("Illegal length:"));
    }
}
