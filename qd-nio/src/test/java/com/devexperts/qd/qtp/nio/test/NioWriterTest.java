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
package com.devexperts.qd.qtp.nio.test;

import com.devexperts.qd.qtp.nio.NioPoolCounters;
import com.devexperts.qd.qtp.nio.NioServerConnector;
import com.devexperts.qd.qtp.socket.ServerSocketTestHelper;
import com.dxfeed.promise.Promise;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.Assert.fail;

public class NioWriterTest {
    private static final String LOCAL_HOST = "127.0.0.1";
    private static final long TIMEOUT = 10_000;

    // More than loopback socket buffers hold
    private static final int PAYLOAD_SIZE = 16_000_000;

    private NioServerConnector connector;
    private Socket client;

    @Before
    public void setUp() throws Exception {
        String name = UUID.randomUUID().toString();
        Promise<Integer> port = ServerSocketTestHelper.createPortPromise(name);

        connector = new NioServerConnector(new TestApplicationConnectionFactory(PAYLOAD_SIZE), 0);
        connector.setName(name);
        connector.setBindAddr(LOCAL_HOST);
        connector.setWriterThreads(2);
        connector.start();

        // A client does not read data and blocks the writer
        client = new Socket();
        client.setReceiveBufferSize(50_000);
        client.setSoTimeout((int) TIMEOUT);
        client.connect(new InetSocketAddress(LOCAL_HOST, port.await(TIMEOUT, TimeUnit.MILLISECONDS)));

        if (!waitForWriters(1, 1))
            fail("writer did not register the connection for OP_WRITE: " + connector.getWriterPoolCounters());
    }

    @After
    public void tearDown() throws IOException, InterruptedException {
        if (client != null)
            client.close();
        if (connector != null)
            connector.stopAndWait();
    }

    @Test(timeout = 30_000L)
    public void testWriterStopsOnComplete() throws Exception {
        // Read all data
        InputStream in = client.getInputStream();
        byte[] buffer = new byte[50_000];
        long read = 0;
        while (read < PAYLOAD_SIZE) {
            int n = in.read(buffer);
            if (n < 0)
                fail("Connection closed");
            read += n;
        }

        if (!waitForWriters(0, 0))
            fail("Hanged selector thread: " + connector.getWriterPoolCounters());
    }

    @Test(timeout = 30_000L)
    public void testWriterStopsAfterExternalConnectionClose() throws Exception {
        // Close connections on the timer thread
        connector.closeConnections(100, "0.01s", false);

        if (!waitForWriters(0, 0))
            fail("Hanged selector thread: " + connector.getWriterPoolCounters());
    }

    private boolean waitForWriters(int sockets, int threads) throws InterruptedException {
        return waitFor(() -> {
            NioPoolCounters counters = connector.getWriterPoolCounters();
            return counters.getRegisteredSockets() == sockets && counters.getActiveThreads() == threads;
        });
    }

    private static boolean waitFor(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + TIMEOUT;
        while (!condition.getAsBoolean()) {
            if (System.currentTimeMillis() > deadline)
                return false;
            Thread.sleep(10);
        }
        return true;
    }
}
