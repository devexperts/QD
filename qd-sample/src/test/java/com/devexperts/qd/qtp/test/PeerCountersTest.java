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
package com.devexperts.qd.qtp.test;

import com.devexperts.connector.proto.ApplicationConnectionFactory;
import com.devexperts.qd.DataRecord;
import com.devexperts.qd.QDAgent;
import com.devexperts.qd.QDCollector;
import com.devexperts.qd.QDContract;
import com.devexperts.qd.QDDistributor;
import com.devexperts.qd.QDFactory;
import com.devexperts.qd.QDStream;
import com.devexperts.qd.QDTicker;
import com.devexperts.qd.SubscriptionFilter;
import com.devexperts.qd.kit.CompositeFilters;
import com.devexperts.qd.ng.RecordBuffer;
import com.devexperts.qd.ng.RecordMode;
import com.devexperts.qd.qtp.AgentAdapter;
import com.devexperts.qd.qtp.ChannelShaper;
import com.devexperts.qd.qtp.MessageConnector;
import com.devexperts.qd.qtp.MessageConnectors;
import com.devexperts.qd.qtp.MessageDescriptor;
import com.devexperts.qd.qtp.MessageType;
import com.devexperts.qd.qtp.ProtocolDescriptor;
import com.devexperts.qd.qtp.socket.ServerSocketTestHelper;
import com.devexperts.qd.qtp.test.util.CapturingDistributorFactory;
import com.devexperts.qd.stats.QDStats;
import com.devexperts.qd.test.TestDataScheme;
import com.devexperts.test.ThreadCleanCheck;
import com.dxfeed.promise.Promise;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.Timeout;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static org.awaitility.Awaitility.waitAtMost;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Tests that the server reports to the client what it rejected or lost on their connection: the subscription it
 * rejects by {@code maxSub} or by the filter of a channel, and the data it drops on a buffer overflow.
 *
 * <p>A server and a client connect over a local port. The server counts each event in the stats of its connection
 * and sends the totals in its protocol descriptor once a status period, and the client copies them into the stats of
 * its own connection. Each test checks all three: the server stats, the descriptor that reached the client, and the
 * client stats.
 */
public class PeerCountersTest {
    @Rule
    public Timeout globalTimeout = new Timeout(60, TimeUnit.SECONDS);

    private static final long WAIT_TIMEOUT = 10_000;

    // The server sends its counters at most once a status period, which is 10 s by default
    private static final String STATUS_PERIOD = "statusPeriod=0.1s";

    private static final TestDataScheme SCHEME = new TestDataScheme();
    private static final DataRecord RECORD = SCHEME.getRecord(0);

    private final QDTicker serverTicker = QDFactory.getDefaultFactory().tickerBuilder().withScheme(SCHEME).build();
    private final QDStream serverStream = QDFactory.getDefaultFactory().streamBuilder().withScheme(SCHEME).build();
    private final QDTicker clientTicker = QDFactory.getDefaultFactory().tickerBuilder().withScheme(SCHEME).build();
    private final QDStream clientStream = QDFactory.getDefaultFactory().streamBuilder().withScheme(SCHEME).build();

    private List<MessageConnector> serverConnectors;
    private List<MessageConnector> clientConnectors;
    private CapturingDistributorFactory clientFactory;
    private int port;

    @Before
    public void setUp() {
        ThreadCleanCheck.before();
    }

    @After
    public void tearDown() {
        if (clientConnectors != null)
            MessageConnectors.stopMessageConnectors(clientConnectors);
        if (serverConnectors != null)
            MessageConnectors.stopMessageConnectors(serverConnectors);
        ThreadCleanCheck.after();
    }

    @Test
    public void testRejectionByMaxSubReachesClient() {
        startServer(MessageConnectors.applicationConnectionFactory(new AgentAdapter.Factory(serverTicker)),
            ",channels=(ticker[maxSub=1])");
        QDAgent agent = startClient(clientTicker);
        subscribe(agent, "A");
        awaitSubscribed(serverTicker, "A");
        // The channel checks the limit before each batch, so the limit rejects the whole batch after A
        subscribe(agent, "B", "C");

        awaitClientValue(QDStats.SValue.IO_REJECTED_SUB_LIMIT, 2);
        assertEquals(2, serverValue(QDStats.SValue.IO_REJECTED_SUB_LIMIT));
        assertEquals("2", lastReceived(desc -> desc.getReceive(MessageType.TICKER_ADD_SUBSCRIPTION),
            ProtocolDescriptor.REJECTED_SUB_LIMIT_INFO_PROPERTY));
        assertFalse(isSubscribed(serverTicker, "B"));
        assertFalse(isSubscribed(serverTicker, "C"));
    }

    @Test
    public void testRejectionByChannelFilterReachesClient() {
        ChannelShaper channel = new ChannelShaper(QDContract.TICKER, null);
        channel.setCollector(serverTicker);
        // A fast filter, so the agent of the channel runs it and counts what it rejects
        channel.setSubscriptionFilter(new ChannelOnlyFilter(CompositeFilters.valueOf("A*", SCHEME), true));
        startServer(MessageConnectors.applicationConnectionFactory(
            stats -> new AgentAdapter(SCHEME, stats).initialize(channel)), "");
        QDAgent agent = startClient(clientTicker);
        subscribe(agent, "A", "B");

        awaitClientValue(QDStats.SValue.IO_REJECTED_SUB_FILTER, 1);
        assertEquals(1, serverValue(QDStats.SValue.IO_REJECTED_SUB_FILTER));
        assertEquals("1", lastReceived(desc -> desc.getReceive(MessageType.TICKER_ADD_SUBSCRIPTION),
            ProtocolDescriptor.REJECTED_SUB_FILTER_INFO_PROPERTY));
        awaitSubscribed(serverTicker, "A");
        assertFalse(isSubscribed(serverTicker, "B"));
    }

