package com.foggyframework.dataset.model.engine.query;

import com.foggyframework.dataset.model.engine.formula.ProjectionFilterValues;
import com.foggyframework.dataset.model.spi.DbAggregation;
import com.foggyframework.dataset.model.spi.DbColumn;
import com.foggyframework.dataset.model.spi.DbColumnType;
import com.foggyframework.dataset.model.spi.support.CalculatedDbColumn;

import java.util.Locale;

/**
 * One occurrence of a column in the current request. Identity belongs to the
 * occurrence, not its name or its direct source. Never attach this to a model.
 */
public final class ProjectionBinding {
    public enum Use { DETAIL_SELECT, GROUPED_SELECT, REFERENCE }
    public enum Stage { ROW, GROUP_KEY, CONSTANT, AGGREGATE, WINDOW }

    private final DbColumn column;
    private final DbColumn source;
    private final DbAggregation requested;
    private final boolean inferred;
    private final Use use;

    ProjectionBinding(DbColumn column, DbColumn source, DbAggregation requested, boolean inferred, Use use) {
        this.column = column;
        this.source = source;
        this.requested = requested;
        this.inferred = inferred;
        this.use = use;
    }

    public DbColumn column() { return column; }
    public DbColumn source() { return source; }
    public boolean selected() { return use != Use.REFERENCE; }
    public boolean inferred() { return inferred && requested == null; }
    public boolean explicitKey() { return requested == DbAggregation.NONE; }
    public DbAggregation override() { return explicitKey() ? null : requested; }
    public DbColumnType inputType() { return column.getType(); }

    public boolean alreadyAggregated() {
        return column instanceof CalculatedDbColumn calc && calc.hasAggregate();
    }

    public boolean window() {
        return column instanceof CalculatedDbColumn calc && calc.hasWindow();
    }

    public boolean hasDeclaredOperation() {
        return column instanceof CalculatedDbColumn calc && !calc.hasWindow() && calc.getAggregationType() != null;
    }

    public boolean modelMeasure() {
        return column.isMeasure() && column.getAggregation() != null && column.getAggregation() != DbAggregation.NONE;
    }

    /** Operation for a grouped scalar, including an inherited model default. */
    public DbAggregation operation() {
        if (requested != null) return requested;
        if (column instanceof CalculatedDbColumn calc && calc.getAggregationType() != null) {
            return DbAggregation.valueOf(calc.getAggregationType().toUpperCase(Locale.ROOT));
        }
        return column.getAggregation();
    }

    public Stage stage() {
        if (window()) return Stage.WINDOW;
        if (alreadyAggregated()) return Stage.AGGREGATE;
        if (use == Use.DETAIL_SELECT) return Stage.ROW;
        DbAggregation op = operation();
        if (op == DbAggregation.WINDOW) return Stage.WINDOW;
        if (op != null && op != DbAggregation.NONE) return Stage.AGGREGATE;
        return column instanceof CalculatedDbColumn calc && calc.getSqlFragment().isConstant()
                ? Stage.CONSTANT : Stage.GROUP_KEY;
    }

    public DbColumnType outputType() {
        return stage() == Stage.AGGREGATE && !alreadyAggregated()
                ? ProjectionFilterValues.typeOf(inputType(), operation()) : inputType();
    }

    /** Existing HAVING rules handle already compiled aggregate expressions separately. */
    public boolean modelMeasureCondition() {
        if (explicitKey() || alreadyAggregated() || window()) return false;
        return override() != null || (modelMeasure() && column.getAggregation() != DbAggregation.WINDOW);
    }

    /** Scalar references can lift measures. Aggregate arguments always consume row values. */
    public DbAggregation formulaOperation() {
        if (explicitKey() || window() || alreadyAggregated()) return null;
        if (override() != null) return override();
        if (hasDeclaredOperation()) {
            try {
                DbAggregation declared = operation();
                if (declared != DbAggregation.NONE && declared != DbAggregation.WINDOW) return declared;
            } catch (IllegalArgumentException ignored) {
                // Formula references historically fall back to model metadata for non-enum hints.
            }
        }
        return modelMeasure() ? column.getAggregation() : null;
    }
}
