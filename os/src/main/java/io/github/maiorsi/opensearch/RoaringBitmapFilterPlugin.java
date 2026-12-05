package io.github.maiorsi.opensearch;

import org.apache.lucene.index.BinaryDocValues;
import org.apache.lucene.index.LeafReaderContext;
import org.opensearch.ExceptionsHelper;
import org.opensearch.common.settings.Settings;
import org.opensearch.core.ParseField;
import org.opensearch.plugins.Plugin;
import org.opensearch.plugins.SearchPlugin;
import org.opensearch.plugins.SearchPlugin.QuerySpec;
import org.opensearch.plugins.ScriptPlugin;
import org.opensearch.script.*;
import org.opensearch.search.lookup.SearchLookup;
import org.roaringbitmap.RoaringBitmap;

import java.io.IOException;
import java.util.*;

/**
 * OpenSearch variant of the Roaring Bitmap filter plugin.
 */
public class RoaringBitmapFilterPlugin extends Plugin implements ScriptPlugin, SearchPlugin {

    @Override
    public ScriptEngine getScriptEngine(Settings settings, Collection<ScriptContext<?>> contexts) {
        return new RoaringBitmapFilterScriptEngine();
    }

    @Override
    public List<QuerySpec<?>> getQueries() {
        return List.of(new QuerySpec<>(
                new ParseField(RoaringBitmapQueryBuilder.NAME),
                RoaringBitmapQueryBuilder::new,
                RoaringBitmapQueryBuilder::fromXContent));
    }

    private static class RoaringBitmapFilterScriptEngine implements ScriptEngine {
        private static final String SCRIPT_TYPE = "roaring_bitmap";
        private static final String SCRIPT_NAME = "roaring_bitmap_filter";

        @Override
        public String getType() {
            return SCRIPT_TYPE;
        }

        @Override
        public <T> T compile(String scriptName, String scriptSource, ScriptContext<T> context,
                Map<String, String> params) {
            if (context != FilterScript.CONTEXT) {
                throw new IllegalArgumentException(
                        String.format("%s scripts cannot be used for context [%s]",
                                SCRIPT_TYPE, context.name));
            }

            if (!SCRIPT_NAME.equals(scriptSource)) {
                throw new IllegalArgumentException("Unknown script name: " + scriptSource);
            }

            return context.factoryClazz.cast(new RoaringBitmapFilterFactory());
        }

        @Override
        public void close() {
        }

        @Override
        public Set<ScriptContext<?>> getSupportedContexts() {
            return Set.of(FilterScript.CONTEXT);
        }
    }

    private static class RoaringBitmapFilterFactory implements FilterScript.Factory {
        private static final String FIELD_PARAM = "field";
        private static final String TERMS_PARAM = "terms";
        private static final String OPERATION_PARAM = "operation";
        private static final String HEADER_BYTES_PARAM = "header_bytes";
        private static final String LAYOUT_PARAM = "layout";
        private static final String STRICT_PARAM = "strict";

        @Override
        public FilterScript.LeafFactory newFactory(Map<String, Object> params, SearchLookup lookup) {
            validateParameters(params);

            String field = params.get(FIELD_PARAM).toString();
            String terms = params.get(TERMS_PARAM).toString();
            Operation operation = Operation.fromString(params.get(OPERATION_PARAM).toString());
            Integer headerBytesParam = params.get(HEADER_BYTES_PARAM) == null
                    ? null
                    : Integer.valueOf(intParameter(params, HEADER_BYTES_PARAM,
                            RoaringBitmapCodec.AUTO_DETECT_HEADER));
            int headerBytes = RoaringBitmapCodec.resolveHeaderBytes(
                    headerBytesParam, params.get(LAYOUT_PARAM));
            RoaringBitmapCodec.validateHeaderBytes(headerBytes);
            boolean strict = booleanParameter(params, STRICT_PARAM, false);

            RoaringBitmap rBitmap = deserializeBitmap(terms);
            return new RoaringBitmapFilterLeafFactory(
                    params, lookup, field, rBitmap, operation, headerBytes, strict);
        }

        private void validateParameters(Map<String, Object> params) {
            Map.of(
                FIELD_PARAM, "Missing parameter [field]",
                TERMS_PARAM, "Missing parameter [terms]",
                OPERATION_PARAM, "Missing parameter [operation]").forEach((key, message) -> {
                    if (params.get(key) == null) {
                        throw new IllegalArgumentException(message);
                    }
                });
        }

        private int intParameter(Map<String, Object> params, String key, int defaultValue) {
            Object value = params.get(key);
            if (value == null) {
                return defaultValue;
            }
            try {
                return Integer.parseInt(value.toString());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException(
                        "Parameter [" + key + "] must be an integer", e);
            }
        }

        private boolean booleanParameter(Map<String, Object> params, String key, boolean defaultValue) {
            Object value = params.get(key);
            if (value == null) {
                return defaultValue;
            }
            String text = value.toString();
            if ("true".equalsIgnoreCase(text)) {
                return true;
            }
            if ("false".equalsIgnoreCase(text)) {
                return false;
            }
            throw new IllegalArgumentException(
                    "Parameter [" + key + "] must be true or false");
        }

        private RoaringBitmap deserializeBitmap(String terms) {
            return RoaringBitmapCodec.decodeBase64(terms);
        }

        @Override
        public boolean isResultDeterministic() {
            return true;
        }
    }

    private static class RoaringBitmapFilterLeafFactory implements FilterScript.LeafFactory {
        private final Map<String, Object> params;
        private final SearchLookup lookup;
        private final String field;
        private final RoaringBitmap rBitmap;
        private final Operation operation;
        private final int headerBytes;
        private final boolean strict;

        RoaringBitmapFilterLeafFactory(Map<String, Object> params, SearchLookup lookup,
                String field, RoaringBitmap rBitmap, Operation operation,
                int headerBytes, boolean strict) {
            this.params = params;
            this.lookup = lookup;
            this.field = field;
            this.rBitmap = rBitmap;
            this.operation = operation;
            this.headerBytes = headerBytes;
            this.strict = strict;
        }

        @Override
        public FilterScript newInstance(LeafReaderContext ctx) throws IOException {
            final BinaryDocValues docValues = ctx.reader().getBinaryDocValues(field);
            if (docValues == null) {
                return new FilterScript(params, lookup, ctx) {
                    @Override
                    public boolean execute() {
                        return false;
                    }
                };
            }

            return new RoaringBitmapFilterScript(
                    params, lookup, ctx, docValues, rBitmap, operation,
                    headerBytes, strict, field);
        }
    }

    static final class RoaringBitmapFilterScript extends FilterScript {
        private final RoaringBitmapMatcher matcher;

        RoaringBitmapFilterScript(Map<String, Object> params, SearchLookup lookup,
                LeafReaderContext ctx, BinaryDocValues docValues, RoaringBitmap rBitmap,
                Operation operation, int headerBytes, boolean strict, String field) {
            super(params, lookup, ctx);
            this.matcher = new RoaringBitmapMatcher(
                    docValues, rBitmap, operation, headerBytes, strict, field);
        }

        @Override
        public void setDocument(int docid) {
            super.setDocument(docid);
            try {
                matcher.setDocument(docid);
            } catch (IOException e) {
                throw ExceptionsHelper.convertToOpenSearchException(e);
            }
        }

        @Override
        public boolean execute() {
            try {
                return matcher.matches();
            } catch (IOException e) {
                throw ExceptionsHelper.convertToOpenSearchException(e);
            }
        }
    }
}
