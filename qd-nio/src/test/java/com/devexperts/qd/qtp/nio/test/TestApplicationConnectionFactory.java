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

import com.devexperts.connector.proto.ApplicationConnection;
import com.devexperts.connector.proto.ApplicationConnectionFactory;
import com.devexperts.connector.proto.TransportConnection;
import com.devexperts.io.ChunkList;

// Test factory whose connections send a single payload of zeros on start and ignore incoming data
class TestApplicationConnectionFactory extends ApplicationConnectionFactory {
    private final int payloadSize;

    TestApplicationConnectionFactory() {
        this(0);
    }

    TestApplicationConnectionFactory(int payloadSize) {
        this.payloadSize = payloadSize;
    }

    @Override
    public ApplicationConnection<?> createConnection(TransportConnection transportConnection) {
        return new ApplicationConnection<TestApplicationConnectionFactory>(this, transportConnection) {
            private boolean sent;

            @Override
            protected void startImpl() {
                if (payloadSize > 0)
                    notifyChunksAvailable();
            }

            @Override
            public ChunkList retrieveChunks(Object owner) {
                if (payloadSize == 0 || sent)
                    return null;
                sent = true;
                return ChunkList.wrap(new byte[payloadSize], owner);
            }

            @Override
            public boolean processChunks(ChunkList chunks, Object owner) {
                return false;
            }
        };
    }

    @Override
    public String toString() {
        return "Test";
    }
}
