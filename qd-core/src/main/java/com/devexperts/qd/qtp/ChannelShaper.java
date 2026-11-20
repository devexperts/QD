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
package com.devexperts.qd.qtp;

import com.devexperts.qd.QDCollector;
import com.devexperts.qd.QDContract;
import com.devexperts.qd.QDFilter;
import com.devexperts.qd.SubscriptionFilter;
import com.devexperts.qd.ng.RecordFilter;
import com.devexperts.util.SystemProperties;
import com.devexperts.util.TimePeriod;

import java.util.Objects;
import java.util.concurrent.Executor;

/**
 * This class represents configuration of a single data channel within {@link AgentAdapter}.
 * It includes contract, collector, keep rejected flag, subscription filter, data filter, relative weight,
 * aggregation period, and maximal subscription size.
 * Each channel may specify executor to be used for subscription processing (i.e. filtering) -
 * it is required when subscription filtering is a heavy operation (e.g. requires database access).
 *
 * <p> Channel may change its parameters except for contract, subscription executor, and keep reject flag,
 * to new values anytime.
 * The changes of data filter, weight, aggregation period or maximal subscription size are
 * immediately effective and do not require re-creation of agent (i.e. no interruption of data
 * stream happens).
 * The changes of collector or subscription filter require re-creation of agent which
 * result with brief data stream interruption. The re-creation of agent will happen
 * upon data or subscription message processing; it can be forced via invocation of
 * {@link AgentAdapter#updateChannel} method.
 */
public class ChannelShaper implements Cloneable {

    // This constant is linked with same one in DXFeedSubscription - AGGREGATION_PERIOD_MAX_VALUE.
    /** Maximum aggregation period in milliseconds (24 hours). */
    public static final long AGGREGATION_PERIOD_MAX_VALUE = 24L * 3600 * 1000;

    static final TimePeriod DEFAULT_AGGREGATION_PERIOD = TimePeriod.valueOf(
        SystemProperties.getProperty(ChannelShaper.class, "defaultAggregationPeriod", "0s"));
    static final TimePeriod MIN_AGGREGATION_PERIOD = TimePeriod.valueOf(
        SystemProperties.getProperty(ChannelShaper.class, "minAggregationPeriod", "0s"));
    static final TimePeriod MAX_AGGREGATION_PERIOD = TimePeriod.valueOf(
        SystemProperties.getProperty(ChannelShaper.class, "maxAggregationPeriod", null),
            TimePeriod.valueOf(AGGREGATION_PERIOD_MAX_VALUE));

    /**
     * Validates that the given aggregation period does not exceed the 24-hour maximum.
     * A {@code null} period is allowed (means "not specified").
     *
     * @param period the period to validate, or {@code null}
     * @throws IllegalArgumentException if the period exceeds {@link #AGGREGATION_PERIOD_MAX_VALUE}
     */
    public static void validateAggregationPeriod(TimePeriod period) {
        if (period != null && period.getTime() > AGGREGATION_PERIOD_MAX_VALUE)
            throw new IllegalArgumentException("Aggregation period is too large: " + period);
    }

    private final QDContract contract; // fixed on creation
    private final Executor subscriptionExecutor; // fixed on creation
    private final boolean keepRejected; // fixed on creation

    private volatile AgentChannel channel; // set only once after creation in "bind" method

    private volatile QDCollector collector;
    private volatile QDFilter subscriptionFilter = QDFilter.ANYTHING; // non-null
    private volatile RecordFilter dataFilter;
    private volatile int weight = 1;
    private volatile long aggregationPeriod;
    private volatile int maxSub; // 0 = no limit

    // null = unset; the connector-level bound applies during resolution
    private volatile TimePeriod defaultAggregationPeriod = null;
    private volatile TimePeriod minAggregationPeriod = MIN_AGGREGATION_PERIOD;
    private volatile TimePeriod maxAggregationPeriod = MAX_AGGREGATION_PERIOD;

    /**
     * Creates new channel shaper with specified contract and subscription executor.
     * This channel shaper does not keep subscription rejected by a filter.
     *
     * @param contract channel contract; may not be {@code null}
     * @param subscriptionExecutor subscription executor; may be {@code null}
     * @throws NullPointerException if {@code contract} is {@code null}
     */
    public ChannelShaper(QDContract contract, Executor subscriptionExecutor) {
        this(contract, subscriptionExecutor, false);
    }

