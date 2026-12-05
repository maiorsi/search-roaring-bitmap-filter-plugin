package io.github.maiorsi.opensearch;

import org.apache.lucene.analysis.standard.StandardAnalyzer;
import org.apache.lucene.document.BinaryDocValuesField;
import org.apache.lucene.document.Document;
import org.apache.lucene.index.BinaryDocValues;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.LeafReaderContext;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.LRUQueryCache;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.QueryCachingPolicy;
import org.apache.lucene.search.ScoreDoc;
import org.apache.lucene.search.ScoreMode;
import org.apache.lucene.search.TopDocs;
import org.apache.lucene.search.TotalHitCountCollector;
import org.apache.lucene.search.Weight;
import org.apache.lucene.store.ByteBuffersDirectory;
import org.apache.lucene.store.Directory;
import org.apache.lucene.util.BytesRef;
import org.junit.jupiter.api.Test;
import org.opensearch.common.io.stream.BytesStreamOutput;
import org.opensearch.common.xcontent.XContentFactory;
import org.opensearch.common.xcontent.XContentType;
import org.opensearch.core.common.bytes.BytesReference;
import org.opensearch.core.common.io.stream.StreamInput;
import org.opensearch.core.xcontent.DeprecationHandler;
import org.opensearch.core.xcontent.NamedXContentRegistry;
import org.opensearch.core.xcontent.ToXContent;
import org.opensearch.core.xcontent.XContentBuilder;
import org.opensearch.core.xcontent.XContentParseException;
import org.opensearch.core.xcontent.XContentParser;
import org.roaringbitmap.RoaringBitmap;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RoaringBitmapQueryTest {

    @Test
    void nativeQueryMatchesMatcherForEveryOperation() throws Exception {
        byte[] a = serialize(bitmapOf(1, 2, 3));
        byte[] b = serialize(bitmapOf(2, 3));
        byte[] c = serialize(bitmapOf(1));
        byte[] d = serialize(bitmapOf(9));
        byte[] e = serialize(bitmapOf(1, 5));
        try (DirectoryReader reader = index(true, a, null, b, c, d, e)) {
            LeafReaderContext context = reader.leaves().get(0);
            RoaringBitmap reference = bitmapOf(2, 3);
            IndexSearcher searcher = new IndexSearcher(reader);

            for (Operation operation : Operation.values()) {
                Set<Integer> expected = matcherHits(
                        context, reference, operation,
                        RoaringBitmapCodec.BINARY_DOC_VALUE_HEADER, false);
                Query query = new RoaringBitmapQuery(
                        "rb", base64(b), reference, operation,
                        RoaringBitmapCodec.BINARY_DOC_VALUE_HEADER, false);
                assertEquals(expected, queryHits(searcher, query),
                        "native query must agree with the matcher for " + operation);
            }
        }
    }

    @Test
    void nativeQuerySupportsRawAutoAndFixedLayouts() throws Exception {
        byte[] raw = serialize(bitmapOf(1, 2, 3));
        byte[] prefixed = new byte[7 + raw.length];
        System.arraycopy(raw, 0, prefixed, 7, raw.length);

        try (DirectoryReader reader = index(false, raw)) {
            IndexSearcher searcher = new IndexSearcher(reader);
            assertEquals(Set.of(0), queryHits(searcher, new RoaringBitmapQuery(
                    "rb", base64(raw), bitmapOf(1, 2, 3), Operation.EQUAL,
                    RoaringBitmapCodec.AUTO_DETECT_HEADER, false)));
        }

        try (DirectoryReader reader = index(false, prefixed)) {
            IndexSearcher searcher = new IndexSearcher(reader);
            assertEquals(Set.of(0), queryHits(searcher, new RoaringBitmapQuery(
                    "rb", base64(raw), bitmapOf(1, 2, 3), Operation.EQUAL, 7, false)));
        }
    }

    @Test
    void nativeQueryIsCacheableAndServesRepeatedSearchesFromCache() throws Exception {
        try (DirectoryReader reader = index(true, serialize(bitmapOf(1, 2, 3)),
                serialize(bitmapOf(7)), serialize(bitmapOf(8, 9)))) {
            IndexSearcher searcher = new IndexSearcher(reader);
            LRUQueryCache cache = new LRUQueryCache(1024, 1L << 20, context -> true, 1f);
            searcher.setQueryCache(cache);
            searcher.setQueryCachingPolicy(ALWAYS_CACHE);

            Query query = new RoaringBitmapQuery(
                    "rb", base64(serialize(bitmapOf(1, 2, 3))), bitmapOf(1, 2, 3),
                    Operation.EQUAL, RoaringBitmapCodec.BINARY_DOC_VALUE_HEADER, false);

            Weight weight = query.createWeight(searcher, ScoreMode.COMPLETE_NO_SCORES, 1f);
            assertTrue(weight.isCacheable(reader.leaves().get(0)),
                    "the native query must be cacheable");

            assertEquals(1, countHits(searcher, query));
            assertEquals(1, countHits(searcher, query));
            assertTrue(cache.getCacheSize() > 0,
                    "the second search must reuse the cached doc-id set");
        }
    }

    @Test
    void nativeQueryDeniesMissingFieldAndFailsClosedOnMalformedValues() throws Exception {
        try (DirectoryReader reader = index(true, serialize(bitmapOf(1, 2, 3)),
                new byte[]{1, 2, 3, 4})) {
            IndexSearcher searcher = new IndexSearcher(reader);
            Query query = new RoaringBitmapQuery(
                    "rb", base64(serialize(bitmapOf(1))), bitmapOf(1),
                    Operation.OVERLAP, RoaringBitmapCodec.BINARY_DOC_VALUE_HEADER, false);
            assertEquals(Set.of(0), queryHits(searcher, query),
                    "a malformed doc must be denied, not matched");

            Query missing = new RoaringBitmapQuery(
                    "other", base64(serialize(bitmapOf(1))), bitmapOf(1),
                    Operation.OVERLAP, RoaringBitmapCodec.BINARY_DOC_VALUE_HEADER, false);
            assertEquals(Set.of(), queryHits(searcher, missing));
        }
    }

    @Test
    void strictQueryFailsOnMalformedValues() throws Exception {
        try (DirectoryReader reader = index(true,
                serialize(bitmapOf(1)), new byte[]{1, 2, 3, 4})) {
            IndexSearcher searcher = new IndexSearcher(reader);
            Query query = new RoaringBitmapQuery(
                    "rb", base64(serialize(bitmapOf(1))), bitmapOf(1),
                    Operation.OVERLAP, RoaringBitmapCodec.BINARY_DOC_VALUE_HEADER, true);
            assertThrows(RuntimeException.class, () -> queryHits(searcher, query));
        }
    }

    @Test
    void builderSerialisesThroughStream() throws Exception {
        RoaringBitmapQueryBuilder original = new RoaringBitmapQueryBuilder(
                "rb", base64(serialize(bitmapOf(1, 2, 3))),
                Operation.EMPTY_OR_OVERLAP, 5, true);

        BytesStreamOutput out = new BytesStreamOutput();
        original.writeTo(out);
        StreamInput in = out.bytes().streamInput();
        RoaringBitmapQueryBuilder read = new RoaringBitmapQueryBuilder(in);

        assertEquals(original, read);
        assertEquals(original.hashCode(), read.hashCode());
    }

    @Test
    void builderRoundTripsThroughXContent() throws Exception {
        RoaringBitmapQueryBuilder original = new RoaringBitmapQueryBuilder(
                "rb", base64(serialize(bitmapOf(1, 2, 3))),
                Operation.EMPTY_OR_OVERLAP, RoaringBitmapCodec.BINARY_DOC_VALUE_HEADER, false);

        XContentBuilder builder = XContentFactory.jsonBuilder();
        original.toXContent(builder, ToXContent.EMPTY_PARAMS);
        String json = BytesReference.bytes(builder).utf8ToString();

        try (XContentParser parser = XContentType.JSON.xContent().createParser(
                NamedXContentRegistry.EMPTY, DeprecationHandler.IGNORE_DEPRECATIONS, json)) {
            assertEquals(XContentParser.Token.START_OBJECT, parser.nextToken());
            assertEquals(XContentParser.Token.FIELD_NAME, parser.nextToken());
            assertEquals("roaring_bitmap", parser.currentName());
            assertEquals(XContentParser.Token.START_OBJECT, parser.nextToken());
            assertEquals(original, RoaringBitmapQueryBuilder.fromXContent(parser));
        }
    }

    @Test
    void parserAcceptsLayoutAndStrictParameters() throws Exception {
        RoaringBitmapQueryBuilder parsed = parse("""
                {"field":"rb","terms":"%s","operation":"&&","layout":"raw","strict":true}
                """.formatted(base64(serialize(bitmapOf(1)))));

        assertEquals("rb", parsed.field());
        assertEquals(Operation.OVERLAP, parsed.operation());
        assertEquals(0, parsed.headerBytes());
        assertTrue(parsed.strict());
    }

    @Test
    void parserRejectsMissingParametersAndUnknownOperations() {
        assertThrows(XContentParseException.class, () -> parse("{}"));
        assertThrows(XContentParseException.class, () -> parse("{\"field\":\"rb\"}"));
        assertThrows(XContentParseException.class,
                () -> parse("{\"field\":\"rb\",\"terms\":\"AA==\",\"operation\":\"bogus\"}"));
        assertThrows(XContentParseException.class,
                () -> parse("{\"field\":\"rb\",\"terms\":\"AA==\",\"operation\":\"=\",\"unknown\":1}"));
    }

    @Test
    void pluginRegistersTheNativeQuery() {
        RoaringBitmapFilterPlugin plugin = new RoaringBitmapFilterPlugin();
        List<?> queries = plugin.getQueries();
        assertEquals(1, queries.size());
        var spec = (org.opensearch.plugins.SearchPlugin.QuerySpec<?>) queries.get(0);
        assertEquals("roaring_bitmap", spec.getName().getPreferredName());
    }

    private static RoaringBitmapQueryBuilder parse(String json) throws IOException {
        try (XContentParser parser = XContentType.JSON.xContent().createParser(
                NamedXContentRegistry.EMPTY, DeprecationHandler.IGNORE_DEPRECATIONS, json)) {
            parser.nextToken();
            return RoaringBitmapQueryBuilder.fromXContent(parser);
        }
    }

    private static Set<Integer> matcherHits(LeafReaderContext context, RoaringBitmap reference,
            Operation operation, int headerBytes, boolean strict) throws IOException {
        BinaryDocValues docValues = context.reader().getBinaryDocValues("rb");
        RoaringBitmapMatcher matcher = new RoaringBitmapMatcher(
                docValues, reference, operation, headerBytes, strict, "rb");
        Set<Integer> hits = new HashSet<>();
        for (int doc = 0; doc < context.reader().maxDoc(); doc++) {
            matcher.setDocument(doc);
            if (matcher.matches()) {
                hits.add(doc);
            }
        }
        return hits;
    }

    private static Set<Integer> queryHits(IndexSearcher searcher, Query query) throws IOException {
        TopDocs topDocs = searcher.search(query, searcher.getIndexReader().maxDoc());
        Set<Integer> hits = new HashSet<>();
        for (ScoreDoc scoreDoc : topDocs.scoreDocs) {
            hits.add(scoreDoc.doc);
        }
        return hits;
    }

    /** Filter-context search, which is where the query cache applies. */
    private static int countHits(IndexSearcher searcher, Query query) throws IOException {
        TotalHitCountCollector collector = new TotalHitCountCollector();
        searcher.search(query, collector);
        return collector.getTotalHits();
    }

    private static final QueryCachingPolicy ALWAYS_CACHE = new QueryCachingPolicy() {
        @Override
        public void onUse(Query query) {
        }

        @Override
        public boolean shouldCache(Query query) {
            return true;
        }
    };

    private static DirectoryReader index(boolean enveloped, byte[]... values) throws IOException {
        Directory directory = new ByteBuffersDirectory();
        try (IndexWriter writer = new IndexWriter(
                directory, new IndexWriterConfig(new StandardAnalyzer()))) {
            for (byte[] value : values) {
                Document document = new Document();
                if (value != null) {
                    byte[] stored = enveloped ? envelope(value) : value;
                    document.add(new BinaryDocValuesField("rb", new BytesRef(stored)));
                }
                writer.addDocument(document);
            }
            writer.forceMerge(1);
        }
        return DirectoryReader.open(directory);
    }

    private static byte[] serialize(RoaringBitmap bitmap) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        bitmap.serialize(new DataOutputStream(out));
        return out.toByteArray();
    }

    private static byte[] envelope(byte[] value) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeVInt(out, 1);
        writeVInt(out, value.length);
        out.writeBytes(value);
        return out.toByteArray();
    }

    private static void writeVInt(ByteArrayOutputStream out, int value) {
        while ((value & ~0x7F) != 0) {
            out.write((value & 0x7F) | 0x80);
            value >>>= 7;
        }
        out.write(value);
    }

    private static String base64(byte[] value) {
        return Base64.getEncoder().encodeToString(value);
    }

    private static RoaringBitmap bitmapOf(int... values) {
        RoaringBitmap bitmap = new RoaringBitmap();
        for (int value : values) {
            bitmap.add(value);
        }
        return bitmap;
    }
}
