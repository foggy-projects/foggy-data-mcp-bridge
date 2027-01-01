package com.foggyframework.dataset.model.engine.total;

import com.foggyframework.dataset.db.dialect.DbType;
import com.foggyframework.dataset.db.dialect.FDialect;
import com.foggyframework.dataset.model.spi.DbColumnType;

/** Dialect boundary for null-safe, non-integer totalData ratios. */
public final class TotalDataSqlDialect {
    private TotalDataSqlDialect() {
    }

    /** SQL Server truncates AVG(int) before a cast of the result could recover the fraction. */
    public static String averageInput(FDialect dialect, String source, DbColumnType type) {
        if (dialect != null && dialect.getDbType() == DbType.SQLSERVER
                && (type == DbColumnType.INTEGER || type == DbColumnType.BIGINT)) {
            return "CAST((" + source + ") AS DECIMAL(38,12))";
        }
        return source;
    }

    public static String safeRatio(FDialect dialect, String numerator, String denominator) {
        return renderRatio(dialect, numerator, denominator, DbColumnType.NUMBER);
    }

    public static String renderRatio(FDialect dialect,
                                     String numerator,
                                     String denominator,
                                     DbColumnType resultType) {
        if (dialect == null) {
            dialect = FDialect.MYSQL_DIALECT;
        }
        if (!isNumeric(resultType)) {
            throw new IllegalArgumentException(
                    "totalData ratio requires a numeric result type: " + resultType);
        }
        return switch (dialect.getDbType()) {
            case SQLITE -> "(CAST((" + numerator + ") AS REAL) / NULLIF(("
                    + denominator + "), 0))";
            case POSTGRESQL -> "(CAST((" + numerator + ") AS NUMERIC) / NULLIF(("
                    + denominator + "), 0))";
            // Two DECIMAL(38,10) operands reduce SQL Server's quotient to scale 6.
            case SQLSERVER -> "(1.0 * (" + numerator + ") / NULLIF((" + denominator + "), 0))";
            case MYSQL -> "(CAST((" + numerator + ") AS DECIMAL(65,30)) / NULLIF(("
                    + denominator + "), 0))";
            default -> "(1.0 * (" + numerator + ") / NULLIF((" + denominator + "), 0))";
        };
    }

    private static boolean isNumeric(DbColumnType type) {
        return type == DbColumnType.NUMBER
                || type == DbColumnType.MONEY
                || type == DbColumnType.INTEGER
                || type == DbColumnType.BIGINT;
    }
}
