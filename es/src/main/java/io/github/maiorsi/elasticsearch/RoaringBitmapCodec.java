package io.github.maiorsi.elasticsearch;

import org.apache.lucene.util.BytesRef;
import org.roaringbitmap.RoaringBitmap;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Base64;

/**
 * Decodes RoaringBitmap values from binary doc-values without copying the
 * backing array when possible.
 *
 * <p>Three layouts are supported:
 * <ul>
 *   <li>{@code header_bytes >= 0}: the bitmap starts exactly that many bytes
 *       after the start of the doc value. This is the fast path for a custom
 *       fixed-prefix layout.</li>
 *   <li>{@code header_bytes == -1}: auto-detect. It first checks for the
 *       standard Elasticsearch/OpenSearch {@code binary} field envelope
 *       ({@code VInt valueCount, VInt length, value}) in O(1), then falls back
 *       to scanning for the serialisation cookie inside the doc value.</li>
 *   <li>{@code header_bytes == -2}: require the standard binary field
 *       envelope. Useful to fail fast when that layout is known.</li>
 * </ul>
 */
final class RoaringBitmapCodec {
    static final short SERIAL_COOKIE_NO_RUNCONTAINER = 12346;
    static final short SERIAL_COOKIE = 12347;
    static final int AUTO_DETECT_HEADER = -1;
    static final int BINARY_DOC_VALUE_HEADER = -2;

    /** Empty bitmaps serialise to eight bytes (cookie + container count). */
    private static final int MIN_SERIALIZED_SIZE = 8;
    private static final int MAX_VINT_SIZE = 5;

    private RoaringBitmapCodec() {
    }

    static RoaringBitmap decode(BytesRef value, int headerBytes) throws IOException {
        RoaringBitmap bitmap = new RoaringBitmap();
        bitmap.deserialize(slice(value, headerBytes));
        return bitmap;
    }

