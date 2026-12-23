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
import com.devexperts.io.BufferedInputPart;
import com.devexperts.io.ByteArrayInput;
import com.devexperts.io.ByteArrayOutput;
import com.devexperts.io.IOUtil;
import com.devexperts.io.Marshaller;
import org.junit.Test;

import java.io.IOException;
import java.util.HashMap;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

public class BufferedInputPartTest {

    private static final int SIZE = 127;

    private ByteArrayInput createByteArrayInput() {
        byte[] bytes = new byte[SIZE];
        for (int i = 0; i < SIZE; i++) {
            bytes[i] = (byte) i;
        }
        return new ByteArrayInput(bytes);
    }

    @Test
    public void testReadByteBufferLimitOverflow() throws IOException {
        ByteArrayInput in = createByteArrayInput();
        BufferedInputPart bip = new BufferedInputPart();
        doTestReadByteOverflow(in, bip, 0); // check near start
        doTestReadByteOverflow(in, bip, SIZE / 2); // check in the middle
    }

    private void doTestReadByteOverflow(ByteArrayInput in, BufferedInputPart bip, int pos) throws IOException {
        in.setPosition(pos);
        in.mark();
        bip.setInput(in, 2);
        readBytesByOne(bip, pos, 2);
        assertThrows(IOException.class, () -> readBytesByOne(bip, pos + 1, 1));
    }

    @Test
    public void testReadBufferLimitOverflow() throws IOException {
        ByteArrayInput in = createByteArrayInput();
        BufferedInputPart bip = new BufferedInputPart();
        doTestReadOverflow(in, bip, 0); // check near start
        doTestReadOverflow(in, bip, SIZE / 2); // check in the middle
    }

    private void doTestReadOverflow(ByteArrayInput in, BufferedInputPart bip, int pos) throws IOException {
        in.setPosition(pos);
        in.mark();
        bip.setInput(in, 10);
        readBytes(bip, pos, 5, 5); // expect full read
        readBytes(bip, pos + 5, 10, 5); // expect half of array
        readBytes(bip, pos + 10, 10, -1); // expect -1 at the end
    }

    @Test
    public void testEncapsulatedLengthIsBoundedByPart() throws IOException {
        ByteArrayInput in = createByteArrayInput();
        in.mark();
        BufferedInputPart bip = new BufferedInputPart(in, 10);
        bip.checkEncapsulatedLength(10, 0, Integer.MAX_VALUE);
        assertThrows(IOException.class, () -> bip.checkEncapsulatedLength(11, 0, Integer.MAX_VALUE));
        readBytesByOne(bip, 0, 3);
        bip.checkEncapsulatedLength(7, 0, Integer.MAX_VALUE);
        assertThrows(IOException.class, () -> bip.checkEncapsulatedLength(8, 0, Integer.MAX_VALUE));
        assertThrows(IOException.class, () -> bip.checkEncapsulatedLength(-2, -1, Integer.MAX_VALUE));
    }

    // Integer.MAX_VALUE passes the range check of every read below, and an array of that length
    // exceeds the VM limit, so a length that is not checked against the part fails with OutOfMemoryError.
    @Test
    public void testReadLengthBeyondPart() throws IOException {
        assertLengthBeyondPart(BufferedInput::readByteArray);
        assertLengthBeyondPart(BufferedInput::readUTFString);
        assertLengthBeyondPart(IOUtil::readCharArray);
        assertLengthBeyondPart(in -> in.readMarshalled(Marshaller.SERIALIZATION));
        assertLengthBeyondPart(in -> in.readProperties(new HashMap<>()));
        assertLengthBeyondPart(BufferedInput::readObject);
    }

    private static void assertLengthBeyondPart(Read read) throws IOException {
        ByteArrayOutput out = new ByteArrayOutput();
        out.writeCompactLong(Integer.MAX_VALUE);
        out.write(new byte[] {'A', 'B', 'C', 'D'});
        ByteArrayInput in = new ByteArrayInput(out.toByteArray());
        in.mark();
        BufferedInputPart bip = new BufferedInputPart(in, out.getPosition());
        IOException e = assertThrows(IOException.class, () -> read.read(bip));
        assertEquals(IOException.class, e.getClass());
    }

    private interface Read {
        void read(BufferedInput in) throws IOException;
    }

    private void readBytesByOne(BufferedInputPart bip, int base, int count) throws IOException {
        for (int i = base; i < base + count; i++) {
            assertEquals((byte) i, bip.readByte());
        }
    }

    private void readBytes(BufferedInputPart bip, int base, int count, int expected) throws IOException {
        byte[] buf = new byte[count];
        int n = bip.read(buf);
        assertEquals(expected, n);
        for (int i = 0; i < n; i++) {
            assertEquals((byte) (i + base), buf[i]);
        }
    }
}
