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
package com.devexperts.qd.tools.test;

import com.devexperts.logging.Logging;
import com.devexperts.qd.tools.Tools;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class InstrumentsValidateTest {
    // Venues and the holiday list are taken from the shipped schedule defaults
    private static final String VALID = "XNYS(hd=US;20251226=r09301300)";
    private static final String INVALID_DATE = "XNYS(20250132=r09301300)"; // warning
    private static final String UNKNOWN_VENUE = "NOSUCHVENUE()"; // critical error
    private static final String[] CRITICAL =
        {UNKNOWN_VENUE, "trading from 9:30 to 16:00", "X(tz=GMT;de=2015;0=00152330)"};

    @Rule
    public final TemporaryFolder temporaryFolder = new TemporaryFolder();

    private File inFile;
    private File outFile;
    private File scriptFile;

    @Before
    public void setUp() {
        inFile = new File(temporaryFolder.getRoot(), "in.ipf");
        outFile = new File(temporaryFolder.getRoot(), "out.ipf");
        scriptFile = new File(temporaryFolder.getRoot(), "instruments.script");
    }

    @Test
    public void testValidTradingHours() throws IOException {
        writeInput(VALID, "OPRA()", "OPRA();" + VALID, "");
        assertTrue(write("--validate", "strict"));
        assertTrue(outFile.exists());
    }

    @Test
    public void testMalformedSeparatorIsLogicalProblem() throws IOException {
        String[] malformed = {"OPRA()" + VALID, "OPRA();;" + VALID, "OPRA() " + VALID, "OPRA();", ";OPRA()",
            VALID + ")"};
        for (String hours : malformed) {
            writeInput(hours);
            assertFalse(hours, write("--validate", "strict"));
            assertFalse(hours, outFile.exists());
            assertTrue(hours, write());
            assertTrue(hours, outFile.delete());
        }
    }

    @Test
    public void testLenientWritesNoncriticalProblems() throws IOException {
        writeInput(VALID, INVALID_DATE, "OPRA();" + INVALID_DATE);
        assertTrue(write());
        assertTrue(outFile.exists());
    }

    @Test
    public void testDoubleProblemsAreLogged() throws IOException {
        String hours = "XNYS(XX=1;20250132=r09301300)";
        writeInput(hours);
        File logFile = new File(temporaryFolder.getRoot(), "instruments.log");
        Logging.configureLogFile(logFile.getPath());
        try {
            assertTrue(write());
        } finally {
            Logging.configureLogFile(System.getProperty("log.file"));
        }
        String log = new String(Files.readAllBytes(logFile.toPath()), StandardCharsets.UTF_8);
        assertTrue(log, log.contains("Unknown key XX in " + hours + "; Invalid day format: 20250132 in " + hours));
    }

    @Test
    public void testStrictRefusesNoncriticalProblem() throws IOException {
        writeInput(VALID, INVALID_DATE);
        assertFalse(write("--validate", "strict"));
        assertFalse(outFile.exists());
    }

    @Test
    public void testLenientRefusesCriticalError() throws IOException {
        for (String hours : CRITICAL) {
            writeInput(VALID, hours);
            assertFalse(hours, write());
            assertFalse(hours, outFile.exists());
        }
    }

    @Test
    public void testReportWritesCriticalError() throws IOException {
        writeInput(CRITICAL);
        assertTrue(write("--validate", "report"));
        assertTrue(outFile.exists());
    }

    @Test
    public void testNoneWritesCriticalError() throws IOException {
        writeInput(CRITICAL);
        assertTrue(write("--validate", "none"));
        assertTrue(outFile.exists());
    }

    @Test
    public void testUnknownModeFails() throws IOException {
        writeInput(VALID);
        assertFalse(write("--validate", "bogus"));
        assertFalse(outFile.exists());
    }

    @Test
    public void testRefusedWriteKeepsExistingFile() throws IOException {
        writeFile(outFile, "previous");
        writeInput(UNKNOWN_VENUE);
        assertFalse(write());
        assertEquals(Collections.singletonList("previous"), Files.readAllLines(outFile.toPath()));
    }

    @Test
    public void testScriptWriteValidates() throws IOException {
        writeInput(UNKNOWN_VENUE);
        writeFile(scriptFile, "read " + inFile, "write " + outFile);
        assertFalse(Tools.invoke("instruments", "-i", scriptFile.toString()));
        assertFalse(outFile.exists());
    }

    private boolean write(String... options) {
        List<String> args = new ArrayList<>(
            Arrays.asList("instruments", "-r", inFile.toString(), "-w", outFile.toString()));
        args.addAll(Arrays.asList(options));
        return Tools.invoke(args.toArray(new String[0]));
    }

    private void writeInput(String... tradingHours) throws IOException {
        String[] lines = new String[tradingHours.length + 2];
        lines[0] = "#STOCK::=TYPE,SYMBOL,TRADING_HOURS";
        for (int i = 0; i < tradingHours.length; i++) {
            lines[i + 1] = "STOCK,S" + i + "," + tradingHours[i];
        }
        lines[lines.length - 1] = "##COMPLETE";
        writeFile(inFile, lines);
    }

    private static void writeFile(File file, String... lines) throws IOException {
        try (PrintWriter out = new PrintWriter(file)) {
            for (String line : lines) {
                out.println(line);
            }
        }
    }
}