    @Test
    public void testDropOnBufferOverflowReachesClient() {
        ChannelShaper channel = new ChannelShaper(QDContract.STREAM, null);
        channel.setCollector(serverStream);
        startServer(MessageConnectors.applicationConnectionFactory(stats -> new AgentAdapter(SCHEME, stats) {
            @Override
            protected QDAgent createAgent(QDCollector collector, SubscriptionFilter filter, String keyProperties) {
                QDAgent agent = super.createAgent(collector, filter, keyProperties);
                agent.setMaxBufferSize(1);
                return agent;
            }
        }.initialize(channel)), "");
        QDAgent agent = startClient(clientStream);
        subscribe(agent, "A");
        awaitSubscribed(serverStream, "A");
        publish(serverStream, "A", 10); // one batch, so the agent buffer of one record overflows

        waitAtMost(WAIT_TIMEOUT, TimeUnit.MILLISECONDS).untilAsserted(() -> {
            long dropped = serverValue(QDStats.SValue.IO_DROPPED_RECORDS);
            assertTrue("records dropped at the server", dropped > 0);
            assertEquals("records dropped at the server, as the client knows", dropped,
                clientValue(QDStats.SValue.IO_DROPPED_RECORDS));
        });
        assertEquals(String.valueOf(serverValue(QDStats.SValue.IO_DROPPED_RECORDS)),
            lastReceived(desc -> desc.getSend(MessageType.STREAM_DATA),
                ProtocolDescriptor.DROPPED_RECORDS_INFO_PROPERTY));
    }

    // ------------- steps and checks -------------

    private void startServer(ApplicationConnectionFactory factory, String options) {
        String name = UUID.randomUUID().toString();
        Promise<Integer> portPromise = ServerSocketTestHelper.createPortPromise(name);
        serverConnectors = MessageConnectors.createMessageConnectors(factory,
            ":0[name=" + name + "," + STATUS_PERIOD + options + "]", new QDStats(QDStats.SType.ANY, SCHEME));
        MessageConnectors.startMessageConnectors(serverConnectors);
        port = portPromise.await(WAIT_TIMEOUT, TimeUnit.MILLISECONDS);
    }

    // Connects a client that has a ticker and a stream, and returns an agent of the given one
    private QDAgent startClient(QDCollector collector) {
        clientFactory = new CapturingDistributorFactory(clientTicker, clientStream, null, null);
        clientConnectors = MessageConnectors.createMessageConnectors(
            MessageConnectors.applicationConnectionFactory(clientFactory), "localhost:" + port,
            new QDStats(QDStats.SType.ANY, SCHEME));
        MessageConnectors.startMessageConnectors(clientConnectors);
        return collector.agentBuilder().build();
    }

    private static void subscribe(QDAgent agent, String... symbols) {
        RecordBuffer sub = RecordBuffer.getInstance(RecordMode.SUBSCRIPTION);
        for (String symbol : symbols) {
            sub.add(RECORD, SCHEME.getCodec().encode(symbol), symbol);
        }
        agent.addSubscription(sub);
        sub.release();
    }

    private static void publish(QDStream stream, String symbol, int count) {
        QDDistributor distributor = stream.distributorBuilder().build();
        RecordBuffer data = RecordBuffer.getInstance(RecordMode.DATA);
        for (int i = 0; i < count; i++) {
            data.add(RECORD, SCHEME.getCodec().encode(symbol), symbol);
        }
        distributor.process(data);
        data.release();
    }

    private static boolean isSubscribed(QDCollector collector, String symbol) {
        return collector.isSubscribed(RECORD, SCHEME.getCodec().encode(symbol), symbol, 0);
    }

    private static void awaitSubscribed(QDCollector collector, String symbol) {
        waitAtMost(WAIT_TIMEOUT, TimeUnit.MILLISECONDS).until(() -> isSubscribed(collector, symbol));
    }

    private long serverValue(QDStats.SValue value) {
        return serverConnectors.get(0).getStats().getValue(value);
    }

    private long clientValue(QDStats.SValue value) {
        return clientConnectors.get(0).getStats().getValue(value);
    }

    private void awaitClientValue(QDStats.SValue value, long expected) {
        waitAtMost(WAIT_TIMEOUT, TimeUnit.MILLISECONDS).untilAsserted(() ->
            assertEquals("server counter, as the client knows it", expected, clientValue(value)));
    }

    // The client captures each descriptor as its difference from the previous one, so a counter appears in the
    // descriptors where it changed, and the last of them carries its current value
    private String lastReceived(Function<ProtocolDescriptor, MessageDescriptor> message, String property) {
        String value = null;
        for (ProtocolDescriptor desc : clientFactory.incoming()) {
            MessageDescriptor md = message.apply(desc);
            if (md != null && md.getProperty(property) != null)
                value = md.getProperty(property);
        }
        return value;
    }
}