    /**
     * Creates new channel shaper with specified contract, subscription executor,
     * and keep rejected flag.
     *
     * @param contract channel contract; may not be {@code null}
     * @param subscriptionExecutor subscription executor; may be {@code null}
     * @param keepRejected {@code true} when rejected subscription elements shall be kept for future changes of filter.
     * @throws NullPointerException if {@code contract} is {@code null}
     */
    public ChannelShaper(QDContract contract, Executor subscriptionExecutor, boolean keepRejected) {
        if (contract == null)
            throw new NullPointerException();
        this.contract = contract;
        this.subscriptionExecutor = subscriptionExecutor;
        this.keepRejected = keepRejected;
    }

    /**
     * Creates new channel shaper with specified parameters.
     * All initialization parameters except for collector may be {@code null}.
     *
     * @param subscriptionExecutor subscription executor; may be {@code null}
     * @param collector channel collector; may not be {@code null}
     * @param subscriptionFilter subscription filter; may be {@code null}
     * @param dataFilter data filter; may be {@code null}
     * @throws NullPointerException if {@code collector} is {@code null}
     * @deprecated Use {@link #ChannelShaper(QDContract, Executor)} and {@link #setCollector(QDCollector)},
     * {@link #setSubscriptionFilter(QDFilter)}, {@link #setDataFilter(RecordFilter)}
     */
    public ChannelShaper(Executor subscriptionExecutor, QDCollector collector,
        SubscriptionFilter subscriptionFilter, RecordFilter dataFilter)
    {
        this(collector.getContract(), subscriptionExecutor);
        setCollector(collector);
        setSubscriptionFilter(subscriptionFilter);
        setDataFilter(dataFilter);
    }

    /**
     * Creates a new channel shaper as an unbound copy of {@code source}. Every property declared
     * on {@code source} is transferred; the copy starts unbound (calling {@link #bind} on it
     * succeeds exactly once). Subsequent property additions to {@code ChannelShaper} extend this
     * constructor only — no migration-site sweep required.
     *
     * @param source the shaper to copy from; may not be {@code null}
     */
    public ChannelShaper(ChannelShaper source) {
        this(source.contract, source.subscriptionExecutor, source.keepRejected);
        this.collector = source.collector;
        this.subscriptionFilter = source.subscriptionFilter;
        this.dataFilter = source.dataFilter;
        this.weight = source.weight;
        this.aggregationPeriod = source.aggregationPeriod;
        this.maxSub = source.maxSub;
        this.defaultAggregationPeriod = source.defaultAggregationPeriod;
        this.minAggregationPeriod = source.minAggregationPeriod;
        this.maxAggregationPeriod = source.maxAggregationPeriod;
    }

    /**
     * Binds this channel to the specified agent adapter.
     * @param channel agent channel.
     */
    synchronized void bind(AgentChannel channel) {
        if (this.channel != null)
            throw new IllegalStateException("Already bound");
        if (channel == null)
            throw new NullPointerException();
        this.channel = channel;
    }

    /**
     * Closes this channel shaper and releases its resources (stops tracking dynamic filters).
     */
    public void close() {}

    @Override
    public ChannelShaper clone()  {
        try {
            ChannelShaper clone = (ChannelShaper) super.clone();
            if (clone.channel != null)
                throw new IllegalStateException("Cannot clone bound channel");
            return clone;
        } catch (CloneNotSupportedException e) {
            throw new AssertionError(e);
        }
    }

    /**
     * Returns contract of the channel.
     * <b>This property is fixed for a given channel.</b>
     *
     * @return channel contract
     */
    public QDContract getContract() {
        return contract;
    }

    /**
     * Returns {@code true} if there is an executor for subscription processing.
     * <b>This property is fixed for a given channel.</b>
     *
     * @return {@code true} if there is an executor for subscription processing.
     */
    public boolean hasSubscriptionExecutor() {
        return subscriptionExecutor != null;
    }

    /**
     * Returns executor for subscription processing used by the channel
     * or {@code null} if none specified.
     * <b>This property is fixed for a given channel.</b>
     *
     * @return subscription executor or {@code null}
     */
    public Executor getSubscriptionExecutor() {
        return subscriptionExecutor;
    }

    /**
     * Returns {@code true} when subscription rejected by this channel's filter is kept for
     * the case of future changes of subscription filter.
     * <b>This property is fixed for a given channel.</b>
     */
    public boolean isKeepRejected() {
        return keepRejected;
    }

    /**
     * Returns collector currently used by the channel.
     *
     * @return channel collector or {@code null}
     */
    public final QDCollector getCollector() {
        return collector;
    }

