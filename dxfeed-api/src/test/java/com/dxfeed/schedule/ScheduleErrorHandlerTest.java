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
package com.dxfeed.schedule;

import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

public class ScheduleErrorHandlerTest {

    @Test
    public void testValidDefinitionReportsNothing() {
        assertEquals(Collections.emptyList(), report("(tz=GMT;hd=US;sd=US;sds=ec0300;0=r09301600;ds.20250102=closed)"));
    }

    @Test
    public void testEachErrorIsReportedOnce() {
        String[] defs = {
            "(tz=GMT;0=;=r09001500)", // empty key
            "(tz=GMT;0=;X X=r09001500)", // whitespace in key
            "(tz=GMT;0=;Z=r09001500)", // one-symbol key
            "(tz=GMT;0=;XX=r09001500)", // unknown key
            "(tz=GMT;0=;XX)", // property without '='
            "(tz=GMT;0=;20250132=r09001500)", // invalid day of month
            "(tz=GMT;0=;20251301=r09001500)", // invalid month
            "(tz=GMT;0=;ds.20250931=closed)", // invalid day of month in ds.
            "(tz=GMT;0=;ds.20251301=closed)", // invalid month in ds.
            "(tz=GMT;0=;ds.US=closed)", // unknown day reference
            "(tz=GMT;hd=20250229;0=)", // invalid day in day list
            "(tz=GMT;sd=20191224;sds=xx0330;0=)", // unknown sds strategy
            "(tz=GMT;hd=20191224;hds=xx1;0=)", // unknown hds strategy
            "(tz=GMT;0=;ds.20250102=closed,xx)", // unknown day strategy part
            "(tz=GMT;0=r09001700;ds.20250102=ec:0100,closed)", // early close overridden by closed
            "(tz=GMT;0=r09001700;ds.20250102=closed,normal)", // closed overridden by normal
            "(tz=GMT;0=r09001700;ds.20250102=closed,def:r10001500)", // closed overridden by def
            "(tz=GMT;0=r09001700;ds.20250102=closed,ec:0100)", // closed overridden by early close
            "(tz=GMT;0=r09002400)", // deprecated time spec 2400
            "(tz=GMT;sd=20250102;sds=ec0200;0=r09001000)", // session too short for early close
        };
        for (String def : defs) {
            assertEquals(def, 1, report(def).size());
        }
    }

    @Test
    public void testDoubleErrorsAreReportedInOrder() {
        String def = "(tz=GMT;0=;XX=r09001500;20250132=r09001500)";
        assertEquals(Arrays.asList("Unknown key XX in " + def, "Invalid day format: 20250132 in " + def), report(def));
    }

    @Test
    public void testEmptyNameInDefaults() throws IOException {
        for (String line : new String[] {"hd.=20250101", "sd.=20250101", "xd.=20250101", "tv.=tz=GMT;0="}) {
            assertEquals(Collections.singletonList("Empty name in " + line),
                Schedule.verifyDefaults(line.getBytes(StandardCharsets.UTF_8)));
        }
    }

    @Test
    public void testCriticalErrorThrowsWithoutReport() {
        String def = "(tz=GMT;de=2015;0=00152330)";
        List<String> messages = new ArrayList<>();
        assertThrows(IllegalArgumentException.class, () -> Schedule.verifySchedule(def, messages::add));
        assertEquals(Collections.emptyList(), messages);
    }

    // Collects what lenient parsing reports; verification must still complete
    private static List<String> report(String def) {
        List<String> messages = new ArrayList<>();
        Schedule.verifySchedule(def, messages::add);
        return messages;
    }
}