    /**
     * Decodes the Base64 {@code terms} query parameter into a bitmap.
     *
     * <p>This is shared by the script and the query so both reject malformed
     * input with the same message and at the same point in execution.
     */
    static RoaringBitmap decodeBase64(String terms) {
        final byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(terms);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(
                    "Parameter [terms] is not valid Base64-encoded bitmap data", e);
        }
        return decode(bytes);
    }

    static RoaringBitmap decode(byte[] bytes) {
        try {
            RoaringBitmap bitmap = new RoaringBitmap();
            bitmap.deserialize(ByteBuffer.wrap(bytes));
            return bitmap;
        } catch (IOException | RuntimeException e) {
            throw new IllegalArgumentException(
                    "Parameter [terms] is not a valid serialized roaring bitmap", e);
        }
    }

    /**
     * Resolves the {@code layout} / {@code header_bytes} query parameters into
     * the single integer understood by {@link #slice(BytesRef, int)}.
     */
    static int resolveHeaderBytes(Integer headerBytes, Object layout) {
        if (layout == null) {
            return headerBytes == null ? AUTO_DETECT_HEADER : headerBytes;
        }
        String value = layout.toString();
        return switch (value) {
            case "auto" -> AUTO_DETECT_HEADER;
            case "binary", "binary_doc_value" -> BINARY_DOC_VALUE_HEADER;
            case "raw" -> 0;
            case "fixed" -> {
                if (headerBytes == null) {
                    throw new IllegalArgumentException(
                            "Parameter [layout=fixed] requires [header_bytes]");
                }
                if (headerBytes < 0) {
                    throw new IllegalArgumentException(
                            "Parameter [header_bytes] must be >= 0 when [layout=fixed]");
                }
                yield headerBytes;
            }
            default -> throw new IllegalArgumentException(
                    "Unknown layout [" + value + "]; expected auto, binary, raw or fixed");
        };
    }

    static int validateHeaderBytes(int headerBytes) {
        if (headerBytes < BINARY_DOC_VALUE_HEADER) {
            throw new IllegalArgumentException(
                    "Parameter [header_bytes] must be >= " + BINARY_DOC_VALUE_HEADER
                            + " (or use [layout])");
        }
        return headerBytes;
    }

    /**
     * Returns a zero-copy view of the serialized bitmap inside {@code value}.
     * The returned buffer is only valid while {@code value.bytes} is valid;
     * doc-value backing arrays are reused, so use it immediately.
     */
    static ByteBuffer slice(BytesRef value, int headerBytes) {
        if (value == null) {
            throw new MalformedDocValueException("doc value is null");
        }

        final int valueStart = value.offset;
        final int valueEnd = value.offset + value.length;
        final int start;

        if (headerBytes == AUTO_DETECT_HEADER) {
            // The standard `binary` mapper writes its doc values as
            // [VInt valueCount][VInt length][bytes], so the bitmap does not
            // start at offset 0. Recognise that envelope first; it is O(1)
            // and avoids the historical byte-by-byte cookie scan.
            int detected = findBinaryDocValueStart(value.bytes, valueStart, valueEnd);
            if (detected >= 0) {
                start = detected;
            } else {
                int scanned = findCookie(value.bytes, valueStart, valueEnd);
                if (scanned < 0) {
                    throw new MalformedDocValueException("no roaring bitmap cookie found");
                }
                start = scanned;
            }
        } else if (headerBytes == BINARY_DOC_VALUE_HEADER) {
            start = findBinaryDocValueStart(value.bytes, valueStart, valueEnd);
            if (start < 0) {
                throw new MalformedDocValueException(
                        "doc value is not a single-value binary field envelope");
            }
        } else {
            if (headerBytes < 0) {
                throw new MalformedDocValueException("invalid header_bytes [" + headerBytes + "]");
            }
            long candidate = (long) valueStart + headerBytes;
            if (candidate + 2 > valueEnd) {
                throw new MalformedDocValueException(
                        "no roaring bitmap cookie at header offset [" + headerBytes + "]");
            }
            start = (int) candidate;
            if (!isCookie(value.bytes, start)) {
                throw new MalformedDocValueException(
                        "no roaring bitmap cookie at header offset [" + headerBytes + "]");
            }
        }

        final int length = valueEnd - start;
        if (length < MIN_SERIALIZED_SIZE) {
            throw new MalformedDocValueException(
                    "truncated roaring bitmap (" + length + " bytes)");
        }
        return ByteBuffer.wrap(value.bytes, start, length).slice();
    }

    /**
     * Returns the start of the bitmap inside a single-value binary doc-value
     * envelope, or {@code -1} when the bytes are not that envelope.
     *
     * <p>Elasticsearch and OpenSearch write binary doc values as
     * {@code VInt valueCount, VInt length, value} per value. The plugin
     * expects one bitmap per document, so only {@code valueCount == 1} is
     * accepted. The length must consume the doc value exactly and the value
     * must begin with a RoaringBitmap cookie.
     */
    static int findBinaryDocValueStart(byte[] bytes, int from, int to) {
        int countSize = vIntSize(bytes, from, to);
        if (countSize < 0) {
            return -1;
        }
        int count = vIntValue(bytes, from, countSize);
        if (count != 1) {
            return -1;
        }

        int lengthAt = from + countSize;
        int lengthSize = vIntSize(bytes, lengthAt, to);
        if (lengthSize < 0) {
            return -1;
        }
        int length = vIntValue(bytes, lengthAt, lengthSize);
        int start = lengthAt + lengthSize;
        if (length < MIN_SERIALIZED_SIZE || length != to - start) {
            return -1;
        }
        return isCookie(bytes, start) ? start : -1;
    }

    static int vIntSize(byte[] bytes, int from, int to) {
        int limit = (int) Math.min((long) to, (long) from + MAX_VINT_SIZE);
        for (int i = from; i < limit; i++) {
            if ((bytes[i] & 0x80) == 0) {
                return i - from + 1;
            }
        }
        return -1;
    }

    static int vIntValue(byte[] bytes, int from, int size) {
        int value = 0;
        for (int i = 0; i < size; i++) {
            value |= (bytes[from + i] & 0x7F) << (7 * i);
        }
        return value;
    }

    static int findCookie(byte[] bytes, int from, int to) {
        for (int i = from; i + 1 < to; i++) {
            if (isCookie(bytes, i)) {
                return i;
            }
        }
        return -1;
    }

    static boolean isCookie(byte[] bytes, int at) {
        int cookie = (bytes[at] & 0xFF) | ((bytes[at + 1] & 0xFF) << 8);
        return cookie == SERIAL_COOKIE_NO_RUNCONTAINER || cookie == SERIAL_COOKIE;
    }

    static final class MalformedDocValueException extends RuntimeException {
        MalformedDocValueException(String message) {
            super(message);
        }
    }
}
