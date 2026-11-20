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

import com.devexperts.qd.DataRecord;
import com.devexperts.qd.DataScheme;
import com.devexperts.qd.QDContract;
import com.devexperts.qd.QDDistributor;
import com.devexperts.qd.QDFactory;
import com.devexperts.qd.QDFilter;
import com.devexperts.qd.QDTicker;
import com.devexperts.qd.kit.CompositeFilters;
import com.devexperts.qd.kit.PentaCodec;
import com.devexperts.qd.ng.AbstractRecordSink;
import com.devexperts.qd.ng.RecordBuffer;
import com.devexperts.qd.ng.RecordCursor;
import com.devexperts.qd.ng.RecordMode;
import com.devexperts.qd.ng.RecordSink;
import com.devexperts.qd.qtp.AgentAdapter;
import com.devexperts.qd.qtp.ChannelShaper;
import com.devexperts.qd.qtp.MessageConnector;
import com.devexperts.qd.qtp.MessageConnectors;
import com.devexperts.qd.qtp.socket.ServerSocketTestHelper;
import com.devexperts.qd.stats.QDStats;
import com.devexperts.test.ThreadCleanCheck;
import com.dxfeed.api.DXEndpoint;
import com.dxfeed.api.DXFeedSubscription;
import com.dxfeed.event.market.Trade;
import com.dxfeed.event.market.impl.TradeMapping;
import com.dxfeed.promise.Promise;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.Timeout;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;

/**
 * Tests the subscription path of a channel in each of its configurations.
 *
 * <p>The first line of each test creates the one ticker channel it exercises. A server on a local port gets an
 * adapter with this channel, and a {@code DXEndpoint} client with zero aggregation period and no permanent
 * subscription connects to it. Each step changes the subscription or the filter of the channel and checks three
 * things: which symbols reach the distributor, how many tasks the executor gets, and whether the data of the symbol
 * reaches the client.
 *
 * <p>The configuration decides where the channel runs its filter:
 * <ul>
 * <li>{@code createChannel} - no executor, fast filter, {@code SUB_FILTER_AGENT}. The agent runs the filter under the
 *     global lock on the reader thread. A filter change replaces the agent: the old agent removes the subscription,
 *     and the new agent adds it again.
 * <li>{@code createExecutorChannel} - executor, {@code SUB_FILTER_EXECUTOR} with a fast and a slow filter alike.
 *     Each subscription batch queues a filter task, and this task queues one more task for the accepted symbols.
 *     A filter change queues a reconfiguration task, and one more task if the subscription changes.
 * <li>{@code createKeepRejectedChannel} - no executor, {@code keepRejected}, {@code SUB_FILTER_PROCESS}. The channel
 *     runs the filter on the reader thread and keeps the rejected symbols in its rejected agent. A filter change
 *     moves symbols between the two agents without tasks.
 * <li>{@code createExecutorKeepRejectedChannel} - executor, {@code keepRejected}, {@code SUB_FILTER_EXECUTOR}. The
 *     tasks are those of {@code createExecutorChannel}, and the filter task also keeps the rejected symbols in the
 *     rejected agent.
 * </ul>
 *
 * <p>The executor only queues each task. The test thread runs the tasks one at a time with {@code executeOne()}, so
 * it controls their order and counts them.
 *
 * <p>The tests that depend on how the subscription is split into batches start the adapter without a connection and
 * hand it each batch themselves, since a client may join several subscription changes into one message.
 */
public class ChannelShaperTest {
    @Rule
    public Timeout globalTimeout = new Timeout(60, TimeUnit.SECONDS);

    // Every wait is bounded so that a wrong expectation fails at the point it is made instead of hanging until
    // the class timeout. The bound covers a connection handshake on localhost, not a context switch: the executor
    // here is the test thread itself
    private static final long WAIT_TIMEOUT = 10_000;

    private static final DataScheme SCHEME = QDFactory.getDefaultScheme();
    private static final DataRecord RECORD = SCHEME.findRecordByName("Trade");

