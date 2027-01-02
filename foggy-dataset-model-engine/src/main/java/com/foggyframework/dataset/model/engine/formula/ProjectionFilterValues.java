package com.foggyframework.dataset.model.engine.formula;

import com.foggyframework.core.ex.RX;
import com.foggyframework.dataset.db.dialect.DbType;
import com.foggyframework.dataset.db.dialect.FDialect;
import com.foggyframework.dataset.model.i18n.DatasetMessages;
import com.foggyframework.dataset.model.spi.DbAggregation;
import com.foggyframework.dataset.model.spi.DbColumn;
import com.foggyframework.dataset.model.spi.DbColumnType;

import java.math.BigDecimal;

/** Parameter conversion for calculated outputs with no physical column affinity. */
public final class ProjectionFilterValues {
    private ProjectionFilterValues() {}

    public static DbColumnType typeOf(DbColumn column) {
        return typeOf(column.getType(), column.getAggregation());
    }

    public static DbColumnType typeOf(DbColumnType input, DbAggregation aggregation) {
        if (aggregation == DbAggregation.COUNT || aggregation == DbAggregation.COUNT_DISTINCT) {
            return DbColumnType.BIGINT;
        }
        if (aggregation == DbAggregation.AVG || aggregation == DbAggregation.SUM) return DbColumnType.NUMBER;
        return input;
    }

    static boolean isNumeric(DbColumnType type) {
        return type == DbColumnType.INTEGER || type == DbColumnType.BIGINT
                || type == DbColumnType.NUMBER || type == DbColumnType.MONEY;
    }

    public static Object bind(FDialect dialect, DbColumnType type, String field, String op, Object value) {
        // IS NULL / IS NOT NULL use no bound value. Comparisons need a known
        // output type even when the driver would accept the supplied parameter.
        if (type == null || type == DbColumnType.UNKNOWN) {
            throw RX.throwAUserTip("POST_AGGREGATE_SLICE_TYPE_UNKNOWN: cannot compare field '" + field
                    + "' with " + op + ". Use an expression with a known output type.");
        }
        // Text comparisons must not depend on a driver's implicit numeric conversion.
        // The result stage calls this for each scalar, IN member and range endpoint.
        if ((type == DbColumnType.TEXT || type == DbColumnType.STRING)
                && value != null && !(value instanceof String)) {
            throw RX.throwAUserTip("POST_AGGREGATE_SLICE_TYPE_MISMATCH: field '" + field
                    + "' requires a string for " + op + ", got " + value.getClass().getSimpleName() + ".");
        }
        if (!isNumeric(type)) return value;
        if (!(value instanceof String) && !(value instanceof BigDecimal)) return value;
        if ("like".equalsIgnoreCase(op) || "not like".equalsIgnoreCase(op)) return value;
        try {
            BigDecimal numeric = value instanceof BigDecimal bd ? bd : new BigDecimal(value.toString().trim());
            // SQLite JDBC binds BigDecimal as text. An expression has no column affinity
            // to coerce it back to a number, so bind native integer/real parameters.
            if (dialect != null && dialect.getDbType() == DbType.SQLITE) {
                if (numeric.stripTrailingZeros().scale() <= 0) return numeric.longValueExact();
                double real = numeric.doubleValue();
                if (!Double.isFinite(real)) throw new ArithmeticException();
                return real;
            }
            return numeric;
        } catch (NumberFormatException | ArithmeticException e) {
            throw RX.throwAUserTip(DatasetMessages.validationSliceValueFormatInvalid(
                    field, op, value.getClass().getSimpleName()));
        }
    }
}
