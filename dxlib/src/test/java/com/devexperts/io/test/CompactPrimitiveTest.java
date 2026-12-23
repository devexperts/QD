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

import com.devexperts.io.ByteArrayOutput;
import com.devexperts.io.Marshalled;
import com.devexperts.io.Marshaller;
import com.devexperts.io.MarshallingException;
import org.junit.Test;

import java.io.IOException;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

public class CompactPrimitiveTest {

    @Test
    public void testCompactPrimitive() throws IOException {
        checkReadWrite(null, void.class);
        checkReadWrite(true, boolean.class);
        checkReadWrite((byte) 123, byte.class);
        checkReadWrite('%', char.class);
        checkReadWrite((short) 12345, short.class);
        checkReadWrite(1234567890, int.class);
        checkReadWrite(1234567890123456789L, long.class);
        checkReadWrite(1.2345F, float.class);
        checkReadWrite(1.2345, double.class);
        checkReadWrite("Abc!", String.class);
        checkReadWrite("", String.class);
        checkReadWrite(null, String.class);

        checkReadWrite(null, byte[].class);
        String[][][][][] sss = new String[1][2][3][4][5];
        sss[0][1][2][3][4] = "hi!";
        sss[0][0][1][2][3] = "=)";
        for (int i = 0; i < 4; i++) {
            for (int j = 0; j < 5; j++) {
                sss[0][1][0][i][j] = i + "" + j;
            }
        }
        checkReadWrite(sss, String[][][][][].class);
    }

    // Integer.MAX_VALUE passes the range check, and an array of that length exceeds the VM limit,
    // so a length that is not checked against the bytes fails with OutOfMemoryError.
    // A length of 100 fits into the heap, so only the cause tells a rejected length from a read past the end.
    @Test
    public void testArrayLengthBeyondBytes() throws IOException {
        Marshalled<Object[]> beyondVmLimit = corruptArrayLength(Integer.MAX_VALUE);
        MarshallingException e = assertThrows(MarshallingException.class, beyondVmLimit::getObject);
        assertEquals(IOException.class, e.getCause().getClass());

        Marshalled<Object[]> beyondBytes = corruptArrayLength(100);
        e = assertThrows(MarshallingException.class, beyondBytes::getObject);
        assertEquals(IOException.class, e.getCause().getClass());
    }

    private static Marshalled<Object[]> corruptArrayLength(long length) throws IOException {
        Marshaller.Typed<Object[]> marshaller = Marshaller.forClasses(long[].class);
        byte[] bytes = Marshalled.forObject(new Object[] {new long[] {1, 2, 3}}, marshaller).getBytes();
        // the declared types signature (4 bytes), then the array length as a compact value
        assertEquals(3, bytes[4]);

        ByteArrayOutput out = new ByteArrayOutput();
        out.write(bytes, 0, 4);
        out.writeCompactLong(length);
        out.write(bytes, 5, bytes.length - 5);
        return Marshalled.forBytes(out.toByteArray(), marshaller);
    }

    private static void checkReadWrite(Object value, Class<?> clazz) throws IOException {
        byte[] bytes = Marshalled.forObject(new Object[] {value}, Marshaller.forClasses(clazz)).getBytes();
        Object result = (Marshalled.forBytes(bytes, Marshaller.forClasses(clazz)).getObject())[0];
        ObjectUtilTest.assertDeepEquals(value, result);
    }
}
