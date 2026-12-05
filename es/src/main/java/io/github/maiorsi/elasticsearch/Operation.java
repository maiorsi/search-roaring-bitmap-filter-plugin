package io.github.maiorsi.elasticsearch;

import org.roaringbitmap.RoaringBitmap;

import java.util.Arrays;

/**
 * The set operations supported by the roaring bitmap filter script.
 */
enum Operation {
    CONTAINS("@>", "contains"),
    IS_CONTAINED_BY("<@", "is_contained_by"),
    OVERLAP("&&", "overlap"),
    EQUAL("=", "equal"),
    NOT_EQUAL("<>", "not_equal"),
    EMPTY_OR_CONTAINS("=?@>", "empty_or_contains"),
    EMPTY_OR_IS_CONTAINED_BY("=?<@", "empty_or_is_contained_by"),
    EMPTY_OR_OVERLAP("=?&&", "empty_or_overlap"),
    EMPTY_OR_EQUAL("=?=", "empty_or_equal");

    private final String[] aliases;

    Operation(String... aliases) {
        this.aliases = aliases;
    }

    public static Operation fromString(String op) {
        return Arrays.stream(values())
            .filter(v -> Arrays.stream(v.aliases).anyMatch(alias -> alias.equals(op)))
            .findFirst()
            .orElseThrow(() -> new IllegalArgumentException("Invalid operation: " + op));
    }

    /** Canonical form used when the query is serialised back to XContent. */
    String symbol() {
        return aliases[0];
    }

    boolean matches(RoaringBitmap doc, RoaringBitmap ref) {
        return switch (this) {
            case CONTAINS -> doc.contains(ref);
            case IS_CONTAINED_BY -> ref.contains(doc);
            case OVERLAP -> RoaringBitmap.intersects(doc, ref);
            case EQUAL -> doc.equals(ref);
            case NOT_EQUAL -> !doc.equals(ref);
            case EMPTY_OR_CONTAINS -> doc.isEmpty() || doc.contains(ref);
            case EMPTY_OR_IS_CONTAINED_BY -> doc.isEmpty() || ref.contains(doc);
            case EMPTY_OR_OVERLAP -> doc.isEmpty() || RoaringBitmap.intersects(doc, ref);
            case EMPTY_OR_EQUAL -> doc.isEmpty() || doc.equals(ref);
        };
    }
}
