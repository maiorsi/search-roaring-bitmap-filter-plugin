package io.github.maiorsi.elasticsearch;

import org.apache.lucene.index.BinaryDocValues;
import org.apache.lucene.index.LeafReaderContext;
import org.apache.lucene.search.ConstantScoreScorer;
import org.apache.lucene.search.ConstantScoreWeight;
import org.apache.lucene.search.DocIdSetIterator;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.QueryVisitor;
import org.apache.lucene.search.ScoreMode;
import org.apache.lucene.search.Scorer;
import org.apache.lucene.search.ScorerSupplier;
import org.apache.lucene.search.Weight;
import org.roaringbitmap.RoaringBitmap;

import java.io.IOException;
import java.util.Objects;

/**
 * Native Lucene query backing the {@code roaring_bitmap} query DSL.
 *
 * <p>The query is cacheable, so when a user's bitmap is reused across
 * searches the per-segment doc-id bitset can be served from Lucene's query
 * cache instead of re-decoding every document's doc value.
 */
public final class RoaringBitmapQuery extends Query {

    private final String field;
    private final String terms;
    private final RoaringBitmap reference;
    private final Operation operation;
    private final int headerBytes;
    private final boolean strict;

    RoaringBitmapQuery(String field, String terms, RoaringBitmap reference,
            Operation operation, int headerBytes, boolean strict) {
        this.field = field;
        this.terms = terms;
        this.reference = reference;
        this.operation = operation;
        this.headerBytes = headerBytes;
        this.strict = strict;
    }

    @Override
    public Weight createWeight(IndexSearcher searcher, ScoreMode scoreMode, float boost) {
        return new ConstantScoreWeight(this, boost) {
            @Override
            public ScorerSupplier scorerSupplier(LeafReaderContext context) throws IOException {
                final BinaryDocValues docValues =
                        context.reader().getBinaryDocValues(field);
                if (docValues == null) {
                    return null;
                }
                final RoaringBitmapMatcher matcher = new RoaringBitmapMatcher(
                        docValues, reference, operation, headerBytes, strict, field);
                final DocIdSetIterator iterator =
                        new BitmapIterator(docValues, matcher, context.reader().maxDoc());
                final float score = score();
                return new ScorerSupplier() {
                    @Override
                    public Scorer get(long leadCost) {
                        return new ConstantScoreScorer(score, scoreMode, iterator);
                    }

                    @Override
                    public long cost() {
                        return context.reader().maxDoc();
                    }
                };
            }

            @Override
            public boolean isCacheable(LeafReaderContext context) {
                return true;
            }
        };
    }

    @Override
    public void visit(QueryVisitor visitor) {
        visitor.visitLeaf(this);
    }

    @Override
    public String toString(String defaultField) {
        return "RoaringBitmapQuery(field=" + field
                + ",operation=" + operation
                + ",header_bytes=" + headerBytes
                + ",strict=" + strict + ")";
    }

    @Override
    public boolean equals(Object obj) {
        if (!sameClassAs(obj)) {
            return false;
        }
        RoaringBitmapQuery other = (RoaringBitmapQuery) obj;
        return headerBytes == other.headerBytes
                && strict == other.strict
                && operation == other.operation
                && field.equals(other.field)
                && terms.equals(other.terms);
    }

    @Override
    public int hashCode() {
        return Objects.hash(field, terms, operation, headerBytes, strict);
    }

    private static final class BitmapIterator extends DocIdSetIterator {
        private final BinaryDocValues docValues;
        private final RoaringBitmapMatcher matcher;
        private final long cost;
        private int current = -1;

        BitmapIterator(BinaryDocValues docValues, RoaringBitmapMatcher matcher, long cost) {
            this.docValues = docValues;
            this.matcher = matcher;
            this.cost = cost;
        }

        @Override
        public int docID() {
            return current;
        }

        @Override
        public long cost() {
            return cost;
        }

        @Override
        public int nextDoc() throws IOException {
            return advanceToMatch(docValues.nextDoc());
        }

        @Override
        public int advance(int target) throws IOException {
            if (target <= current) {
                return current;
            }
            return advanceToMatch(docValues.advance(target));
        }

        private int advanceToMatch(int doc) throws IOException {
            while (doc != NO_MORE_DOCS) {
                matcher.setDocument(doc);
                if (matcher.matches()) {
                    current = doc;
                    return doc;
                }
                doc = docValues.nextDoc();
            }
            current = NO_MORE_DOCS;
            return NO_MORE_DOCS;
        }
    }
}
