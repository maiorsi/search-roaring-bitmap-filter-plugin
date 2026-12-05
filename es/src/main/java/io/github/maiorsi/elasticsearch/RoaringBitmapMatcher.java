package io.github.maiorsi.elasticsearch;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.apache.lucene.index.BinaryDocValues;
import org.apache.lucene.util.BytesRef;
import org.roaringbitmap.RoaringBitmap;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Platform-independent per-document matching logic. The Elasticsearch and
 * OpenSearch script wrappers only adapt lifecycle and exception translation.
 */
final class RoaringBitmapMatcher {
    private static final Logger logger = LogManager.getLogger(RoaringBitmapMatcher.class);
    private static final AtomicLong MALFORMED_DOC_VALUES = new AtomicLong();

    private final BinaryDocValues docValues;
    private final RoaringBitmap rBitmap;
    private final Operation operation;
    private final int headerBytes;
    private final boolean strict;
    private final String field;

    private int currentDoc = -1;
    private boolean hasValue;

    RoaringBitmapMatcher(BinaryDocValues docValues, RoaringBitmap rBitmap, Operation operation,
            int headerBytes, boolean strict, String field) {
        this.docValues = docValues;
        this.rBitmap = rBitmap;
        this.operation = operation;
        this.headerBytes = headerBytes;
        this.strict = strict;
        this.field = field;
    }

    void setDocument(int docid) throws IOException {
        if (docid != currentDoc) {
            if (docid < currentDoc) {
                throw new IllegalStateException(
                        "Non-monotonic docid [" + docid + "] after [" + currentDoc + "]");
            }
            // advanceExact positions at this doc and tells us whether it has a
            // value. advance() would silently skip to the next doc that has one.
            hasValue = docValues.advanceExact(docid);
            currentDoc = docid;
        }
    }

    boolean matches() throws IOException {
        if (!hasValue) {
            return false;
        }

        final BytesRef docVal = docValues.binaryValue();
        final RoaringBitmap docBitmap;
        try {
            docBitmap = RoaringBitmapCodec.decode(docVal, headerBytes);
        } catch (IOException | RuntimeException e) {
            return onMalformedDocValue(e);
        }

        return operation.matches(docBitmap, rBitmap);
    }

    private boolean onMalformedDocValue(Exception e) {
        if (strict) {
            throw new IllegalArgumentException(
                    "Malformed roaring bitmap in field [" + field + "] at doc ["
                            + currentDoc + "]", e);
        }

        long count = MALFORMED_DOC_VALUES.incrementAndGet();
        if (count == 1 || (count & 1023L) == 0L) {
            logger.warn(
                    "Denying document with a malformed roaring bitmap in field [{}] at doc [{}]"
                            + " ({} malformed values so far): {}",
                    field, currentDoc, count, e.getMessage());
        }
        return false;
    }
}
