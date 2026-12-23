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

import com.devexperts.qd.DataScheme;
import com.devexperts.qd.SerialFieldType;
import com.devexperts.rmi.RMIEndpoint;
import com.devexperts.rmi.impl.RMIEndpointImpl;
import com.dxfeed.api.DXEndpoint;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * Tests system properties for scheme customization and scheme instance reuse for DXEndpoint and RMIEndpoint.
 */
public class DXEndpointSchemeTest {

    private String originWide;

    @Before
    public void setUp() {
        // Captures the default scheme before the system property changes it
        DXFeedScheme.getInstance();
        originWide = setSystemProperty(SchemeProperties.DXSCHEME_WIDE_PROPERTY, "false");
    }

    @After
    public void tearDown() {
        setSystemProperty(SchemeProperties.DXSCHEME_WIDE_PROPERTY, originWide);
    }

    @Test
    public void testSharedScheme() {
        try (DXEndpoint endpoint1 = createTestEndpoint();
            DXEndpoint endpoint2 = createTestEndpoint())
        {
            assertNotSame(DXFeedScheme.getInstance(), getScheme(endpoint1));
            assertSame(getScheme(endpoint1), getScheme(endpoint2));
        }
    }

    @Test
    public void testPropertyPrecedence() {
        try (DXEndpoint endpoint = DXEndpoint.newBuilder()
            .withRole(DXEndpoint.Role.STREAM_FEED)
            .withProperty(SchemeProperties.DXSCHEME_WIDE_PROPERTY, "true")
            .build())
        {
            assertTrue(isWide(getScheme(endpoint)));
        }
    }

    @Test
    public void testPropertySupport() {
        String subscribeProperty = "dxfeed.qd.subscribe.Quote";
        assertTrue(DXEndpoint.newBuilder().withRole(DXEndpoint.Role.FEED).supportsProperty(subscribeProperty));
        assertTrue(RMIEndpoint.newBuilder().withRole(DXEndpoint.Role.FEED).supportsProperty(subscribeProperty));

        assertFalse(DXEndpoint.newBuilder().withRole(DXEndpoint.Role.PUBLISHER).supportsProperty(subscribeProperty));
        assertFalse(RMIEndpoint.newBuilder().withRole(DXEndpoint.Role.PUBLISHER).supportsProperty(subscribeProperty));
    }

    @Test
    public void testEndpointSystemPropertiesScheme() {
        try (DXEndpoint feed = DXEndpoint.newBuilder().withRole(DXEndpoint.Role.FEED).build()) {
            DataScheme scheme = getScheme(feed);
            assertFalse(isWide(scheme));

            for (DXEndpoint.Role role : DXEndpoint.Role.values()) {
                try (DXEndpoint endpoint = DXEndpoint.newBuilder().withRole(role).build()) {
                    assertFalse(role.toString(), isWide(getScheme(endpoint)));
                    assertSame(role.toString(), scheme, getScheme(endpoint));
                }
            }
        }
    }

    @Test
    public void testRmiEndpointSystemPropertiesScheme() {
        try (DXEndpoint feed = DXEndpoint.newBuilder().withRole(DXEndpoint.Role.FEED).build()) {
            DataScheme scheme = getScheme(feed);
            assertFalse(isWide(scheme));

            try (RMIEndpoint rmi = RMIEndpoint.newBuilder().build()) {
                assertSame(scheme, getScheme(rmi));
            }

            for (DXEndpoint.Role role : new DXEndpoint.Role[] { DXEndpoint.Role.FEED, DXEndpoint.Role.PUBLISHER }) {
                try (RMIEndpoint rmi = RMIEndpoint.newBuilder().withRole(role).build()) {
                    assertSame(role.toString(), scheme, getScheme(rmi));
                }
            }
        }
    }

    private static DXEndpoint createTestEndpoint() {
        return DXEndpoint.newBuilder()
            .withRole(DXEndpoint.Role.STREAM_FEED)
            .withProperty(DXEndpoint.DXSCHEME_ENABLED_PROPERTY_PREFIX + "Sequence", "*")
            .build();
    }

    private static boolean isWide(DataScheme scheme) {
        return scheme.findRecordByName("Quote").findFieldByName("Bid.Price").getSerialType()
            .hasSameRepresentationAs(SerialFieldType.WIDE_DECIMAL);
    }

    private static DataScheme getScheme(DXEndpoint endpoint) {
        return ((DXEndpointImpl) endpoint).getQDEndpoint().getScheme();
    }

    private static DataScheme getScheme(RMIEndpoint endpoint) {
        return ((RMIEndpointImpl) endpoint).getQdEndpoint().getScheme();
    }

    private static String setSystemProperty(String prop, String value) {
        return value != null ? System.setProperty(prop, value) : System.clearProperty(prop);
    }
}