    /**
     * Sets collector for the channel. The contract of collector must match the contract of this channel.
     * The collector may be {@code null} in which case no agent will be created for the channel.
     * Change of collector will trigger re-creation of agent.
     *
     * @param collector channel collector; may be {@code null}
     */
    public void setCollector(QDCollector collector) {
        if (collector != null && collector.getContract() != contract)
            throw new IllegalArgumentException("Wrong contract");
        this.collector = collector;
        reconfigureIfNeeded();
    }

    /**
     * Returns subscription filter currently used by the channel.
     *
     * @return subscription filter currently used by the channel (non-null).
     */
    public final QDFilter getSubscriptionFilter() {
        return subscriptionFilter;
    }

    /**
     * Sets subscription filter for the channel.
     * The subscription filter may be {@code null} in which case all subscription will be accepted.
     * Change of subscription filter will trigger re-creation of agent.
     *
     * @param subscriptionFilter subscription filter; may be {@code null}
     * @deprecated Use {@link #setSubscriptionFilter(QDFilter)}
     *   that accepts non-null {@link QDFilter} instance which replaces legacy {@link SubscriptionFilter}.
     */
    public void setSubscriptionFilter(SubscriptionFilter subscriptionFilter) {
        setSubscriptionFilter(QDFilter.fromFilter(subscriptionFilter, collector == null ? null : collector.getScheme()));
    }

    /**
     * Sets subscription filter for the channel.
     * Use {@link QDFilter#ANYTHING} to accept any subscription.
     * Change of subscription filter will trigger re-creation of agent.
     *
     * @param subscriptionFilter subscription filter;
     *              may be {@code null} for backwards-compatibility (it is replaced with {@link QDFilter#ANYTHING})
     */
    public void setSubscriptionFilter(QDFilter subscriptionFilter) {
        if (subscriptionFilter == null)
            subscriptionFilter = QDFilter.ANYTHING;
        boolean updated = false;
        synchronized (this) {
            if (this.subscriptionFilter != subscriptionFilter) {
                this.subscriptionFilter = subscriptionFilter;
                updated = true;
            }
        }
        if (updated)
            reconfigureIfNeeded();
    }

    /**
     * Returns data filter currently used by the channel.
     *
     * @return data filter or {@code null}
     */
    public RecordFilter getDataFilter() {
        return dataFilter;
    }

    /**
     * Sets data filter for the channel.
     * The data filter may be {@code null} in which case all data will be accepted.
     * Change of data filter is immediate and will not trigger re-creation of agent.
     *
     * @param dataFilter data filter; may be {@code null}
     */
    public void setDataFilter(RecordFilter dataFilter) {
        this.dataFilter = dataFilter;
        reconfigureIfNeeded();
    }

    /**
     * Returns relative weight of this channel data within the adapter for shaping.
     *
     * @return relative weight of this channel data
     */
    public int getWeight() {
        return weight;
    }

    /**
     * Sets relative weight of this channel data within the adapter for shaping.
     * The weight must be between 1 and 100 inclusive.
     * Change of weight is immediate and will not trigger re-creation of agent.
     *
     * @param weight relative weight
     * @throws IllegalArgumentException if weight is less than 1 or greater than 100.
     */
    public void setWeight(int weight) {
        if (weight < 1 || weight > 100)
            throw new IllegalArgumentException("Weight is out of limits: " + weight);
        this.weight = weight;
        // no need to reconfigure on changing weight -- it is not part of configuration, but is used during
        // data retrieval only to compute quotas
    }

    /**
     * Returns aggregation period in milliseconds for this channel data.
     *
     * @return aggregation period in milliseconds
     */
    public long getAggregationPeriod() {
        return aggregationPeriod;
    }

    /**
     * Sets aggregation period for this channel data.
     * The aggregation period must be non-negative and must not exceed 24 hours.
     * Change of aggregation period is immediate and will not trigger re-creation of agent.
     *
     * @param aggregationPeriod in milliseconds
     * @throws IllegalArgumentException if aggregation period is negative or greater than 24 hours.
     */
    public void setAggregationPeriod(long aggregationPeriod) {
        if (aggregationPeriod < 0 || aggregationPeriod > AGGREGATION_PERIOD_MAX_VALUE)
            throw new IllegalArgumentException("Aggregation period is out of limits: " + aggregationPeriod);
        this.aggregationPeriod = aggregationPeriod;
        reconfigureIfNeeded();
    }

