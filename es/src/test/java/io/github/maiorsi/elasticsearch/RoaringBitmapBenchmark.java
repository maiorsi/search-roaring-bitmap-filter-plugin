package io.github.maiorsi.elasticsearch;

import org.apache.lucene.analysis.standard.StandardAnalyzer;
import org.apache.lucene.document.BinaryDocValuesField;
import org.apache.lucene.document.Document;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.LeafReaderContext;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.LRUQueryCache;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.QueryCachingPolicy;
import org.apache.lucene.search.TotalHitCountCollector;
import org.apache.lucene.store.ByteBuffersDirectory;
import org.apache.lucene.store.Directory;
import org.apache.lucene.util.BytesRef;
import org.roaringbitmap.RoaringBitmap;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.util.Arrays;
import java.util.Base64;
import java.util.Optional;
import java.util.Random;

/**
 * A dependency-free benchmark for the doc-value decode and set-operation paths.
 *
 * <p>Run with {@code ./gradlew :es:benchmark} (or {@code :os:benchmark}). It
 * indexes a synthetic corpus, then reports per-document latency and allocation
 * for the operations the plugin exposes, followed by a decode-strategy
 * micro-benchmark. Numbers are indicative; use the same JVM and machine when
 * comparing before/after changes.
 */
public final class RoaringBitmapBenchmark {
    private static final int DOCS = 4_096;
    private static final int[] CARDINALITIES = {16, 128, 1_024, 8_192};
    private static final int WARMUP_RUNS = 3;
    private static final int MEASURED_RUNS = 7;
    private static final int UNIVERSAL_SET_SIZE = 1_000_000;
    private static final int MISSING_EVERY = 17;
    private static final QueryCachingPolicy ALWAYS_CACHE = new QueryCachingPolicy() {
        @Override
        public void onUse(Query query) {
        }

        @Override
        public boolean shouldCache(Query query) {
            return true;
        }
    };

    private RoaringBitmapBenchmark() {
    }

    public static void main(String[] args) throws Exception {
        String version = Optional.ofNullable(
                        RoaringBitmap.class.getPackage().getImplementationVersion())
                .orElse("unknown");

        System.out.println("RoaringBitmap filter benchmark");
        System.out.println("  library     : " + version);
        System.out.println("  documents   : " + DOCS + " (every " + MISSING_EVERY
                + "th document has no bitmap)");
        System.out.println("  runs        : " + WARMUP_RUNS + " warmup + " + MEASURED_RUNS
                + " measured");
        System.out.println();

        for (int cardinality : CARDINALITIES) {
            System.out.printf("== cardinality %d ==%n", cardinality);
            System.out.printf("%-22s %14s %10s %14s %12s%n",
                    "operation", "ns/doc", "matched", "alloc B/doc", "docs/ms");
            try (DirectoryReader reader = index(cardinality)) {
                LeafReaderContext leaf = reader.leaves().get(0);
                RoaringBitmap reference = randomBitmap(new Random(7), cardinality);
                for (Operation operation : Operation.values()) {
                    if (operation.name().startsWith("EMPTY_OR_")) {
                        continue;
                    }
                    Result result = measure(leaf, reference, operation);
                    System.out.printf("%-22s %14.0f %10d %14.1f %12.1f%n",
                            operation,
                            result.nanosPerDoc(),
                            result.matched,
                            result.bytesPerDoc(),
                            1_000_000.0 / result.nanosPerDoc());
                }
            }
            System.out.println();
        }

        decodeMicroBenchmark();
        queryBenchmark();
        immutableComparison();
    }

    private static Result measure(LeafReaderContext leaf, RoaringBitmap reference,
            Operation operation) throws IOException {
        for (int i = 0; i < WARMUP_RUNS; i++) {
            scan(leaf, reference, operation);
        }

        long bestNanos = Long.MAX_VALUE;
        long allocatedBytes = -1;
        int matched = 0;
        for (int i = 0; i < MEASURED_RUNS; i++) {
            long allocationBefore = allocatedBytes();
            long started = System.nanoTime();
            matched = scan(leaf, reference, operation);
            long elapsed = System.nanoTime() - started;
            long allocationAfter = allocatedBytes();
            bestNanos = Math.min(bestNanos, elapsed);
            if (allocationBefore >= 0 && allocationAfter >= allocationBefore) {
                allocatedBytes = allocationAfter - allocationBefore;
            }
        }

        int docs = leaf.reader().maxDoc();
        return new Result(bestNanos / (double) docs,
                allocatedBytes < 0 ? -1 : allocatedBytes / (double) docs,
                matched);
    }

