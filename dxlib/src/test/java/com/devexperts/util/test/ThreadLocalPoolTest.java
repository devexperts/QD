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
package com.devexperts.util.test;

import com.devexperts.util.ThreadLocalPool;
import org.junit.Test;

import java.lang.reflect.Field;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

public class ThreadLocalPoolTest {

    @Test
    public void testPollClearPollElement() throws ReflectiveOperationException {
        ThreadLocalPool<Object> pool = new ThreadLocalPool<>(3, 16);
        Object a = new Object();
        Object b = new Object();
        Object c = new Object();
        pool.offer(a);
        pool.offer(b);
        pool.offer(c);
        assertSame(c, pool.poll());
        assertSame(b, pool.poll());
        assertSame(a, pool.poll());
        assertNull(pool.poll());

        Object[] local = threadLocalStack(pool);
        for (Object o: local) {
            assertNull(o);
        }
    }

    private static Object[] threadLocalStack(ThreadLocalPool<?> pool) throws ReflectiveOperationException {
        Field localField = ThreadLocalPool.class.getDeclaredField("local");
        localField.setAccessible(true);
        Object entry = ((ThreadLocal<?>) localField.get(pool)).get();
        assertNotNull(entry);
        Field stackField = entry.getClass().getDeclaredField("stack");
        stackField.setAccessible(true);
        return (Object[]) stackField.get(entry);
    }
}
