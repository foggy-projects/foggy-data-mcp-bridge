package com.foggyframework.dataset.model.engine.query;

import com.foggyframework.core.ex.RX;
import com.foggyframework.dataset.model.def.query.request.GroupRequestDef;
import com.foggyframework.dataset.model.spi.DbAggregation;
import com.foggyframework.dataset.model.spi.DbColumn;
import com.foggyframework.dataset.model.spi.support.CalculatedDbColumn;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Request-local aggregation choices for scalar columns. Never mutate shared model columns. */
public final class GroupAggregations {
    public static final GroupAggregations EMPTY = new GroupAggregations(Map.of());

    private final Map<String, DbAggregation> overrides;

    private GroupAggregations(Map<String, DbAggregation> overrides) {
        this.overrides = overrides;
    }

    public static GroupAggregations bind(List<GroupRequestDef> groups) {
        if (groups == null || groups.isEmpty()) return EMPTY;
        Map<String, DbAggregation> overrides = new HashMap<>();
        for (GroupRequestDef group : groups) {
            DbAggregation agg;
            if (group.getAgg() == null || group.getAgg().isBlank()) {
                // NONE is an explicit group key. An inferred projection still uses model defaults.
                if (group.isInferred()) continue;
                agg = DbAggregation.NONE;
            } else {
                String name = group.getAgg().toUpperCase(Locale.ROOT);
                agg = "COUNTD".equals(name) ? DbAggregation.COUNT_DISTINCT : DbAggregation.valueOf(name);
                // These are planner/model markers, not user-selectable SQL functions.
                if (agg == DbAggregation.WINDOW || agg == DbAggregation.CUSTOM || agg == DbAggregation.NONE) continue;
            }
            DbAggregation previous = overrides.putIfAbsent(group.getField(), agg);
            if (previous != null && previous != agg) {
                throw RX.throwAUserTip("Conflicting groupBy aggregations for " + group.getField());
            }
        }
        return overrides.isEmpty() ? EMPTY : new GroupAggregations(Map.copyOf(overrides));
    }

    public boolean isGroupKey(DbColumn column) {
        return operation(column) == DbAggregation.NONE;
    }

    public DbAggregation override(DbColumn column) {
        DbAggregation choice = operation(column);
        return choice == DbAggregation.NONE ? null : choice;
    }

    private DbAggregation operation(DbColumn column) {
        if (overrides.isEmpty()) return null;
        DbAggregation override = null;
        // A direct rename preserves the source aggregation. Never follow an arithmetic
        // expression, an aggregate argument or a window dependency back to its inputs.
        while (column != null) {
            DbAggregation agg = column.getName() == null ? null : overrides.get(column.getName());
            if (agg == null && column.getAlias() != null) agg = overrides.get(column.getAlias());
            if (agg != null) {
                if (override != null && override != agg) {
                    throw RX.throwAUserTip("Conflicting groupBy aggregations for " + column.getName());
                }
                override = agg;
            }
            if (!(column instanceof CalculatedDbColumn calculated)
                    || calculated.hasAggregate() || calculated.hasWindow()) break;
            column = calculated.getSqlFragment().getDirectColumn();
        }
        return override;
    }

    public DbAggregation resolve(DbColumn column) {
        DbAggregation agg = operation(column);
        if (agg != null) return agg;
        if (column instanceof CalculatedDbColumn calculated && calculated.getAggregationType() != null) {
            return DbAggregation.valueOf(calculated.getAggregationType().toUpperCase(Locale.ROOT));
        }
        return column.getAggregation();
    }
}