    private final QDTicker ticker = QDFactory.getDefaultFactory().createTicker(SCHEME);
    private final QDDistributor distributor = ticker.distributorBuilder().build();
    private final BlockingQueue<String> addSubQueue = new ArrayBlockingQueue<>(100);
    private final BlockingQueue<String> remSubQueue = new ArrayBlockingQueue<>(100);
    private final BlockingQueue<Runnable> executorQueue = new ArrayBlockingQueue<>(100);
    private double lastPrice = 12.34;

    private final DXFeedSubscription<Trade> subscription = new DXFeedSubscription<>(Trade.class);
    private final BlockingQueue<Trade> incomingEventsQueue = new ArrayBlockingQueue<>(100);

    private List<MessageConnector> connectors;
    private DXEndpoint endpoint;

    @Before
    public void setUp() {
        ThreadCleanCheck.before();
        distributor.getAddedRecordProvider().setRecordListener(provider -> provider.retrieve(symbolsTo(addSubQueue)));
        distributor.getRemovedRecordProvider().setRecordListener(provider -> provider.retrieve(symbolsTo(remSubQueue)));
        subscription.addEventListener(incomingEventsQueue::addAll);
    }

    @After
    public void tearDown() {
        if (endpoint != null)
            endpoint.close();
        if (connectors != null)
            MessageConnectors.stopMessageConnectors(connectors);
        ThreadCleanCheck.after();
    }

    // ------------- the channel under test -------------

    private ChannelShaper createChannel(QDFilter filter) {
        return connect(new ChannelShaper(QDContract.TICKER, null), filter);
    }

    private ChannelShaper createExecutorChannel(QDFilter filter) {
        return connect(new ChannelShaper(QDContract.TICKER, executorQueue::add), filter);
    }

    private ChannelShaper createKeepRejectedChannel(QDFilter filter) {
        return connect(new ChannelShaper(QDContract.TICKER, null, true), filter);
    }

    private ChannelShaper createExecutorKeepRejectedChannel(QDFilter filter) {
        return connect(new ChannelShaper(QDContract.TICKER, executorQueue::add, true), filter);
    }

    // Starts a server whose adapter has this one channel and connects the client to it
    private ChannelShaper connect(ChannelShaper channel, QDFilter filter) {
        channel.setCollector(ticker);
        channel.setSubscriptionFilter(filter);
        String name = UUID.randomUUID().toString();
        Promise<Integer> port = ServerSocketTestHelper.createPortPromise(name);
        connectors = MessageConnectors.createMessageConnectors(MessageConnectors.applicationConnectionFactory(
            stats -> new AgentAdapter(SCHEME, QDStats.VOID).initialize(channel)), ":0[name=" + name + "]");
        MessageConnectors.startMessageConnectors(connectors);
        // use builder to overwrite dxfeed.properties if they are used
        endpoint = DXEndpoint.newBuilder()
            .withProperty(DXEndpoint.DXFEED_ADDRESS_PROPERTY,
                "localhost:" + port.await(WAIT_TIMEOUT, TimeUnit.MILLISECONDS))
            .withProperty(DXEndpoint.DXFEED_AGGREGATION_PERIOD_PROPERTY, "0")
            .withProperty("dxfeed.qd.subscribe.ticker", "")
            .build();
        endpoint.getFeed().attachSubscription(subscription);
        return channel;
    }

    private static ChannelOnlyFilter filter(String spec) {
        return new ChannelOnlyFilter(CompositeFilters.valueOf(spec, SCHEME), true);
    }

    private static ChannelOnlyFilter slowFilter(String spec) {
        return new ChannelOnlyFilter(CompositeFilters.valueOf(spec, SCHEME), false);
    }

    // ------------- channel without executor -------------

    @Test
    public void testChannelFiltersInPlace() throws InterruptedException {
        createChannel(filter("A*"));
        subscription.addSymbols("B", "A");
        assertSubAddOnly("A");
        assertDataGoesThrough("A");
    }

    @Test
    public void testChannelReplacesAgentOnFilterChange() throws InterruptedException {
        ChannelShaper channel = createChannel(filter("A*"));
        subscription.addSymbols("A");
        assertSubAddOnly("A");
        channel.setSubscriptionFilter(filter("A*"));
        assertSubAddRemove("A"); // the old agent removes A, and the new agent adds it again
        assertDataGoesThrough("A");
    }