    private static int scan(LeafReaderContext leaf, RoaringBitmap reference, Operation operation)
            throws IOException {
        RoaringBitmapMatcher matcher = new RoaringBitmapMatcher(
                leaf.reader().getBinaryDocValues("rb"),
                reference, operation, RoaringBitmapCodec.AUTO_DETECT_HEADER, false, "rb");

        int matched = 0;
        for (int doc = 0; doc < leaf.reader().maxDoc(); doc++) {
            matcher.setDocument(doc);
            if (matcher.matches()) {
                matched++;
            }
        }
        return matched;
    }

    private static void queryBenchmark() throws IOException {
        System.out.println("== native query (4,096 docs, 1,024 values per bitmap) ==");
        try (DirectoryReader reader = index(1_024)) {
            RoaringBitmap reference = randomBitmap(new Random(7), 1_024);
            String terms = Base64.getEncoder().encodeToString(serialize(reference));

            IndexSearcher uncached = new IndexSearcher(reader);
            runSearchBenchmark("query (no cache)", uncached,
                    new RoaringBitmapQuery("rb", terms, reference, Operation.OVERLAP,
                            RoaringBitmapCodec.BINARY_DOC_VALUE_HEADER, false));

            IndexSearcher cached = new IndexSearcher(reader);
            cached.setQueryCache(new LRUQueryCache(1024, 64L << 20, ctx -> true, 1f));
            cached.setQueryCachingPolicy(ALWAYS_CACHE);
            runSearchBenchmark("query (cache warm)", cached,
                    new RoaringBitmapQuery("rb", terms, reference, Operation.OVERLAP,
                            RoaringBitmapCodec.BINARY_DOC_VALUE_HEADER, false));
        }
        System.out.println();
    }

    private static void runSearchBenchmark(String label, IndexSearcher searcher, Query query)
            throws IOException {
        for (int i = 0; i < WARMUP_RUNS; i++) {
            count(searcher, query);
        }

        long bestNanos = Long.MAX_VALUE;
        int hits = 0;
        for (int i = 0; i < MEASURED_RUNS; i++) {
            long started = System.nanoTime();
            hits = count(searcher, query);
            bestNanos = Math.min(bestNanos, System.nanoTime() - started);
        }

        System.out.printf("%-28s %12.0f ns/search %10d hits%n",
                label, bestNanos / (double) MEASURED_RUNS, hits);
    }

    private static int count(IndexSearcher searcher, Query query) throws IOException {
        TotalHitCountCollector collector = new TotalHitCountCollector();
        searcher.search(query, collector);
        return collector.getTotalHits();
    }

    private static void decodeMicroBenchmark() throws IOException {
        System.out.println("== decode strategy (1,000,000 decodes, 1,024 values per bitmap) ==");
        RoaringBitmap bitmap = randomBitmap(new Random(42), 1_024);
        byte[] raw = serialize(bitmap);
        byte[] envelope = envelope(raw);

        int decodes = 1_000_000;
        runDecodeBenchmark("copy entire array", decodes, () -> {
            byte[] copy = Arrays.copyOf(raw, raw.length);
            RoaringBitmap decoded = new RoaringBitmap();
            decoded.deserialize(java.nio.ByteBuffer.wrap(copy));
            return decoded.getCardinality();
        });
        runDecodeBenchmark("raw slice (offset 0)", decodes, () ->
                RoaringBitmapCodec.decode(new BytesRef(raw), 0).getCardinality());
        runDecodeBenchmark("binary envelope (auto)", decodes, () ->
                RoaringBitmapCodec.decode(new BytesRef(envelope), -1).getCardinality());
        runDecodeBenchmark("binary envelope (explicit)", decodes, () ->
                RoaringBitmapCodec.decode(new BytesRef(envelope), -2).getCardinality());
        System.out.println();
    }

    private static void runDecodeBenchmark(String label, int operations, IntOperation operation)
            throws IOException {
        for (int i = 0; i < WARMUP_RUNS; i++) {
            for (int j = 0; j < operations / 10; j++) {
                blackhole(operation.run());
            }
        }

        long bestNanos = Long.MAX_VALUE;
        long allocatedBytes = -1;
        long sink = 0;
        for (int run = 0; run < MEASURED_RUNS; run++) {
            long allocationBefore = allocatedBytes();
            long started = System.nanoTime();
            for (int i = 0; i < operations; i++) {
                sink += operation.run();
            }
            long elapsed = System.nanoTime() - started;
            long allocationAfter = allocatedBytes();
            bestNanos = Math.min(bestNanos, elapsed);
            if (allocationBefore >= 0 && allocationAfter >= allocationBefore) {
                allocatedBytes = allocationAfter - allocationBefore;
            }
        }

        blackhole(sink);
        System.out.printf("%-24s %10.0f ns/op %12.1f B/op%n",
                label,
                bestNanos / (double) operations,
                allocatedBytes < 0 ? -1 : allocatedBytes / (double) operations);
    }

