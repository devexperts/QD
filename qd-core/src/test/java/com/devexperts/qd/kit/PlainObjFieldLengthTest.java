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
import org.junit.Test;

import java.io.IOException;

import static org.junit.Assert.assertThrows;

@SuppressWarnings("deprecation")
public class PlainObjFieldLengthTest {

    // Integer.MAX_VALUE passes the plain range check, and a byte array of that length
    // exceeds the VM limit, so an unchecked length fails the same way on any heap size.
    @Test
    public void testObjectLengthBeyondInput() throws IOException {
        ByteArrayOutput out = new ByteArrayOutput();
        out.writeCompactLong(Integer.MAX_VALUE);
        out.write(new byte[] {'A', 'B', 'C', 'D'});

        ByteArrayInput source = new ByteArrayInput(out.toByteArray());
        source.mark();
        BufferedInputPart in = new BufferedInputPart(source, out.getPosition());
        PlainObjField field = new PlainObjField(0, "Object");
        assertThrows(IOException.class, () -> field.readObj(in));
    }
}