    @Test
    public void testChannelUnsubscribesWhenCollectorRemoved() throws InterruptedException {
        ChannelShaper channel = createChannel(filter("A*"));
        subscription.addSymbols("A");
        assertSubAddOnly("A");
        channel.setCollector(null);
        assertSubRemoveOnly("A");
    }

    // ------------- channel with executor -------------

    @Test
    public void testExecutorChannelFiltersInTask() throws InterruptedException {
        createExecutorChannel(filter("A*"));
        subscription.addSymbols("B");
        executeOne(); // filter task rejects B, no follow-up task
        assertNoTasks();
        subscription.addSymbols("A");
        executeOne(); // filter task accepts A and queues the subscribe task
        assertNoSubAddRemove();
        executeOne(); // subscribe task
        assertSubAddOnly("A");
        assertNoTasks();
        assertDataGoesThrough("A");
    }

    @Test
    public void testExecutorChannelRunsSlowFilterInTask() throws InterruptedException {
        createExecutorChannel(slowFilter("A*"));
        subscription.addSymbols("A");
        executeOne(); // filter task accepts A and queues the subscribe task
        assertNoSubAddRemove();
        executeOne(); // subscribe task
        assertSubAddOnly("A");
        assertNoTasks();
        assertDataGoesThrough("A");
    }

    @Test
    public void testExecutorChannelReconfiguresInOneTask() throws InterruptedException {
        ChannelShaper channel = createExecutorChannel(filter("A*"));
        subscribeInExecutor("A");
        channel.setSubscriptionFilter(filter("A*"));
        executeOne(); // reconfiguration task: the new filter accepts A, no follow-up task
        assertNoTasks();
        assertNoSubAddRemove();
        assertDataGoesThrough("A");
    }

    @Test
    public void testExecutorChannelRemovesRejectedSymbolInSecondTask() throws InterruptedException {
        ChannelShaper channel = createExecutorChannel(filter("A*"));
        subscribeInExecutor("A");
        channel.setSubscriptionFilter(filter("B*"));
        executeOne(); // reconfiguration task: the new filter rejects A, so it queues the unsubscribe task
        assertNoSubAddRemove();
        executeOne(); // unsubscribe task
        assertSubRemoveOnly("A");
        assertNoTasks();
    }

    @Test
    public void testExecutorChannelUnsubscribesInTwoTasks() throws InterruptedException {
        createExecutorChannel(filter("A*"));
        subscribeInExecutor("A");
        subscription.removeSymbols("A");
        executeOne(); // filter task accepts the removal of A and queues the unsubscribe task
        assertNoSubAddRemove();
        executeOne(); // unsubscribe task
        assertSubRemoveOnly("A");
        assertNoTasks();
    }

    // ------------- channel that keeps rejected subscription -------------

    @Test
    public void testKeepRejectedChannelReturnsRejectedSymbolWhenFilterWidens() throws InterruptedException {
        ChannelShaper channel = createKeepRejectedChannel(filter("A*"));
        subscription.addSymbols("B", "A");
        assertSubAddOnly("A");
        channel.setSubscriptionFilter(filter("A*,B"));
        assertSubAddOnly("B");
        assertDataGoesThrough("B");
    }

    @Test
    public void testKeepRejectedChannelReturnsSymbolWhenNothingWasAccepted() throws InterruptedException {
        ChannelOnlyFilter initialFilter = filter("A*");
        ChannelShaper channel = createKeepRejectedChannel(initialFilter);
        subscription.addSymbols("B");
        // B never reaches the distributor, so only the filter shows that the channel has received it
        initialFilter.awaitFirstAccept(WAIT_TIMEOUT);
        channel.setSubscriptionFilter(filter("A*,B"));
        assertSubAddOnly("B");
        assertDataGoesThrough("B");
    }

    @Test
    public void testKeepRejectedChannelReturnsSymbolRemovedByNarrowerFilter() throws InterruptedException {
        ChannelShaper channel = createKeepRejectedChannel(filter("A*"));
        subscription.addSymbols("A", "A2");
        assertSubAddOnly("A", "A2");
        channel.setSubscriptionFilter(filter("A"));
        assertSubRemoveOnly("A2");
        assertDataGoesThrough("A");
        channel.setSubscriptionFilter(filter("A*"));
        assertSubAddOnly("A2");
        assertDataGoesThrough("A2");
    }

