package com.foggyframework.dataset.model.engine.total;

import com.foggyframework.dataset.model.engine.query.JdbcQuery;
import com.foggyframework.dataset.model.engine.query.SimpleSqlJdbcQueryVisitor;
import com.foggyframework.dataset.model.spi.DbAggregation;
import com.foggyframework.dataset.model.spi.DbColumn;

import java.math.BigDecimal;
import java.math.MathContext;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Per-execution AVG states. Never add internal columns to public projections or cached rows. */
public final class SubtotalAverages {
    private record Weight(BigDecimal sum, long count) {}

    private final List<TotalDataAggregatePlan.AggregateStateSpec> states = new ArrayList<>();
    private final Map<String, IdentityHashMap<Map<?, ?>, Weight>> byField = new LinkedHashMap<>();

    public boolean isEmpty() {
        return states.isEmpty();
    }

    public void render(JdbcQuery query, TotalDataAggregatePlan plan, SimpleSqlJdbcQueryVisitor visitor) {
        List<DbColumn> original = query.getSelect().getColumns();
        List<DbColumn> projected = new ArrayList<>(original);
        appendStates(original, projected, plan, visitor.getValues());
        try {
            query.getSelect().setColumns(projected);
            query.accept(visitor);
        } finally {
            query.getSelect().setColumns(original);
        }
    }

    /** Add the same per-row weights to a plain SELECT or to the base of a result-stage graph. */
    public void appendStates(List<DbColumn> original, List<DbColumn> projected,
                             TotalDataAggregatePlan plan, List<Object> params) {
        AggregateStateColumnFactory factory = new AggregateStateColumnFactory();
        for (var state : plan.getStates()) {
            if (state.aggregation() != DbAggregation.AVG) continue;
            String alias = state.leafId().ownerAlias();
            // A composite expression containing an AVG is not itself an average.
            if (original.stream().noneMatch(c -> alias.equals(c.getAlias())
                    && TotalDataAggregatePlanFactory.projectionAggregation(c) == DbAggregation.AVG)) continue;
            states.add(state);
            byField.put(alias, new IdentityHashMap<>());
            factory.append(projected, state, params);
        }
    }

    public boolean isWeightAlias(String alias) {
        return states.stream().anyMatch(s -> alias.equals(s.sumAlias()) || alias.equals(s.countAlias()));
    }

    /** Extract before formatting. Row identity survives sorting and changes to visible fields. */
    public void capture(List<Map<String, Object>> rows) {
        for (var state : states) {
            var weights = byField.get(state.leafId().ownerAlias());
            for (var row : rows) {
                Object sum = row.remove(state.sumAlias());
                Object count = row.remove(state.countAlias());
                if (count instanceof Number n) {
                    weights.put(row, new Weight(sum == null ? BigDecimal.ZERO : new BigDecimal(sum.toString()),
                            n.longValue()));
                }
            }
        }
    }

    public BigDecimal average(List<Map<String, Object>> rows, String alias) {
        var weights = byField.get(alias);
        if (weights == null) return null;
        BigDecimal sum = BigDecimal.ZERO;
        long count = 0;
        for (var row : rows) {
            Weight weight = weights.get(row);
            if (weight == null) return null;
            sum = sum.add(weight.sum());
            count += weight.count();
        }
        return count == 0 ? null : sum.divide(BigDecimal.valueOf(count), MathContext.DECIMAL128);
    }
}
