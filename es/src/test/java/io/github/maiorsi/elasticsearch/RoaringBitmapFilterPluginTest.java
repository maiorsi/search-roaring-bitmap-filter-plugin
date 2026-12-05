package io.github.maiorsi.elasticsearch;

import org.apache.lucene.analysis.standard.StandardAnalyzer;
import org.apache.lucene.document.BinaryDocValuesField;
import org.apache.lucene.document.Document;
import org.apache.lucene.index.BinaryDocValues;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.LeafReaderContext;
import org.apache.lucene.store.ByteBuffersDirectory;
import org.apache.lucene.store.Directory;
import org.apache.lucene.util.BytesRef;
import org.junit.jupiter.api.Test;
import org.roaringbitmap.RoaringBitmap;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RoaringBitmapFilterPluginTest {

    @Test
    void missingDocDoesNotBorrowFollowingDocsBitmap() throws Exception {
        byte[] a = serialize(bitmapOf(1, 2, 3));
        try (DirectoryReader reader = index(a, null, a)) {
            LeafReaderContext ctx = reader.leaves().get(0);
            RoaringBitmapMatcher matcher = matcher(ctx, bitmapOf(1, 2, 3), Operation.EQUAL, -1, false);

            assertTrue(executeAt(matcher, 0));
            assertFalse(executeAt(matcher, 1),
                    "a doc without the field must not be judged on the next doc's bitmap");
            assertTrue(executeAt(matcher, 2));
            assertTrue(executeAt(matcher, 2),
                    "repeated setDocument on the same doc must remain correct");
        }
    }

    @Test
    void missingDocIsDeniedForEveryOperation() throws Exception {
        byte[] a = serialize(bitmapOf(1, 2, 3));
        try (DirectoryReader reader = index(null, a)) {
            LeafReaderContext ctx = reader.leaves().get(0);
            for (Operation operation : Operation.values()) {
                RoaringBitmapMatcher matcher =
                        matcher(ctx, bitmapOf(1, 2, 3), operation, -1, false);
                assertFalse(executeAt(matcher, 0), "missing doc must be denied for " + operation);
            }
        }
    }

    @Test
    void nonMonotonicDocIdsAreRejected() throws Exception {
        try (DirectoryReader reader = index(serialize(bitmapOf(1)), serialize(bitmapOf(2)))) {
            RoaringBitmapMatcher matcher =
                    matcher(reader.leaves().get(0), bitmapOf(1), Operation.OVERLAP, -1, false);
            executeAt(matcher, 1);
            assertThrows(IllegalStateException.class, () -> executeAt(matcher, 0));
        }
    }

    @Test
    void operationsHaveExpectedSemantics() {
        RoaringBitmap empty = bitmapOf();
        RoaringBitmap doc = bitmapOf(1, 2, 3);
        RoaringBitmap ref = bitmapOf(2, 3);

        assertTrue(Operation.CONTAINS.matches(doc, ref));
        assertFalse(Operation.CONTAINS.matches(ref, doc));
        assertTrue(Operation.IS_CONTAINED_BY.matches(ref, doc));
        assertFalse(Operation.IS_CONTAINED_BY.matches(doc, ref));
        assertTrue(Operation.OVERLAP.matches(doc, ref));
        assertFalse(Operation.OVERLAP.matches(doc, bitmapOf(9)));
        assertTrue(Operation.EQUAL.matches(doc, bitmapOf(1, 2, 3)));
        assertFalse(Operation.EQUAL.matches(doc, ref));
        assertTrue(Operation.NOT_EQUAL.matches(doc, ref));
        assertFalse(Operation.NOT_EQUAL.matches(doc, bitmapOf(1, 2, 3)));

        assertTrue(Operation.IS_CONTAINED_BY.matches(empty, ref),
                "an empty bitmap is contained by every bitmap");
        assertTrue(Operation.EMPTY_OR_IS_CONTAINED_BY.matches(empty, ref));
        assertTrue(Operation.EMPTY_OR_OVERLAP.matches(empty, ref));
        assertTrue(Operation.EMPTY_OR_CONTAINS.matches(empty, ref));
        assertTrue(Operation.EMPTY_OR_EQUAL.matches(empty, ref));
        assertFalse(Operation.OVERLAP.matches(empty, ref));
    }

    @Test
    void compoundOperationsMatchTheirShouldPairs() {
        RoaringBitmap[] docs = {
                bitmapOf(), bitmapOf(1), bitmapOf(1, 2, 3), bitmapOf(9), bitmapOf(1, 5)
        };
        RoaringBitmap[] refs = {
                bitmapOf(), bitmapOf(1), bitmapOf(5, 6), bitmapOf(1, 2, 3)
        };

        for (RoaringBitmap doc : docs) {
            for (RoaringBitmap ref : refs) {
                assertEquals(doc.isEmpty() || Operation.CONTAINS.matches(doc, ref),
                        Operation.EMPTY_OR_CONTAINS.matches(doc, ref));
                assertEquals(doc.isEmpty() || Operation.IS_CONTAINED_BY.matches(doc, ref),
                        Operation.EMPTY_OR_IS_CONTAINED_BY.matches(doc, ref));
                assertEquals(doc.isEmpty() || Operation.OVERLAP.matches(doc, ref),
                        Operation.EMPTY_OR_OVERLAP.matches(doc, ref));
                assertEquals(doc.isEmpty() || Operation.EQUAL.matches(doc, ref),
                        Operation.EMPTY_OR_EQUAL.matches(doc, ref));
            }
        }
    }

    @Test
    void operationAliasesAreBackwardCompatible() {
        assertEquals(Operation.CONTAINS, Operation.fromString("@>"));
        assertEquals(Operation.CONTAINS, Operation.fromString("contains"));
        assertEquals(Operation.IS_CONTAINED_BY, Operation.fromString("<@"));
        assertEquals(Operation.OVERLAP, Operation.fromString("&&"));
        assertEquals(Operation.EQUAL, Operation.fromString("="));
        assertEquals(Operation.NOT_EQUAL, Operation.fromString("<>"));
        assertEquals(Operation.EMPTY_OR_IS_CONTAINED_BY, Operation.fromString("=?<@"));
        assertEquals(Operation.EMPTY_OR_OVERLAP, Operation.fromString("empty_or_overlap"));
    }

    @Test
    void decodesRawPrefixedAndTrailingValues() throws Exception {
        byte[] raw = serialize(bitmapOf(1, 2, 3));

        assertEquals(bitmapOf(1, 2, 3),
                RoaringBitmapCodec.decode(new BytesRef(raw), -1));

        byte[] prefixed = new byte[4 + raw.length];
        System.arraycopy(raw, 0, prefixed, 4, raw.length);
        assertEquals(bitmapOf(1, 2, 3),
                RoaringBitmapCodec.decode(new BytesRef(prefixed), 4));
        assertEquals(bitmapOf(1, 2, 3),
                RoaringBitmapCodec.decode(new BytesRef(prefixed), -1),
                "auto-detection must still work for a prefixed layout");

        byte[] withTrailing = Arrays.copyOf(raw, raw.length + 32);
        Arrays.fill(withTrailing, raw.length, withTrailing.length, (byte) 0x55);
        BytesRef value = new BytesRef(withTrailing, 0, raw.length);
        assertEquals(bitmapOf(1, 2, 3), RoaringBitmapCodec.decode(value, -1),
                "bytes outside the BytesRef length must be ignored");
    }

    @Test
    void decodesValuesWithNonZeroOffsetWithoutCopyingThePrefix() throws Exception {
        byte[] raw = serialize(bitmapOf(7, 8, 9));
        byte[] buffer = new byte[raw.length + 16];
        System.arraycopy(raw, 0, buffer, 9, raw.length);
        BytesRef value = new BytesRef(buffer, 9, raw.length);

        assertEquals(bitmapOf(7, 8, 9), RoaringBitmapCodec.decode(value, 0));
        assertEquals(bitmapOf(7, 8, 9), RoaringBitmapCodec.decode(value, -1));
    }

    @Test
    void decodesStandardBinaryDocValueEnvelope() throws Exception {
        byte[] raw = serialize(bitmapOf(1, 2, 3));
        byte[] value = envelope(raw);

        assertEquals(bitmapOf(1, 2, 3),
                RoaringBitmapCodec.decode(new BytesRef(value), -1),
                "auto must recognise the standard binary field envelope without scanning");
        assertEquals(bitmapOf(1, 2, 3),
                RoaringBitmapCodec.decode(new BytesRef(value), -2));
        assertThrows(RoaringBitmapCodec.MalformedDocValueException.class,
                () -> RoaringBitmapCodec.decode(new BytesRef(value), 0),
                "offset 0 is wrong for a standard binary field");
    }

    @Test
    void binaryEnvelopeWithMultipleValuesIsRejectedWhenRequired() throws Exception {
        byte[] value = envelope(serialize(bitmapOf(1)), serialize(bitmapOf(2)));
        assertThrows(RoaringBitmapCodec.MalformedDocValueException.class,
                () -> RoaringBitmapCodec.decode(new BytesRef(value), -2));
    }

    @Test
    void truncatedBinaryEnvelopeIsRejected() throws Exception {
        byte[] value = envelope(serialize(bitmapOf(1, 2, 3)));
        BytesRef truncated = new BytesRef(value, 0, value.length - 1);
        assertThrows(RoaringBitmapCodec.MalformedDocValueException.class,
                () -> RoaringBitmapCodec.decode(truncated, -2));
    }

    @Test
    void matchesStandardBinaryDocValueEnvelope() throws Exception {
        byte[] value = envelope(serialize(bitmapOf(1, 2, 3)));
        try (DirectoryReader reader = index(value)) {
            RoaringBitmapMatcher matcher = matcher(
                    reader.leaves().get(0), bitmapOf(1, 2, 3), Operation.EQUAL, -2, false);
            assertTrue(executeAt(matcher, 0));
        }
    }

    @Test
    void malformedValuesAreRejected() {
        assertThrows(RoaringBitmapCodec.MalformedDocValueException.class,
                () -> RoaringBitmapCodec.decode(new BytesRef(new byte[]{1, 2, 3}), -1));
        assertThrows(RoaringBitmapCodec.MalformedDocValueException.class,
                () -> RoaringBitmapCodec.decode(new BytesRef(serialize(bitmapOf(1))), 2));
        assertThrows(RoaringBitmapCodec.MalformedDocValueException.class,
                () -> RoaringBitmapCodec.decode(new BytesRef(new byte[0]), -1));
        assertThrows(RoaringBitmapCodec.MalformedDocValueException.class,
                () -> RoaringBitmapCodec.decode(new BytesRef(serialize(bitmapOf(1))), -2));
        assertThrows(RoaringBitmapCodec.MalformedDocValueException.class,
                () -> RoaringBitmapCodec.decode(
                        new BytesRef(serialize(bitmapOf(1))), Integer.MAX_VALUE),
                "a huge header offset must not overflow into a valid position");
    }

    @Test
    void malformedDocValueFailsClosedUnlessStrict() throws Exception {
        byte[] good = serialize(bitmapOf(1, 2, 3));
        byte[] bad = {1, 2, 3, 4};
        try (DirectoryReader reader = index(good, bad)) {
            LeafReaderContext ctx = reader.leaves().get(0);

            RoaringBitmapMatcher lenient =
                    matcher(ctx, bitmapOf(1, 2, 3), Operation.EQUAL, -1, false);
            assertTrue(executeAt(lenient, 0));
            assertFalse(executeAt(lenient, 1), "malformed values fail closed by default");

            RoaringBitmapMatcher strict =
                    matcher(ctx, bitmapOf(1, 2, 3), Operation.EQUAL, -1, true);
            assertTrue(executeAt(strict, 0));
            assertThrows(IllegalArgumentException.class, () -> executeAt(strict, 1));
        }
    }

    @Test
    void validEmptyBitmapIsNotTreatedAsMalformed() throws Exception {
        try (DirectoryReader reader = index(serialize(bitmapOf()))) {
            RoaringBitmapMatcher matcher = matcher(
                    reader.leaves().get(0), bitmapOf(1, 2, 3), Operation.EMPTY_OR_OVERLAP, -1, false);
            assertTrue(executeAt(matcher, 0));
        }
    }

    private static boolean executeAt(RoaringBitmapMatcher matcher, int doc) throws IOException {
        matcher.setDocument(doc);
        return matcher.matches();
    }

    private static RoaringBitmapMatcher matcher(
            LeafReaderContext ctx, RoaringBitmap reference, Operation operation,
            int headerBytes, boolean strict) throws IOException {
        BinaryDocValues docValues = ctx.reader().getBinaryDocValues("rb");
        return new RoaringBitmapMatcher(
                docValues, reference, operation, headerBytes, strict, "rb");
    }

    private static DirectoryReader index(byte[]... values) throws IOException {
        Directory directory = new ByteBuffersDirectory();
        IndexWriterConfig config = new IndexWriterConfig(new StandardAnalyzer());
        try (IndexWriter writer = new IndexWriter(directory, config)) {
            for (byte[] value : values) {
                Document document = new Document();
                if (value != null) {
                    document.add(new BinaryDocValuesField("rb", new BytesRef(value)));
                }
                writer.addDocument(document);
            }
        }
        return DirectoryReader.open(directory);
    }

    private static byte[] serialize(RoaringBitmap bitmap) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        bitmap.serialize(new DataOutputStream(out));
        return out.toByteArray();
    }

    /**
     * Reproduces the doc-value encoding used by the Elasticsearch/OpenSearch
     * {@code binary} mapper: {@code VInt valueCount, then VInt length + bytes}
     * for each value.
     */
    private static byte[] envelope(byte[]... values) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeVInt(out, values.length);
        for (byte[] value : values) {
            writeVInt(out, value.length);
            out.writeBytes(value);
        }
        return out.toByteArray();
    }

    private static void writeVInt(ByteArrayOutputStream out, int value) {
        while ((value & ~0x7F) != 0) {
            out.write((value & 0x7F) | 0x80);
            value >>>= 7;
        }
        out.write(value);
    }

    private static RoaringBitmap bitmapOf(int... values) {
        RoaringBitmap bitmap = new RoaringBitmap();
        for (int value : values) {
            bitmap.add(value);
        }
        return bitmap;
    }
}