    // ------------- channel with executor that keeps rejected subscription -------------

    @Test
    public void testExecutorKeepRejectedChannelReturnsRejectedSymbolWhenFilterWidens() throws InterruptedException {
        ChannelShaper channel = createExecutorKeepRejectedChannel(filter("A*"));
        // Subscribe to A to create the agent (part of setup)
        subscribeInExecutor("A");

        // Subscribe to B below is rejected in one task
        subscription.addSymbols("B");
        executeOne(); // filter task rejects B and keeps it in the rejected agent, no follow-up task
        assertNoTasks();
        assertNoSubAddRemove();
        channel.setSubscriptionFilter(filter("A*,B"));
        executeOne(); // reconfiguration task: the new filter accepts B, so it queues the subscribe task
        assertNoSubAddRemove();
        executeOne(); // subscribe task
        assertSubAddOnly("B");
        assertNoTasks();
        assertDataGoesThrough("B");
    }

    // ------------- subscription batches handed to the adapter -------------

    @Test
    public void testExecutorChannelMergesSingleSymbolBatchesIntoOneAction() throws InterruptedException {
        AgentAdapter adapter = startAdapter(new ChannelShaper(QDContract.TICKER, executorQueue::add), filter("A*"));
        String[] symbols = symbols("A", 100);
        for (String symbol : symbols) {
            addSub(adapter, symbol);
        }
        // The first batch schedules the queue, and every later batch merges into the action still waiting in it
        assertEquals("tasks", 2, executeAll()); // filter task, then subscribe task
        assertSubAddOnly(symbols);
    }

    @Test
    public void testExecutorChannelMergesRemovalsIntoOneActionAfterAdditions() throws InterruptedException {
        AgentAdapter adapter = startAdapter(new ChannelShaper(QDContract.TICKER, executorQueue::add), filter("A*"));
        String[] symbols = symbols("A", 10);
        String[] removed = Arrays.copyOf(symbols, 5);
        for (String symbol : symbols) {
            addSub(adapter, symbol);
        }
        for (String symbol : removed) {
            removeSub(adapter, symbol);
        }
        // The additions merge into one action and the removals into another, each a filter task and a change task
        assertEquals("tasks", 4, executeAll());
        // Applied before the additions, a removal would find nothing to remove and its symbol would stay subscribed
        Set<String> kept = new HashSet<>(Arrays.asList(symbols));
        Arrays.asList(removed).forEach(kept::remove);
        for (String symbol : symbols) {
            assertEquals(symbol + " subscribed", kept.contains(symbol), isSubscribed(symbol));
        }
        assertEquals(new HashSet<>(Arrays.asList(symbols)), takeSymbols(addSubQueue, symbols.length));
        assertSubRemoveOnly(removed);
    }

    @Test
    public void testKeepRejectedChannelAtMaxSubDropsRejectedSymbol() throws InterruptedException {
        ChannelShaper channel = new ChannelShaper(QDContract.TICKER, null, true);
        channel.setMaxSub(1);
        AgentAdapter adapter = startAdapter(channel, filter("A*"));
        addSub(adapter, "B"); // the filter rejects B, and the rejected agent keeps it
        addSub(adapter, "C"); // the rejected agent already holds maxSub symbols, so the limit rejects C
        assertEquals("Ticker=1", adapter.getRejectedSubLimitStr());
        channel.setSubscriptionFilter(filter("A*,B,C"));
        assertSubAddOnly("B");
    }

    // ------------- steps and checks -------------

    // Starts an adapter with this one channel and no connection. Each call of addSub or removeSub then hands the
    // channel exactly one batch, while a client may join several subscription changes into one message
    private AgentAdapter startAdapter(ChannelShaper channel, QDFilter filter) {
        channel.setCollector(ticker);
        channel.setSubscriptionFilter(filter);
        AgentAdapter adapter = new AgentAdapter(SCHEME, QDStats.VOID).initialize(channel);
        adapter.start();
        return adapter;
    }

