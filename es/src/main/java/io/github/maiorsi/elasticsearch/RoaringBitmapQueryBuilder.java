package io.github.maiorsi.elasticsearch;

import org.apache.lucene.search.MatchNoDocsQuery;
import org.apache.lucene.search.Query;
import org.elasticsearch.TransportVersion;
import org.elasticsearch.xcontent.XContentParseException;
import org.elasticsearch.common.io.stream.StreamInput;
import org.elasticsearch.common.io.stream.StreamOutput;
import org.elasticsearch.index.mapper.MappedFieldType;
import org.elasticsearch.index.query.AbstractQueryBuilder;
import org.elasticsearch.index.query.QueryShardException;
import org.elasticsearch.index.query.SearchExecutionContext;
import org.elasticsearch.search.internal.MaxClauseCountQueryVisitor;
import org.elasticsearch.xcontent.XContentBuilder;
import org.elasticsearch.xcontent.XContentParser;
import org.roaringbitmap.RoaringBitmap;

import java.io.IOException;
import java.util.Objects;

/**
 * Query DSL front end for the native roaring-bitmap filter.
 *
 * <p>This is an opt-in alternative to the {@code roaring_bitmap_filter}
 * script. It is a first-class Lucene query, so it can participate in the
 * normal query cache when the same user bitmap is reused across searches.
 */
public final class RoaringBitmapQueryBuilder
        extends AbstractQueryBuilder<RoaringBitmapQueryBuilder> {

    public static final String NAME = "roaring_bitmap";

    private final String field;
    private final String terms;
    private final Operation operation;
    private final int headerBytes;
    private final boolean strict;

    public RoaringBitmapQueryBuilder(String field, String terms, Operation operation,
            int headerBytes, boolean strict) {
        this.field = Objects.requireNonNull(field, "field");
        this.terms = Objects.requireNonNull(terms, "terms");
        this.operation = Objects.requireNonNull(operation, "operation");
        this.headerBytes = headerBytes;
        this.strict = strict;
    }

    public RoaringBitmapQueryBuilder(StreamInput in) throws IOException {
        super(in);
        this.field = in.readString();
        this.terms = in.readString();
        this.operation = Operation.values()[in.readVInt()];
        this.headerBytes = in.readInt();
        this.strict = in.readBoolean();
    }

    @Override
    protected void doWriteTo(StreamOutput out) throws IOException {
        out.writeString(field);
        out.writeString(terms);
        out.writeVInt(operation.ordinal());
        out.writeInt(headerBytes);
        out.writeBoolean(strict);
    }

    @Override
    protected void doXContent(XContentBuilder builder, Params params) throws IOException {
        builder.startObject(NAME);
        builder.field("field", field);
        builder.field("terms", terms);
        builder.field("operation", operation.symbol());
        if (headerBytes != RoaringBitmapCodec.AUTO_DETECT_HEADER) {
            builder.field("header_bytes", headerBytes);
        }
        if (strict) {
            builder.field("strict", true);
        }
        printBoostAndQueryName(builder);
        builder.endObject();
    }

    @Override
    protected Query doToQuery(SearchExecutionContext context, MaxClauseCountQueryVisitor visitor)
            throws IOException {
        final MappedFieldType fieldType = context.getFieldType(field);
        if (fieldType == null) {
            return new MatchNoDocsQuery("no field [" + field + "]");
        }
        if (!fieldType.hasDocValues()) {
            throw new QueryShardException(context, "Field [" + field + "] has no doc values");
        }

        final RoaringBitmap reference;
        try {
            reference = RoaringBitmapCodec.decodeBase64(terms);
        } catch (IllegalArgumentException e) {
            throw new QueryShardException(context,
                    "Invalid [terms] parameter: " + e.getMessage(), e);
        }
        return new RoaringBitmapQuery(field, terms, reference, operation, headerBytes, strict);
    }

    @Override
    protected boolean doEquals(RoaringBitmapQueryBuilder other) {
        return headerBytes == other.headerBytes
                && strict == other.strict
                && operation == other.operation
                && field.equals(other.field)
                && terms.equals(other.terms);
    }

    @Override
    protected int doHashCode() {
        return Objects.hash(field, terms, operation, headerBytes, strict);
    }

    @Override
    public String getWriteableName() {
        return NAME;
    }

    @Override
    public TransportVersion getMinimalSupportedVersion() {
        return TransportVersion.current();
    }

    public String field() {
        return field;
    }

    public String terms() {
        return terms;
    }

    public Operation operation() {
        return operation;
    }

    public int headerBytes() {
        return headerBytes;
    }

    public boolean strict() {
        return strict;
    }

    public static RoaringBitmapQueryBuilder fromXContent(XContentParser parser) throws IOException {
        String field = null;
        String terms = null;
        Operation operation = null;
        Integer headerBytes = null;
        String layout = null;
        Boolean strict = null;
        Float boost = null;
        String queryName = null;

        XContentParser.Token token = parser.currentToken();
        if (token == null) {
            token = parser.nextToken();
        }
        if (token != XContentParser.Token.START_OBJECT) {
            throw new XContentParseException(parser.getTokenLocation(),
                    "[roaring_bitmap] query malformed, expected START_OBJECT");
        }

        while ((token = parser.nextToken()) != XContentParser.Token.END_OBJECT) {
            if (token != XContentParser.Token.FIELD_NAME) {
                throw new XContentParseException(parser.getTokenLocation(),
                        "[roaring_bitmap] query malformed");
            }
            String currentName = parser.currentName();
            parser.nextToken();
            switch (currentName) {
                case "field" -> field = parser.text();
                case "terms" -> terms = parser.text();
                case "operation" -> operation = parseOperation(parser);
                case "header_bytes" -> headerBytes = parser.intValue();
                case "layout" -> layout = parser.text();
                case "strict" -> strict = parser.booleanValue();
                case "boost" -> boost = parser.floatValue();
                case "_name" -> queryName = parser.text();
                default -> throw new XContentParseException(parser.getTokenLocation(),
                        "[roaring_bitmap] query does not support [" + currentName + "]");
            }
        }

        if (field == null) {
            throw new XContentParseException(parser.getTokenLocation(),
                    "[roaring_bitmap] requires [field]");
        }
        if (terms == null) {
            throw new XContentParseException(parser.getTokenLocation(),
                    "[roaring_bitmap] requires [terms]");
        }
        if (operation == null) {
            throw new XContentParseException(parser.getTokenLocation(),
                    "[roaring_bitmap] requires [operation]");
        }

        final int resolvedHeaderBytes;
        try {
            resolvedHeaderBytes = RoaringBitmapCodec.resolveHeaderBytes(headerBytes, layout);
            RoaringBitmapCodec.validateHeaderBytes(resolvedHeaderBytes);
        } catch (IllegalArgumentException e) {
            throw new XContentParseException(parser.getTokenLocation(),
                    "[roaring_bitmap] " + e.getMessage(), e);
        }

        RoaringBitmapQueryBuilder builder = new RoaringBitmapQueryBuilder(
                field, terms, operation, resolvedHeaderBytes, Boolean.TRUE.equals(strict));
        if (boost != null) {
            builder.boost(boost);
        }
        if (queryName != null) {
            builder.queryName(queryName);
        }
        return builder;
    }

    private static Operation parseOperation(XContentParser parser) throws IOException {
        String value = parser.text();
        try {
            return Operation.fromString(value);
        } catch (IllegalArgumentException e) {
            throw new XContentParseException(parser.getTokenLocation(),
                    "[roaring_bitmap] " + e.getMessage(), e);
        }
    }
}
