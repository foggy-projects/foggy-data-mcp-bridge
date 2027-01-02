package com.foggyframework.dataset.model.engine.query;

import com.foggyframework.core.ex.RX;
import com.foggyframework.dataset.model.def.query.request.GroupRequestDef;
import com.foggyframework.dataset.model.spi.DbAggregation;
import com.foggyframework.dataset.model.spi.DbColumn;
import com.foggyframework.dataset.model.spi.support.CalculatedDbColumn;

import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Request-local aggregation choices for scalar columns. Never mutate shared model columns. */
public final class GroupAggregations {
    public static final GroupAggregations EMPTY = new GroupAggregations(Map.of(), Set.of());

    private final Map<String, DbAggregation> overrides;
    private final Set<String> inferred;

    private GroupAggregations(Map<String, DbAggregation> overrides, Set<String> inferred) {
        this.overrides = overrides;
        this.inferred = inferred;
    }

    public static GroupAggregations bind(List<GroupRequestDef> groups) {
        if (groups == null || groups.isEmpty()) return EMPTY;
        Map<String, DbAggregation> overrides = new HashMap<>();
        Set<String> inferred = new HashSet<>();
        for (GroupRequestDef group : groups) {
            DbAggregation agg;
            if (group.getAgg() == null || group.getAgg().isBlank()) {
                // NONE is an explicit group key. An inferred projection still uses model defaults.
                if (group.isInferred()) {
                    if (group.getField() != null) inferred.add(group.getField());
                    continue;
                }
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
        return overrides.isEmpty() && inferred.isEmpty() ? EMPTY
                : new GroupAggregations(Map.copyOf(overrides), Set.copyOf(inferred));
    }

    public boolean isGroupKey(DbColumn column) {
        return column != null && projection(column).explicitKey();
    }

    public boolean declaresGroupKey(String field) {
        return field != null && overrides.get(field) == DbAggregation.NONE;
    }

    public DbAggregation override(DbColumn column) {
        return column == null ? null : projection(column).override();
    }

    public DbAggregation resolve(DbColumn column) {
        return projection(column).operation();
    }

    /** Bind one occurrence. Sibling renames can have different choices for the same source. */
    public ProjectionBinding projection(DbColumn column) {
        return bindColumn(column, ProjectionBinding.Use.REFERENCE);
    }

    public List<ProjectionBinding> select(List<DbColumn> columns, boolean grouped) {
        var use = grouped ? ProjectionBinding.Use.GROUPED_SELECT : ProjectionBinding.Use.DETAIL_SELECT;
        return columns.stream().map(column -> bindColumn(column, use)).toList();
    }

    private ProjectionBinding bindColumn(DbColumn column, ProjectionBinding.Use use) {
        Objects.requireNonNull(column, "column");
        DbColumn source = column;
        DbAggregation override = null;
        boolean inferredProjection = false;
        IdentityHashMap<DbColumn, Boolean> visited = null;
        // A direct rename preserves the source aggregation. Never follow an arithmetic
        // expression, an aggregate argument or a window dependency back to its inputs.
        while (true) {
            if (!overrides.isEmpty() || !inferred.isEmpty()) {
                String name = source.getName();
                String alias = source.getAlias();
                DbAggregation agg = name == null ? null : overrides.get(name);
                if (agg == null && alias != null) agg = overrides.get(alias);
                inferredProjection |= (name != null && inferred.contains(name)) || (alias != null && inferred.contains(alias));
                if (agg != null) {
                    if (override != null && override != agg) {
                        throw RX.throwAUserTip("Conflicting groupBy aggregations for " + name);
                    }
                    override = agg;
                }
            }
            if (!(source instanceof CalculatedDbColumn calculated)
                    || calculated.hasAggregate() || calculated.hasWindow()
                    || calculated.getSqlFragment().getDirectColumn() == null) break;
            DbColumn next = calculated.getSqlFragment().getDirectColumn();
            if (source != column && visited == null) visited = new IdentityHashMap<>();
            if (next == column || (visited != null && visited.put(source, Boolean.TRUE) != null)) {
                throw RX.throwAUserTip("Cyclic projection alias for " + source.getName());
            }
            source = next;
        }
        return new ProjectionBinding(column, source, override, inferredProjection, use);
    }
}