    private static void addSub(AgentAdapter adapter, String symbol) {
        RecordBuffer sub = oneSymbol(symbol);
        adapter.processTickerAddSubscription(sub);
        sub.release();
    }

    private static void removeSub(AgentAdapter adapter, String symbol) {
        RecordBuffer sub = oneSymbol(symbol);
        adapter.processTickerRemoveSubscription(sub);
        sub.release();
    }

    private static RecordBuffer oneSymbol(String symbol) {
        RecordBuffer sub = RecordBuffer.getInstance(RecordMode.SUBSCRIPTION);
        sub.add(RECORD, PentaCodec.INSTANCE.encode(symbol), symbol);
        return sub;
    }

    private static String[] symbols(String prefix, int count) {
        String[] symbols = new String[count];
        for (int i = 0; i < count; i++) {
            symbols[i] = prefix + i;
        }
        return symbols;
    }

    private boolean isSubscribed(String symbol) {
        return ticker.isSubscribed(RECORD, PentaCodec.INSTANCE.encode(symbol), symbol, 0);
    }

    // A task queues its follow-up before it returns, so an empty queue means the channel has no work left
    private int executeAll() {
        int count = 0;
        for (Runnable task; (task = executorQueue.poll()) != null; count++) {
            task.run();
        }
        return count;
    }

    private void subscribeInExecutor(String symbol) throws InterruptedException {
        subscription.addSymbols(symbol);
        executeOne(); // filter task
        executeOne(); // subscribe task
        assertSubAddOnly(symbol);
        assertNoTasks();
    }

    private static <T> T take(BlockingQueue<T> queue) throws InterruptedException {
        T item = queue.poll(WAIT_TIMEOUT, TimeUnit.MILLISECONDS);
        assertNotNull("nothing arrived in " + WAIT_TIMEOUT + " ms", item);
        return item;
    }

    private void assertNoTasks() {
        assertEquals("pending executor tasks", 0, executorQueue.size());
    }

    private void executeOne() throws InterruptedException {
        take(executorQueue).run();
    }

    private void assertDataGoesThrough(String symbol) throws InterruptedException {
        RecordBuffer buf = RecordBuffer.getInstance(RecordMode.DATA);
        RecordCursor cur = buf.add(RECORD, PentaCodec.INSTANCE.encode(symbol), symbol);
        TradeMapping m = RECORD.getMapping(TradeMapping.class);
        lastPrice += 1;
        m.setPrice(cur, lastPrice);
        distributor.process(buf);
        buf.release();

        Trade trade = take(incomingEventsQueue);
        assertEquals("symbol", symbol, trade.getEventSymbol());
        assertEquals("price", lastPrice, trade.getPrice(), 0.00001);
        assertEquals("no more event", 0, incomingEventsQueue.size());
    }

    private void assertSubAddRemove(String symbol) throws InterruptedException {
        assertEquals(symbol, take(addSubQueue));
        assertEquals(symbol, take(remSubQueue));
        assertNoSubAddRemove();
    }

    private void assertSubAddOnly(String... symbols) throws InterruptedException {
        assertEquals(new HashSet<>(Arrays.asList(symbols)), takeSymbols(addSubQueue, symbols.length));
        assertNoSubAddRemove();
    }

    private void assertSubRemoveOnly(String... symbols) throws InterruptedException {
        assertEquals(new HashSet<>(Arrays.asList(symbols)), takeSymbols(remSubQueue, symbols.length));
        assertNoSubAddRemove();
    }

    private static Set<String> takeSymbols(BlockingQueue<String> queue, int count) throws InterruptedException {
        Set<String> symbols = new HashSet<>();
        for (int i = 0; i < count; i++) {
            symbols.add(take(queue));
        }
        return symbols;
    }

    private void assertNoSubAddRemove() {
        assertEquals(0, addSubQueue.size());
        assertEquals(0, remSubQueue.size());
    }

    private static RecordSink symbolsTo(Queue<String> queue) {
        return new AbstractRecordSink() {
            @Override
            public void append(RecordCursor cursor) {
                queue.add(cursor.getDecodedSymbol());
            }
        };
    }

}
