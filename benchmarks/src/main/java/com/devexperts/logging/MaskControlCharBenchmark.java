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
package com.devexperts.logging;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;
import org.openjdk.jmh.infra.Blackhole;
import org.openjdk.jmh.runner.Runner;
import org.openjdk.jmh.runner.RunnerException;
import org.openjdk.jmh.runner.options.Options;
import org.openjdk.jmh.runner.options.OptionsBuilder;

import java.util.BitSet;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/*
# JMH version: 1.37
# VM version: JDK 21.0.10, OpenJDK 64-Bit Server VM, 21.0.10+7-LTS

Benchmark                            (length)  (lengthMask)  Mode  Cnt     Score     Error  Units
MaskControlCharBenchmark.baseline          30             0  avgt   15     1.675 ±   0.004  ns/op
MaskControlCharBenchmark.baseline          30             2  avgt   15     7.813 ±   0.451  ns/op
MaskControlCharBenchmark.baseline         100             0  avgt   15     1.676 ±   0.004  ns/op
MaskControlCharBenchmark.baseline         100             2  avgt   15     7.814 ±   0.451  ns/op
MaskControlCharBenchmark.baseline         200             0  avgt   15     1.676 ±   0.004  ns/op
MaskControlCharBenchmark.baseline         200             2  avgt   15     7.814 ±   0.451  ns/op

MaskControlCharBenchmark.maskBool          30             0  avgt   15    28.844 ±   1.693  ns/op
MaskControlCharBenchmark.maskBool          30             2  avgt   15    36.997 ±   0.275  ns/op
MaskControlCharBenchmark.maskBool         100             0  avgt   15    90.200 ±   0.163  ns/op
MaskControlCharBenchmark.maskBool         100             2  avgt   15    88.761 ±   0.133  ns/op
MaskControlCharBenchmark.maskBool         200             0  avgt   15   175.562 ±   0.903  ns/op
MaskControlCharBenchmark.maskBool         200             2  avgt   15   161.425 ±   0.092  ns/op

MaskControlCharBenchmark.maskChars         30             0  avgt   15    28.846 ±   1.697  ns/op
MaskControlCharBenchmark.maskChars         30             2  avgt   15    39.780 ±   0.748  ns/op
MaskControlCharBenchmark.maskChars        100             0  avgt   15    90.208 ±   0.154  ns/op
MaskControlCharBenchmark.maskChars        100             2  avgt   15    97.759 ±   0.553  ns/op
MaskControlCharBenchmark.maskChars        200             0  avgt   15   175.644 ±   0.287  ns/op
MaskControlCharBenchmark.maskChars        200             2  avgt   15   202.074 ±   0.232  ns/op

MaskControlCharBenchmark.maskInline        30             0  avgt   15    31.500 ±   0.232  ns/op
MaskControlCharBenchmark.maskInline        30             2  avgt   15    41.522 ±   0.115  ns/op
MaskControlCharBenchmark.maskInline       100             0  avgt   15   101.325 ±   2.803  ns/op
MaskControlCharBenchmark.maskInline       100             2  avgt   15   105.941 ±   0.543  ns/op
MaskControlCharBenchmark.maskInline       200             0  avgt   15   195.964 ±   3.524  ns/op
MaskControlCharBenchmark.maskInline       200             2  avgt   15   202.612 ±   5.070  ns/op

MaskControlCharBenchmark.maskSet           30             0  avgt   15    46.689 ±   1.190  ns/op
MaskControlCharBenchmark.maskSet           30             2  avgt   15    53.584 ±   0.098  ns/op
MaskControlCharBenchmark.maskSet          100             0  avgt   15   135.620 ±   3.753  ns/op
MaskControlCharBenchmark.maskSet          100             2  avgt   15   147.087 ±  10.308  ns/op
MaskControlCharBenchmark.maskSet          200             0  avgt   15   270.371 ±   1.965  ns/op
MaskControlCharBenchmark.maskSet          200             2  avgt   15   293.864 ±   1.030  ns/op

MaskControlCharBenchmark.maskRegex         30             0  avgt   15   149.225 ±   4.730  ns/op
MaskControlCharBenchmark.maskRegex         30             2  avgt   15   612.043 ±  12.427  ns/op
MaskControlCharBenchmark.maskRegex        100             0  avgt   15   897.445 ± 527.538  ns/op
MaskControlCharBenchmark.maskRegex        100             2  avgt   15  1472.819 ±  25.832  ns/op
MaskControlCharBenchmark.maskRegex        200             0  avgt   15  2099.052 ± 890.378  ns/op
MaskControlCharBenchmark.maskRegex        200             2  avgt   15  2727.094 ± 171.777  ns/op

 */
@BenchmarkMode(Mode.AverageTime)
@Warmup(iterations = 1, time = 5)
@Measurement(iterations = 3, time = 5)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@State(Scope.Benchmark)
public class MaskControlCharBenchmark {