    private static void immutableComparison() throws IOException {
        System.out.println("== mutable vs immutable view (pre-decoded, 1,000,000 ops) ==");
        RoaringBitmap reference = randomBitmap(new Random(7), 1_024);
        RoaringBitmap subset = new RoaringBitmap();
        reference.forEach((int value) -> {
            if ((value & 1) == 0) {
                subset.add(value);
            }
        });
        RoaringBitmap disjoint = randomBitmap(new Random(99), 1_024);

        byte[] referenceBytes = serialize(reference);
        byte[] subsetBytes = serialize(subset);
        byte[] disjointBytes = serialize(disjoint);
        org.roaringbitmap.buffer.ImmutableRoaringBitmap immutableReference =
                new org.roaringbitmap.buffer.ImmutableRoaringBitmap(
                        java.nio.ByteBuffer.wrap(referenceBytes));
        org.roaringbitmap.buffer.ImmutableRoaringBitmap immutableSubset =
                new org.roaringbitmap.buffer.ImmutableRoaringBitmap(
                        java.nio.ByteBuffer.wrap(subsetBytes));
        org.roaringbitmap.buffer.ImmutableRoaringBitmap immutableDisjoint =
                new org.roaringbitmap.buffer.ImmutableRoaringBitmap(
                        java.nio.ByteBuffer.wrap(disjointBytes));

        int operations = 1_000_000;
        runBooleanBenchmark("mutable contains (true)", operations,
                () -> reference.contains(subset));
        runBooleanBenchmark("immutable contains (true)", operations,
                () -> immutableReference.contains(immutableSubset));
        runBooleanBenchmark("mutable contains (false)", operations,
                () -> reference.contains(disjoint));
        runBooleanBenchmark("immutable contains (false)", operations,
                () -> immutableReference.contains(immutableDisjoint));
        runBooleanBenchmark("mutable intersects (true)", operations,
                () -> RoaringBitmap.intersects(reference, subset));
        runBooleanBenchmark("immutable intersects (true)", operations,
                () -> org.roaringbitmap.buffer.ImmutableRoaringBitmap.intersects(
                        immutableReference, immutableSubset));
        System.out.println();
    }

    private static void runBooleanBenchmark(String label, int operations,
            BooleanOperation operation) {
        for (int i = 0; i < WARMUP_RUNS; i++) {
            for (int j = 0; j < operations / 10; j++) {
                blackhole(operation.run() ? 1 : 0);
            }
        }

        long bestNanos = Long.MAX_VALUE;
        long sink = 0;
        for (int run = 0; run < MEASURED_RUNS; run++) {
            long started = System.nanoTime();
            for (int i = 0; i < operations; i++) {
                sink += operation.run() ? 1 : 0;
            }
            bestNanos = Math.min(bestNanos, System.nanoTime() - started);
        }

        blackhole(sink);
        System.out.printf("%-28s %10.1f ns/op%n", label, bestNanos / (double) operations);
    }

    private static void blackhole(long value) {
        if (value == Long.MIN_VALUE) {
            throw new AssertionError("impossible");
        }
    }

    private static long allocatedBytes() {
        java.lang.management.ThreadMXBean base = ManagementFactory.getThreadMXBean();
        if (base instanceof com.sun.management.ThreadMXBean threads
                && threads.isThreadAllocatedMemorySupported()) {
            threads.setThreadAllocatedMemoryEnabled(true);
            return threads.getThreadAllocatedBytes(Thread.currentThread().threadId());
        }
        return -1;
    }

    private static DirectoryReader index(int cardinality) throws IOException {
        Directory directory = new ByteBuffersDirectory();
        IndexWriterConfig config = new IndexWriterConfig(new StandardAnalyzer());
        try (IndexWriter writer = new IndexWriter(directory, config)) {
            for (int doc = 0; doc < DOCS; doc++) {
                Document document = new Document();
                if (doc % MISSING_EVERY != 0) {
                    byte[] value = envelope(serialize(randomBitmap(new Random(doc), cardinality)));
                    document.add(new BinaryDocValuesField("rb", new BytesRef(value)));
                }
                writer.addDocument(document);
            }
        }
        return DirectoryReader.open(directory);
    }

    private static RoaringBitmap randomBitmap(Random random, int cardinality) {
        RoaringBitmap bitmap = new RoaringBitmap();
        while (bitmap.getCardinality() < cardinality) {
            bitmap.add(random.nextInt(UNIVERSAL_SET_SIZE));
        }
        return bitmap;
    }

    private static byte[] serialize(RoaringBitmap bitmap) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        bitmap.serialize(new DataOutputStream(out));
        return out.toByteArray();
    }

    /**
     * Reproduces the doc-value encoding used by the Elasticsearch/OpenSearch
     * {@code binary} mapper.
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

    private record Result(double nanosPerDoc, double bytesPerDoc, int matched) {
    }

    @FunctionalInterface
    private interface IntOperation {
        int run() throws IOException;
    }

    @FunctionalInterface
    private interface BooleanOperation {
        boolean run();
    }
}
