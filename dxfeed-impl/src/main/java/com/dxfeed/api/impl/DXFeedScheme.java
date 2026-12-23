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
package com.dxfeed.api.impl;

import com.devexperts.qd.DataRecord;
import com.devexperts.qd.kit.DefaultScheme;
import com.devexperts.qd.kit.PentaCodec;
import com.devexperts.services.ServiceProvider;
import com.devexperts.services.Services;

import java.lang.ref.WeakReference;
import java.util.HashMap;
import java.util.Map;
import javax.annotation.Nonnull;

/**
 * DataScheme for DXFeed API that is dynamically created using registered
 * {@link EventDelegateFactory} implementations.
 */
@ServiceProvider(order = 100)
public class DXFeedScheme extends DefaultScheme {

    private static final SchemeProperties DEFAULT_PROPERTIES =
        new SchemeProperties(System.getProperties());

    private static final Iterable<? extends EventDelegateFactory> EVENT_DELEGATE_FACTORIES =
        Services.createServices(EventDelegateFactory.class, null);

    private static final DXFeedScheme INSTANCE =
        new DXFeedScheme(EVENT_DELEGATE_FACTORIES, DEFAULT_PROPERTIES);

    // Store schemes as weak references to be garbage-collected if not used
    private static final Map<SchemeProperties, WeakReference<DXFeedScheme>> SCHEMES = new HashMap<>();

    public static DXFeedScheme getInstance() {
        return INSTANCE;
    }

    static DXFeedScheme withProperties(@Nonnull SchemeProperties schemeProperties) {
        if (schemeProperties.equals(DEFAULT_PROPERTIES))
            return INSTANCE;

        DXFeedScheme scheme = findScheme(schemeProperties);
        if (scheme != null)
            return scheme;

        scheme = new DXFeedScheme(EVENT_DELEGATE_FACTORIES, schemeProperties);
        return storeScheme(schemeProperties, scheme);
    }

    private static DXFeedScheme findScheme(SchemeProperties schemeProperties) {
        synchronized (SCHEMES) {
            WeakReference<DXFeedScheme> ref = SCHEMES.get(schemeProperties);
            return ref == null ? null : ref.get();
        }
    }

    private static DXFeedScheme storeScheme(SchemeProperties schemeProperties, DXFeedScheme scheme) {
        synchronized (SCHEMES) {
            DXFeedScheme existing = findScheme(schemeProperties);
            if (existing != null)
                return existing;
            SCHEMES.values().removeIf(ref -> ref.get() == null);
            SCHEMES.put(schemeProperties, new WeakReference<>(scheme));
            return scheme;
        }
    }

    protected DXFeedScheme(Iterable<? extends EventDelegateFactory> eventDelegateFactories,
        @Nonnull SchemeProperties schemeProperties)
    {
        super(new PentaCodec(), createRecords(eventDelegateFactories, schemeProperties));
    }

    private static DataRecord[] createRecords(Iterable<? extends EventDelegateFactory> eventDelegateFactories,
        @Nonnull SchemeProperties schemeProperties)
    {
        SchemeBuilder builder = new SchemeBuilder(schemeProperties);
        for (EventDelegateFactory factory : eventDelegateFactories)
            factory.buildScheme(builder);
        return builder.buildRecords();
    }
}