    private static StringBuilder createTestMessage(int length, int controlCharCount) {
        String longString =
            "Simple Message Hello Simple Message Hello Simple Message Hello\nSimple Message Hello Simple Message \n" +
            "Simple Message Hello Simple Message Hello Simple Message Hello\nSimple Message Hello Simple Message \n";

        if (length > longString.length() || length < controlCharCount)
            throw new IllegalArgumentException();

        return new StringBuilder(longString.substring(0, length));
    }

    @Param({ "30", "100", "200" })
    private int length;

    @Param({ "0", "2" })
    private int lengthMask;

    private StringBuilder messageBuff;
    private int[] controlCharPositions;

    @Setup
    public void setup() {
        messageBuff = createTestMessage(length, lengthMask);
        controlCharPositions = new int[lengthMask];
        if (lengthMask != 0) {
            int step = length / lengthMask;
            for (int j = 0; j < lengthMask; j++) {
                controlCharPositions[j] = j * step;
            }
        }
    }

    private void restoreControlChars() {
        for (int i = 0, j = 0; i < controlCharPositions.length; i++, j++) {
            messageBuff.setCharAt(controlCharPositions[i], (char) (j % 8));
        }
    }

    @Benchmark
    public void baseline(Blackhole blackhole) {
        restoreControlChars();
        blackhole.consume(messageBuff);
    }

    @Benchmark
    public void maskChars(Blackhole blackhole) {
        restoreControlChars();
        maskChars(messageBuff, 0, length);
        blackhole.consume(messageBuff);
    }

    @Benchmark
    public void maskBool(Blackhole blackhole) {
        restoreControlChars();
        maskBool(messageBuff, 0, length);
        blackhole.consume(messageBuff);
    }

    @Benchmark
    public void maskSet(Blackhole blackhole) {
        restoreControlChars();
        maskSet(messageBuff, 0, length);
        blackhole.consume(messageBuff);
    }

    @Benchmark
    public void maskInline(Blackhole blackhole) {
        restoreControlChars();
        maskInline(messageBuff, 0, length);
        blackhole.consume(messageBuff);
    }

    @Benchmark
    public void maskRegex(Blackhole blackhole) {
        restoreControlChars(); // To adjust to baseline
        blackhole.consume(maskRegex(messageBuff.toString()));
    }

    public static void main(String[] args) throws RunnerException {
        Options opt = new OptionsBuilder()
            .include(MaskControlCharBenchmark.class.getSimpleName())
            .build();
        new Runner(opt).run();
    }

    // Implementations

    // Simpler 1 (in-place, no lookup)

    private static final char[] CONTROL_CHAR_LOOKUP = new char[0xA0];
    private static final boolean[] CONTROL_CHAR_BOOLEAN = new boolean[0xA0];
    private static final BitSet CONTROL_CHAR_BITSET = new BitSet(0xA0);
    private static final Pattern CONTROL_CHARS = Pattern.compile("([\\p{Cc}&&[^\\t\\n\\r]])");

    static {
        for (int i = 0; i < CONTROL_CHAR_BOOLEAN.length; i++) {
            char c = (char) i;
            if (c == '\t' || c == '\n' || c == '\r' || !Character.isISOControl(c))
                continue;
            CONTROL_CHAR_LOOKUP[i] = '?';
            CONTROL_CHAR_BOOLEAN[i] = true;
            CONTROL_CHAR_BITSET.set(i);
        }
    }

    // Default implementation
    static void maskChars(StringBuilder buff, int start, int end) {
        for (int i = start; i < end; i++) {
            char c = buff.charAt(i);
            char escaped = (c < CONTROL_CHAR_LOOKUP.length) ? CONTROL_CHAR_LOOKUP[c] : 0;
            if (escaped != 0)
                buff.setCharAt(i, escaped);
        }
    }

    static void maskBool(StringBuilder buff, int start, int end) {
        for (int i = start; i < end; i++) {
            char c = buff.charAt(i);
            if (c < CONTROL_CHAR_BOOLEAN.length && CONTROL_CHAR_BOOLEAN[c])
                buff.setCharAt(i, '?');
        }
    }

    static void maskSet(StringBuilder buff, int start, int end) {
        for (int i = start; i < end; i++) {
            char c = buff.charAt(i);
            if (CONTROL_CHAR_BITSET.get(c))
                buff.setCharAt(i, '?');
        }
    }

    public static void maskInline(StringBuilder buff, int start, int end) {
        for (int i = start; i < end; i++) {
            char c = buff.charAt(i);
            if (Character.isISOControl(c) && c != '\t' && c != '\n' && c != '\r') {
                buff.setCharAt(i, '?');
            }
        }
    }

    public static String maskRegex(String s) {
        return CONTROL_CHARS.matcher(s).replaceAll("?");
    }
}

