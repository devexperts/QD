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
package com.devexperts.rmi.test;

import com.devexperts.io.Marshalled;
import com.devexperts.io.SerialClassContext;
import com.devexperts.rmi.RMIEndpoint;
import com.devexperts.rmi.RMIException;
import com.devexperts.rmi.RMIExceptionType;
import com.devexperts.rmi.RMIOperation;
import com.devexperts.rmi.RMIRequest;
import com.devexperts.rmi.task.RMIServiceImplementation;
import com.devexperts.test.isolated.Isolated;
import com.devexperts.test.isolated.IsolatedRunner;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.Serializable;
import java.util.Collections;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

@RunWith(IsolatedRunner.class)
@Isolated({"com.devexperts", "com.dxfeed"})
public class RMISafeDeserializationTest {
    private static final String SUBJECT = "subject";
    private static final String PARAMETER = "parameter";

    private static final RMIOperation<String> OPERATION =
        RMIOperation.valueOf(TestService.class, String.class, "process", Probe.class);
    private static final RMIOperation<String> MISSING_OPERATION =
        RMIOperation.valueOf(TestService.class, String.class, "missing", Probe.class);

    // Use single map to collect reads from all object instances
    private static final Map<String, AtomicInteger> READS = new ConcurrentHashMap<>();

    private RMIEndpoint server;
    private RMIEndpoint client;
    private String oldValue;

    @Before
    public void setUp() {
        oldValue = setSystemProperty(Marshalled.class.getName() + ".forceDeserializeForLogging", "false");

        READS.clear();
        server = RMIEndpoint.newBuilder().withName("server").build();
        client = RMIEndpoint.newBuilder().withName("client").build();
        client.getClient().setRequestRunningTimeout(20_000);
    }

    @After
    public void tearDown() {
        if (client != null)
            client.close();
        if (server != null)
            server.close();

        setSystemProperty(Marshalled.class.getName() + ".forceDeserializeForLogging", oldValue);
    }

    private String setSystemProperty(String prop, String value) {
        return value != null ? System.setProperty(prop, value) : System.clearProperty(prop);
    }

    @Test
    public void testValidOperation() {
        connect(null);
        RMIException e = call(OPERATION, new Probe(SUBJECT, null), new Probe(PARAMETER, null));

        assertNull(e);
        assertEquals("subject reads", 1, reads(SUBJECT));
        assertEquals("parameter reads", 1, reads(PARAMETER));
    }

    @Test
    public void testMissingOperation() {
        connect(null);
        RMIException e = call(MISSING_OPERATION, new Probe(SUBJECT, null), new Probe(PARAMETER, null));

        assertNotNull(e);
        assertEquals(RMIExceptionType.OPERATION_NOT_PROVIDED, e.getType());
        assertEquals("subject reads", 0, reads(SUBJECT));
        assertEquals("parameter reads", 0, reads(PARAMETER));
    }

    @Test
    public void testMissingOperationBadSubject() {
        connect(null);
        RMIException e = call(MISSING_OPERATION, new Probe(SUBJECT, new IOException()), new Probe(PARAMETER, null));

        assertNotNull(e);
        assertEquals(RMIExceptionType.OPERATION_NOT_PROVIDED, e.getType());
        assertEquals("subject reads", 0, reads(SUBJECT));
        assertEquals("parameter reads", 0, reads(PARAMETER));
    }

    @Test
    public void testBlacklistedSubject() {
        connect(SerialClassContext.createSerialClassContext(null, null, Collections.singleton(Probe.class.getName())));
        RMIException e = call(OPERATION, new Probe(SUBJECT, null), null);

        assertNotNull(e);
        assertEquals(RMIExceptionType.SUBJECT_UNMARSHALLING_ERROR, e.getType());
        assertEquals("subject reads", 0, reads(SUBJECT));
        assertEquals("parameter reads", 0, reads(PARAMETER));
    }

