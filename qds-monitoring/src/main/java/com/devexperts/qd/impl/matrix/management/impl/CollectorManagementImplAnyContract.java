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
package com.devexperts.qd.impl.matrix.management.impl;

import com.devexperts.management.Management;
import com.devexperts.qd.DataScheme;
import com.devexperts.qd.QDContract;
import com.devexperts.qd.impl.matrix.Collector;
import com.devexperts.util.JMXNameBuilder;

import java.lang.ref.WeakReference;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;

public class CollectorManagementImplAnyContract extends CollectorManagementImplBase {

    private static final Map<DataScheme, String> SCHEMES = new WeakHashMap<>();
    private static final Map<String, Integer> NAME_INDEXES = new HashMap<>();
    private static final Map<String, WeakReference<CollectorManagementImplAnyContract>> INSTANCES = new HashMap<>();

    public static synchronized CollectorManagementImplAnyContract getInstance(DataScheme scheme) {
        String name = getBeanName(scheme);
        WeakReference<CollectorManagementImplAnyContract> ref = INSTANCES.get(name);
        CollectorManagementImplAnyContract management = (ref != null) ? ref.get() : null;
        if (management != null)
            return management;

        // Clean up all GC-ed references
        INSTANCES.values().removeIf(r -> r.get() == null);
        management = new CollectorManagementImplAnyContract(scheme, name);
        INSTANCES.put(name, new WeakReference<>(management));
        return management;
    }

    /**
     * Returns JMX name that is used for collector management.
     */
    public static String getBeanName(DataScheme scheme) {
        JMXNameBuilder builder = new JMXNameBuilder("com.devexperts.qd.impl.matrix");
        builder.append("scheme", getSchemeName(scheme));
        builder.append("c", "Any");
        return builder.toString();
    }

    private static final String[] NAME_SUFFIXES = { "DataScheme", "Scheme", "Schema"};

    /**
     * Returns simple scheme name for use in JMX.
     */
    public static synchronized String getSchemeName(DataScheme scheme) {
        String name = SCHEMES.get(scheme);
        if (name != null)
            return name;

        name = scheme.getClass().getSimpleName();
        for (String suffix : NAME_SUFFIXES) {
            if (name.length() > suffix.length() && name.endsWith(suffix)) {
                name = name.substring(0, name.length() - suffix.length());
                break;
            }
        }

        // Build unique name (add index if already used)
        Integer index = NAME_INDEXES.get(name);
        NAME_INDEXES.put(name, (index == null) ? 0 : index + 1);
        String uniqueName = (index == null) ? name : name + "-" + index;
        SCHEMES.put(scheme, uniqueName);
        return uniqueName;
    }

    // ------------------------ INSTANCE ------------------------

    private final List<CollectorManagementImplOneContract> impls = new CopyOnWriteArrayList<>();
    Management.Registration registration;

    public CollectorManagementImplAnyContract(DataScheme scheme, String name) {
        super(scheme, null, "", name);
    }

    public synchronized void addImpl(CollectorManagementImplOneContract o) {
        impls.add(o);
        if (registration == null)
            registration = Management.registerMBean(this, CollectorMXBean.class, getBeanName(scheme));
    }

    public synchronized void removeImpl(CollectorManagementImplOneContract o) {
        impls.remove(o);
        if (impls.isEmpty() && registration != null) {
            registration.unregister();
            registration = null;
        }
    }

    @Override
    public QDContract getContract() {
        throw new UnsupportedOperationException();
    }

    public void resetToDefaults() {
        for (CollectorManagementImplOneContract impl : impls)
            impl.resetToDefaults();
    }

    @Override
    public int getSubscriptionBucket() {
        throw new UnsupportedOperationException();
    }

    public void setSubscriptionBucket(int bucket) {
        throw new UnsupportedOperationException();
    }

    @Override
    public int getDistributionBucket() {
        throw new UnsupportedOperationException();
    }

    public void setDistributionBucket(int bucket) {
        throw new UnsupportedOperationException();
    }

    @Override
    public int getInterleave() {
        throw new UnsupportedOperationException();
    }

    public void setInterleave(int interleave) {
        throw new UnsupportedOperationException();
    }

    @Override
    public int getAgentBufferSizeDefault() {
        throw new UnsupportedOperationException();
    }

    public void setAgentBufferSizeDefault(int size) {
        throw new UnsupportedOperationException();
    }

    @Override
    public int getMaxDistributionSpins() {
        throw new UnsupportedOperationException();
    }

    public void setMaxDistributionSpins(int spins) {
        throw new UnsupportedOperationException();
    }

    public String getBufferOverflowLogInterval() {
        throw new UnsupportedOperationException();
    }

    public void setBufferOverflowLogInterval(String bufferOverflowLogInterval) {
        throw new UnsupportedOperationException();
    }

    public String getLockWaitLogInterval() {
        throw new UnsupportedOperationException();
    }

    public void setLockWaitLogInterval(String lockWaitLogIntervalSecs) {
        throw new UnsupportedOperationException();
    }

    public String getUseLockPriority() {
        throw new UnsupportedOperationException();
    }

    public void setUseLockPriority(String string) {
        throw new UnsupportedOperationException();
    }

    public String getUseLockCounters() {
        throw new UnsupportedOperationException();
    }

    public void setUseLockCounters(String string) {
        throw new UnsupportedOperationException();
    }

    public String getStickySubscriptionLogInterval() {
        throw new UnsupportedOperationException();
    }

    public void setStickySubscriptionLogInterval(String interval) {
        throw new UnsupportedOperationException();
    }

    @Override
    public long getStickyScheduleMinDelay() {
        throw new UnsupportedOperationException();
    }

    @Override
    public void setStickyScheduleMinDelay(long delay) {
        throw new UnsupportedOperationException();
    }

    @Override
    protected List<Collector> getCollectors() {
        return impls.stream()
            .flatMap(contract -> contract.getCollectors().stream())
            .collect(Collectors.toList());
    }

    public String getFatalError() {
        return impls.stream()
            .map(CollectorManagementImplOneContract::getFatalError)
            .filter(str -> !str.isEmpty())
            .collect(Collectors.joining("\r\n\r\n"));
    }
}


