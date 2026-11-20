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
import com.devexperts.qd.QDContract;
import com.devexperts.qd.QDFilter;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertTrue;

/**
 * Accepts what the delegate accepts. The server tells the client the stable filter of its channels, and the client
 * sends no subscription outside it; this filter keeps the default stable filter ANYTHING, so the client sends every
 * symbol and the filter of the channel decides.
 */
class ChannelOnlyFilter extends QDFilter {
    private final QDFilter delegate;
    private final boolean fast;
    private final CountDownLatch latch = new CountDownLatch(1);

    ChannelOnlyFilter(QDFilter delegate, boolean fast) {
        super(delegate.getScheme());
        this.delegate = delegate;
        this.fast = fast;
    }

    @Override
    public boolean accept(QDContract contract, DataRecord record, int cipher, String symbol) {
        latch.countDown();
        return delegate.accept(contract, record, cipher, symbol);
    }

    @Override
    public boolean isFast() {
        return fast;
    }

    @Override
    public String getDefaultName() {
        return delegate.toString();
    }

    void awaitFirstAccept(long timeout) throws InterruptedException {
        assertTrue("filter was not consulted in " + timeout + " ms", latch.await(timeout, TimeUnit.MILLISECONDS));
    }
}