    /**
     * Returns the channel's own configured default aggregation period, or {@code null} if
     * unset (falls back to the connector-level default during resolution).
     */
    public TimePeriod getDefaultAggregationPeriod() {
        return defaultAggregationPeriod;
    }

    /**
     * Sets the channel's own default aggregation period. {@code null} clears the override.
     * Non-{@code null} values must not exceed 24 hours.
     */
    public void setDefaultAggregationPeriod(TimePeriod defaultAggregationPeriod) {
        validateAggregationPeriod(defaultAggregationPeriod);
        this.defaultAggregationPeriod = defaultAggregationPeriod;
        resolveAggregationPeriod();
    }

    /**
     * Returns the channel's own configured minimum aggregation period, or {@code null} if
     * unset (falls back to the connector-level minimum during resolution).
     */
    public TimePeriod getMinAggregationPeriod() {
        return minAggregationPeriod;
    }

    /**
     * Sets the channel's own minimum aggregation period. {@code null} clears the override.
     * Non-{@code null} values must not exceed 24 hours. {@code min > max} is accepted; the
     * resolution layer applies min-wins-over-max.
     */
    public void setMinAggregationPeriod(TimePeriod minAggregationPeriod) {
        Objects.requireNonNull(minAggregationPeriod, "minAggregationPeriod");
        validateAggregationPeriod(minAggregationPeriod);
        this.minAggregationPeriod = minAggregationPeriod;
        resolveAggregationPeriod();
    }

    /**
     * Returns the channel's own configured maximum aggregation period, or {@code null} if
     * unset (falls back to the connector-level maximum during resolution).
     */
    public TimePeriod getMaxAggregationPeriod() {
        return maxAggregationPeriod;
    }

    /**
     * Sets the channel's own maximum aggregation period. {@code null} clears the override.
     * Non-{@code null} values must not exceed 24 hours. {@code max < min} is accepted; the
     * resolution layer applies min-wins-over-max.
     */
    public void setMaxAggregationPeriod(TimePeriod maxAggregationPeriod) {
        Objects.requireNonNull(maxAggregationPeriod, "maxAggregationPeriod");
        validateAggregationPeriod(maxAggregationPeriod);
        this.maxAggregationPeriod = maxAggregationPeriod;
        resolveAggregationPeriod();
    }

    /**
     * Returns the maximal subscription size of this channel, or zero when it is not limited.
     */
    public int getMaxSub() {
        return maxSub;
    }

    /**
     * Sets the maximal subscription size of this channel in (record, symbol) pairs, the unit of the
     * agent's subscription size. Zero means no limit, and the change applies to subscription
     * received after it.
     *
     * <p>The limit is approximate. The channel checks it once per arriving subscription batch, and
     * subscription that a widening dynamic filter moves back from the rejected agent is not checked
     * at all, so the channel can exceed {@code maxSub} in both cases. Subscription the channel filter
     * rejects does not count against the limit, and removals are never rejected.
     *
     * <p>A batched {@code setSubscription} arrives as the additions ahead of the removals they
     * replace, so the channel holds the old and the new set at once and checks the limit on that
     * peak. A client keeping its subscription within half of {@code maxSub} stays under the limit,
     * while a client given the whole {@code maxSub} as its budget reaches the limit on its first
     * full resubscription.
     *
     * @throws IllegalArgumentException if {@code maxSub} is negative
     */
    public void setMaxSub(int maxSub) {
        if (maxSub < 0)
            throw new IllegalArgumentException("MaxSub is negative: " + maxSub);
        this.maxSub = maxSub;
        // no need to reconfigure -- the channel reads the limit from here once per subscription batch
    }

    private void reconfigureIfNeeded() {
        AgentChannel channel = this.channel; // atomic read
        if (channel != null)
            channel.reconfigureIfNeeded();
    }

    // delegates to the owner so the resolver can recompute effective periods against
    // connector-level bounds and refresh aggregationPeriodInfo; the resolver writes a new
    // aggregationPeriod via setAggregationPeriod, which in turn triggers reconfigureIfNeeded
    private void resolveAggregationPeriod() {
        AgentChannel channel = this.channel; // atomic read
        if (channel != null)
            channel.owner.synchronizeAggregationPeriods();
    }

    @Override
    public String toString() {
        return "Channel{contract=" + contract +
            ", filter=" + subscriptionFilter +
            ", ap=" + aggregationPeriod +
            "}";
    }
}
