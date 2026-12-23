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

import com.devexperts.io.BufferedInputPart;
import com.devexperts.io.ByteArrayInput;
import com.devexperts.io.ByteArrayOutput;
import com.devexperts.qd.DataIntField;
import com.devexperts.qd.DataRecord;
import com.devexperts.qd.DataScheme;
import com.devexperts.qd.SerialFieldType;
import com.devexperts.qd.kit.CompactIntField;
import com.devexperts.qd.kit.DefaultRecord;
import com.devexperts.qd.kit.DefaultScheme;
import com.devexperts.qd.kit.PentaCodec;
import org.junit.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

@SuppressWarnings("resource")
public class BinaryQTPParserDescribeRecordsTest {

    private static final DataRecord RECORD = new DefaultRecord(0, "Test", false,
        new DataIntField[] {
            new CompactIntField(0, "Test.A"),
            new CompactIntField(1, "Test.B"),
            new CompactIntField(2, "Test.C"),
        }, null);
    private static final DataScheme SCHEME = new DefaultScheme(PentaCodec.INSTANCE, RECORD);

    // QD-1820 regression tests: parser used to blow with OOM error on super-big field-count or record-id
    // values in DESCRIBE_RECORDS message

    // Integer.MAX_VALUE and Integer.MAX_VALUE - 1 pass the parser's own sign checks, and an array of
    // that length exceeds the VM limit, so an unchecked value fails the same way on any heap size.

    @Test
    public void testFieldCountBeyondMessage() throws IOException {
        checkCorruptedDescription(1, Integer.MAX_VALUE, "Illegal length:");
    }

    @Test
    public void testRecordIdBeyondLimit() throws IOException {
        checkCorruptedDescription(Integer.MAX_VALUE - 1, 1, "Corrupted record information");
    }

    @Test
    public void testMaxRecordId() throws IOException {
        // Regression: id + 1 overflows in BinaryQTPParser.remapRecord
        checkCorruptedDescription(Integer.MAX_VALUE, 1, "Corrupted record information");
    }

    @Test
    public void testRecordIdExactlyAboveLimit() throws IOException {
        checkCorruptedDescription(QTPConstants.MAX_RECORD_ID + 1, 1, "Corrupted record information");
    }

    @Test
    public void testRecordIdAtLimit() throws Exception {
        checkValidDescription(QTPConstants.MAX_RECORD_ID, "Test", "A");
    }

    @Test
    public void testUnknownRecordAtLimit() throws Exception {
        checkValidDescription(QTPConstants.MAX_RECORD_ID, "Unknown", "A");
    }

    @Test
    public void testShortestFieldDescriptions() throws Exception {
        // each field takes exactly 3 bytes, so the field count equals a third of the bytes left
        checkValidDescription(10, "Test", "A", "B", "C");
    }

    private static void checkCorruptedDescription(int recordId, int nFld, String expectedMessage) throws IOException {
        BufferedInputPart msg = describeRecord(recordId, "Test", nFld, "A");
        BinaryQTPParser parser = new BinaryQTPParser(SCHEME);
        BinaryQTPParser.CorruptedException exception =
            assertThrows(BinaryQTPParser.CorruptedException.class, () -> parser.parseDescribeRecords(msg));
        assertTrue(exception.getCause() instanceof IOException);
        assertTrue(exception.getCause().getMessage().startsWith(expectedMessage));
    }

    private static void checkValidDescription(int recordId, String recordName,  String... fieldNames)
        throws IOException, BinaryQTPParser.CorruptedException
    {
        BufferedInputPart msg = describeRecord(recordId, recordName, fieldNames.length, fieldNames);
        List<Integer> remappedIds = new ArrayList<>();
        List<DataRecord> remappedRecords = new ArrayList<>();
        BinaryQTPParser parser = new BinaryQTPParser(SCHEME) {
            @Override
            protected void remapRecord(int id, BinaryRecordDesc rr) {
                remappedIds.add(id);
                remappedRecords.add(rr.getRecord());
                super.remapRecord(id, rr);
            }
        };
        parser.parseDescribeRecords(msg);
        assertEquals(Collections.singletonList(recordId), remappedIds);
        if (RECORD.getName().equals(recordName)) {
            assertEquals(Collections.singletonList(RECORD), remappedRecords);
        } else {
            assertEquals(Collections.singletonList(null), remappedRecords);
        }
        assertFalse(msg.hasAvailable());
    }

    private static BufferedInputPart describeRecord(int recordId, String recordName, int nFld, String... fieldNames)
        throws IOException
    {
        ByteArrayOutput out = new ByteArrayOutput();

        // Building a DESCRIBE_RECORDS payload that follows <messageLength> <messageType>:
        // per record <id> <name> <nFld> and nFld times <fieldName> <fieldType>;
        // nFld may differ from the number of field names to make a corrupted payload
        out.writeCompactInt(recordId); // record id
        out.writeUTFString(recordName); // record name
        out.writeCompactInt(nFld); // field count
        for (String fieldName : fieldNames) {
            out.writeUTFString(fieldName); // field name
            out.writeCompactInt(SerialFieldType.COMPACT_INT.getId()); // field type
        }

        ByteArrayInput source = new ByteArrayInput(out.toByteArray());
        // QTP parser uses BufferedInputPart to control boundaries of a parsed message during processing
        source.mark();
        BufferedInputPart msg = new BufferedInputPart(source, out.getPosition());
        // the error report resets the message to its mark to dump the parsed bytes
        msg.mark();
        return msg;
    }
}
