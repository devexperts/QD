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
package com.devexperts.io;

import com.devexperts.util.ArrayUtil;

import java.io.IOException;

/**
 * An implementation of {@link BufferedInput} for fixed-length inputs using single byte array buffer.
 *
 * <p>This class does not support incrementally supplying data on demand when the limit is reached;
 * {@link #readData()} method always returns -1.
 */
public class ByteArrayInput extends BufferedInput {
    private static final int MIN_CAPACITY = 1024;

    /**
     * @throws UnsupportedOperationException always
     * @deprecated This method always throws UnsupportedOperationException, will be removed
     */
    @Deprecated
    protected final int readData(int length) throws IOException {
        throw new UnsupportedOperationException();
    }

    /**
     * This class does not support incrementally supplying data on demand when the limit is reached.
     * This method always returns -1.
     *
     * @return <code>-1</code> to show that no more data will be provided
     * @throws IOException if an I/O error occurs
     */
    @Override
    protected final int readData() throws IOException {
        checkEOB(); // throws exception if not all data was read
        return -1;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void checkEncapsulatedLength(long length, long min, long max) throws IOException {
        if (length < min || length > max || length > limit - position)
            throw new IOException("Illegal length: " + length);
    }

    /**
     * Creates a new byte array input without pre-allocated buffer.
     */
    public ByteArrayInput() {
    }

    /**
     * Creates a new byte array input with specified buffer as its input.
     *
     * @param buf the input buffer
     */
    public ByteArrayInput(byte[] buf) {
        setBuffer(buf);
    }

    /**
     * Creates a new byte array input with specified buffer and range as its input.
     * The position is set to <code>offset</code>, the limit is set to <code>offset+length</code>.
     *
     * @param buf the input buffer
     * @param offset the offset in the buffer of the first byte to read
     * @param length the maximum number of bytes to read from the buffer
     * @throws IllegalArgumentException if buf, offset and length do not constitute a valid range
     */
    public ByteArrayInput(byte[] buf, int offset, int length) {
        setInput(buf, offset, length);
    }

    /**
     * Sets specified buffer and range as an input.
     * The total position is set to zero, the position is set to <code>offset</code>,
     * the limit is set to <code>offset+length</code>, the mark is invalidated.
     *
     * @param buf the input buffer
     * @param offset the offset in the buffer of the first byte to read
     * @param length the maximum number of bytes to read from the buffer
     * @throws IllegalArgumentException if buf, offset and length do not constitute a valid range
     */
    public void setInput(byte[] buf, int offset, int length) {
        setBuffer(buf);
        setLimit(offset + length);
        setPosition(offset);
    }

    /**
     * Returns byte array used for buffering. Never returns null.
     */
    public byte[] getBuffer() {
        return buffer;
    }

    /**
     * Sets specified byte array to be used for buffering. Null is treated as empty array.
     * The total position is set to zero, the position is set to zero,
     * the limit is set to the capacity of new buffer, the mark is invalidated.
     */
    public void setBuffer(byte[] newBuffer) {
        if (newBuffer == null)
            newBuffer = EMPTY_BYTE_ARRAY;
        buffer = newBuffer;
        position = 0;
        limit = buffer.length;
        totalPositionBase = 0;
        markPosition = -1;
    }

    /**
     * Returns position.
     */
    public int getPosition() {
        return position;
    }

    /**
     * Sets position as specified.
     * The total position is adjusted by the same distance as position.
     * If the position is smaller than the mark position then the mark is invalidated.
     *
     * @throws IllegalArgumentException if the new position is negative or is larger than the limit
     */
    public void setPosition(int newPosition) {
        if (newPosition < 0 || newPosition > limit)
            throw new IllegalArgumentException();
        position = newPosition;
        if (position < markPosition)
            markPosition = -1;
    }

    /**
     * Returns limit.
     */
    public int getLimit() {
        return limit;
    }

    /**
     * Sets limit as specified. If the position is larger than the new limit then it is set to the new limit
     * and total position is adjusted by the same distance as position.
     * If the limit is smaller than the mark position then the mark is invalidated.
     *
     * @throws IllegalArgumentException if the new limit is negative or is larger than the capacity
     */
    public void setLimit(int newLimit) {
        if (newLimit < 0 || newLimit > buffer.length)
            throw new IllegalArgumentException();
        limit = newLimit;
        if (position > limit)
            position = limit;
        if (position < markPosition)
            markPosition = -1;
    }

    /**
     * Sets total position as specified.
     * This method does not reposition the stream, it merely changes total position value as requested.
     *
     * @throws IllegalArgumentException if the new total position is negative
     */
    public void setTotalPosition(long totalPosition) {
        if (totalPosition < 0)
            throw new IllegalArgumentException();
        totalPositionBase = totalPosition - position;
    }

    /**
     * Clears this byte array input.
     * The {@link #totalPosition() totalPosition} is set to zero,
     * the {@link #getPosition() position} is set to zero,
     * the {@link #getLimit() limit} is set to the capacity,
     * the mark is invalidated.
     */
    public void clear() {
        position = 0;
        limit = buffer.length;
        totalPositionBase = 0;
        markPosition = -1;
    }

    /**
     * Ensures that the byte array used for buffering has at least the specified capacity.
     * This method reallocates buffer if needed and copies content of old buffer into new one.
     */
    public void ensureCapacity(int requiredCapacity) {
        if (requiredCapacity > buffer.length)
            buffer = ArrayUtil.grow(buffer, Math.max(MIN_CAPACITY, requiredCapacity));
    }

    public void rewind(long n) {
        checkRewind(n); // throws exception if cannot rewind for specified distance
        position -= n;
    }
}
