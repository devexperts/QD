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
package com.devexperts.io.test;

import com.devexperts.io.BufferedInput;
import com.devexperts.io.ByteArrayInput;
import com.devexperts.io.ByteArrayOutput;
import com.devexperts.io.IOUtil;
import com.devexperts.io.Marshaller;
import org.junit.Test;

import java.io.IOException;
import java.util.HashMap;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

public class ByteArrayInputTest {

    @Test
    public void testEncapsulatedLengthIsBoundedByLimit() throws IOException {
        ByteArrayInput in = new ByteArrayInput(new byte[10]);
        in.checkEncapsulatedLength(10, 0, Integer.MAX_VALUE);
        assertThrows(IOException.class, () -> in.checkEncapsulatedLength(11, 0, Integer.MAX_VALUE));
        in.setPosition(3);
        in.checkEncapsulatedLength(7, 0, Integer.MAX_VALUE);
        assertThrows(IOException.class, () -> in.checkEncapsulatedLength(8, 0, Integer.MAX_VALUE));
        assertThrows(IOException.class, () -> in.checkEncapsulatedLength(-2, -1, Integer.MAX_VALUE));
    }

    // Integer.MAX_VALUE passes the range check of every read below, and an array of that length
    // exceeds the VM limit, so a length that is not checked against the limit fails with OutOfMemoryError.
    @Test
    public void testReadLengthBeyondLimit() throws IOException {
        assertLengthBeyondLimit(BufferedInput::readByteArray);
        assertLengthBeyondLimit(BufferedInput::readUTFString);
        assertLengthBeyondLimit(IOUtil::readCharArray);
        assertLengthBeyondLimit(in -> in.readMarshalled(Marshaller.SERIALIZATION));
        assertLengthBeyondLimit(in -> in.readProperties(new HashMap<>()));
        assertLengthBeyondLimit(BufferedInput::readObject);
    }

    private static void assertLengthBeyondLimit(Read read) throws IOException {
        ByteArrayOutput out = new ByteArrayOutput();
        out.writeCompactLong(Integer.MAX_VALUE);
        out.write(new byte[] {'A', 'B', 'C', 'D'});
        ByteArrayInput in = new ByteArrayInput(out.toByteArray());
        IOException e = assertThrows(IOException.class, () -> read.read(in));
        assertEquals(IOException.class, e.getClass());
    }

    private interface Read {
        void read(BufferedInput in) throws IOException;
    }
}
