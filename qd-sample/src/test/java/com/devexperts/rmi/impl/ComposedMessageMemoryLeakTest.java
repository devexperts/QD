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
package com.devexperts.rmi.impl;

import java.lang.ref.WeakReference;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.devexperts.qd.DataProvider;
import com.devexperts.qd.SubscriptionProvider;
import com.devexperts.qd.qtp.AbstractMessageVisitor;
import com.devexperts.qd.qtp.MessageType;
import com.devexperts.qd.qtp.MessageVisitor;
import com.devexperts.rmi.RMIEndpoint;
import com.devexperts.rmi.RMIOperation;
import com.devexperts.rmi.RMIRequest;
import com.devexperts.rmi.test.NTU;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * Checks that a closed connection does not keep a composed response that was not sent to the peer.
 */
public class ComposedMessageMemoryLeakTest {

    private static final int RESULT_SIZE = 1024 * 1024;
    private static final RMIOperation<byte[]> GET_DATA = RMIOperation.valueOf(DataService.class, byte[].class, "getData");

    private static final MessageVisitor FULL_VISITOR = new AbstractMessageVisitor() {
        @Override
        public boolean visitData(DataProvider provider, MessageType message) {
            return true;
        }

        @Override
        public boolean visitSubscription(SubscriptionProvider provider, MessageType message) {
            return true;
        }

        @Override
        public boolean visitOtherMessage(int messageType, byte[] messageBytes, int offset, int length) {
            return true;
        }
    };

    private final ExecutorService executor = Executors.newFixedThreadPool(2);

    private RMIEndpointImpl server;
    private RMIEndpointImpl client;
    private RMIRequest<byte[]> request;

    // Result of the last service invocation
    private volatile WeakReference<byte[]> resultRef;

    @Before
    public void setUp() {
        server = (RMIEndpointImpl) RMIEndpoint.newBuilder()
            .withName("Server")
            .withSide(RMIEndpoint.Side.SERVER)
            .build();
        client = (RMIEndpointImpl) RMIEndpoint.newBuilder()
            .withName("Client")
            .withSide(RMIEndpoint.Side.CLIENT)
            .build();
        server.getServer().setDefaultExecutor(executor);
        client.getClient().setDefaultExecutor(executor);
        server.getServer().export(new DataServiceImpl(), DataService.class);
    }

    @After
    public void tearDown() {
        if (request != null) {
            request.cancelOrAbort();
        }
        client.close();
        server.close();
        executor.shutdown();
    }

    @Test
    public void testComposedResponseIsReleasedOnClose() throws Exception {
        int port = NTU.connectServer(server);
        NTU.connect(client, NTU.localHost(port));

        // The first request makes sure that both sides have completed the handshake before the composer is locked
        request = client.getClient().createRequest(null, GET_DATA);
        request.send();
        assertEquals(RESULT_SIZE, request.getBlocking().length);

        // Strong reference to the connection plays the role of anything that outlives the closed connection
        RMIConnection connection = server.concurrentConnectionsIterator().next();
        MessageComposer composer = connection.messageComposer;

        // The lock keeps the writer thread of the server away from the composer till the end of the check,
        // so the test is the only one who composes and retrieves the response.
        synchronized (composer) {
            request = client.getClient().createRequest(null, GET_DATA);
            request.send();
            assertTrue("Task is not completed", NTU.waitCondition(10_000, 10, connection.tasksManager::hasCompletedTask));

            // Compose the response and leave it in the queue, because the visitor accepts nothing
            assertTrue("Response is not waiting", composer.retrieveRMIMessages(FULL_VISITOR, RMIQueueType.RESPONSE));
            assertFalse("Response is not composed", connection.tasksManager.hasCompletedTask());

            connection.close();

            assertTrue("Closed connection keeps the composed response", NTU.waitCondition(10_000, 100, () -> {
                System.gc();
                return resultRef.get() == null;
            }));
        }
        assertTrue(connection.closed);
    }

    private interface DataService {
        byte[] getData();
    }

    private class DataServiceImpl implements DataService {
        @Override
        public byte[] getData() {
            byte[] result = new byte[RESULT_SIZE];
            resultRef = new WeakReference<>(result);
            return result;
        }
    }
}