    @Test
    public void testBasSubject() {
        connect(null);
        RMIException e = call(OPERATION, new Probe(SUBJECT, new IOException()), new Probe(PARAMETER, null));

        assertNotNull(e);
        assertEquals(RMIExceptionType.SUBJECT_UNMARSHALLING_ERROR, e.getType());
        assertEquals("subject reads", 1, reads(SUBJECT));
        assertEquals("parameter reads", 0, reads(PARAMETER));
    }

    @Test
    public void testBadSubjectRuntimeException() {
        connect(null);
        RMIException e = call(OPERATION, new Probe(SUBJECT, new RuntimeException()), new Probe(PARAMETER, null));

        assertNotNull(e);
        assertEquals(RMIExceptionType.SUBJECT_UNMARSHALLING_ERROR, e.getType());
        assertEquals("subject reads", 1, reads(SUBJECT));
        assertEquals("parameter reads", 0, reads(PARAMETER));
    }

    @Test
    public void testBlacklistedParameter() {
        connect(SerialClassContext.createSerialClassContext(null, null, Collections.singleton(Probe.class.getName())));
        RMIException e = call(OPERATION, Marshalled.NULL, new Probe(PARAMETER, null));

        assertNotNull(e);
        assertEquals(RMIExceptionType.PARAMETERS_UNMARSHALLING_ERROR, e.getType());
        assertEquals("parameter reads", 0, reads(PARAMETER));
    }

    @Test
    public void testBadParameters() {
        connect(SerialClassContext.getDefaultSerialContext(Probe.class.getClassLoader()));
        RMIException e = call(OPERATION, Marshalled.NULL, new Probe(PARAMETER, new IOException()));

        assertNotNull(e);
        assertEquals(RMIExceptionType.PARAMETERS_UNMARSHALLING_ERROR, e.getType());
        assertEquals("parameter reads", 1, reads(PARAMETER));
    }

    @Test
    public void testBadParametersRuntimeException() {
        connect(null);
        RMIException e = call(OPERATION, Marshalled.NULL, new Probe(PARAMETER, new RuntimeException()));

        assertNotNull(e);
        assertEquals(RMIExceptionType.PARAMETERS_UNMARSHALLING_ERROR, e.getType());
        assertEquals("parameter reads", 1, reads(PARAMETER));
    }

    private void connect(SerialClassContext serialContext) {
        RMIServiceImplementation<TestService> service =
            new RMIServiceImplementation<>(new TestServiceImpl(), TestService.class);
        if (serialContext == null) {
            // Use class's ClassLoader to avoid IsolatedClassLoader problems
            serialContext = SerialClassContext.getDefaultSerialContext(getClass().getClassLoader());
        }
        service.setSerialClassContext(serialContext);
        server.setSerialClassContext(serialContext);
        server.getServer().export(service);
        NTU.connectPair(server, client);
    }

    private RMIException call(RMIOperation<String> operation, Object subject, Probe parameter) {
        RMIRequest<String> request = client.getClient().getPort(subject).createRequest(operation, parameter);
        request.send();
        try {
            request.getBlocking();
            return null;
        } catch (RMIException e) {
            return e;
        }
    }

    private static int reads(String role) {
        AtomicInteger count = READS.get(role);
        return (count == null) ? 0 : count.get();
    }

    public interface TestService {
        String process(Probe parameter) throws RMIException;
    }

    public static class TestServiceImpl implements TestService {
        @Override
        public String process(Probe parameter) {
            return "processed";
        }
    }

    public static class Probe implements Serializable {
        private static final long serialVersionUID = 0L;

        private final String role;
        private final Exception e;

        Probe(String role, Exception e) {
            this.role = role;
            this.e = e;
        }

        private void readObject(ObjectInputStream in) throws Exception {
            in.defaultReadObject();
            READS.computeIfAbsent(role, r -> new AtomicInteger()).incrementAndGet();
            if (e != null)
                throw e;
        }

        @Override
        public String toString() {
            return "Probe{" + role + ", " + e + "}";
        }
    }
}
