package com.richasingh.apigateway.gateway.shared.persistence;

import io.r2dbc.spi.Readable;

/**
 * Helpers for reading NOT NULL columns from an R2DBC row.
 *
 * <p>R2DBC returns boxed values; a {@code null} in a column the schema declares NOT NULL means the query and
 * the schema disagree, which must fail loudly instead of silently becoming 0 or {@code false}.
 */
public final class R2dbcRows {

    private R2dbcRows() {
    }

    public static <T> T required(Readable row, String column, Class<T> type) {
        T value = row.get(column, type);
        if (value == null) {
            throw new IllegalStateException("Column '" + column + "' is unexpectedly NULL");
        }
        return value;
    }

    public static int requiredInt(Readable row, String column) {
        return required(row, column, Integer.class);
    }

    /** Reads a SMALLINT column. */
    public static int requiredSmallInt(Readable row, String column) {
        return required(row, column, Short.class);
    }

    public static boolean requiredBoolean(Readable row, String column) {
        return required(row, column, Boolean.class);
    }
}
