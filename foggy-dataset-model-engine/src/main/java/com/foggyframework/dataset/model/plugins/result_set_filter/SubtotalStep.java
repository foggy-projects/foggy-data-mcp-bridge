package com.foggyframework.dataset.model.plugins.result_set_filter;

import com.foggyframework.dataset.model.def.query.request.CalculatedFieldDef;
import com.foggyframework.dataset.model.def.query.request.DbQueryRequestDef;
import com.foggyframework.dataset.model.def.query.request.GroupRequestDef;
import com.foggyframework.dataset.model.engine.JdbcModelQueryEngine;
import com.foggyframework.dataset.model.engine.total.SubtotalAverages;
import com.foggyframework.dataset.model.engine.total.TotalDataAggregatePlanFactory;
import com.foggyframework.dataset.model.i18n.DatasetMessages;
import com.foggyframework.dataset.model.impl.query.QueryFieldBindings;
import com.foggyframework.dataset.model.spi.DbAggregation;
import com.foggyframework.dataset.model.spi.support.CalculatedDbColumn;

import lombok.extern.slf4j.Slf4j;

import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.*;

/**
 * 分组小计与总计行追加步骤
 *
 * <p>当查询请求启用 {@code withSubtotals=true} 时，在聚合查询结果中：
 * <ul>
 *   <li>按第一维度分组，在每组末尾追加小计行</li>
 *   <li>在所有数据末尾追加总计行</li>
 *   <li>通过 {@code _rowType} 字段标记行类型：data / subtotal / grandTotal</li>
 * </ul>
 *
 * <p>仅对有 groupBy 且包含至少两个维度的聚合查询生效。
 * 单维度分组时仅追加总计行。
 *
 * @author foggy-framework
 * @since 8.2.0
 */
@Slf4j
@Component
public class SubtotalStep implements DataSetResultStep {

    @Override
    public boolean composeResultProcessingIsIdentity(ModelResultContext context) {
        return context != null && context.getRequest() != null && context.getRequest().getParam() != null
                && !context.getRequest().getParam().isWithSubtotals();
    }

    @Override
    public boolean pivotResultProcessingIsIdentity(ModelResultContext context) {
        return true;
    }

    @Override
    public java.util.Optional<String> pivotCacheScope(ModelResultContext context) {
        return java.util.Optional.of("engine-governed-v1");
    }

    private static final String ROW_TYPE_FIELD = "_rowType";
    private static final String ROW_TYPE_DATA = "data";
    private static final String ROW_TYPE_SUBTOTAL = "subtotal";
    private static final String ROW_TYPE_GRAND_TOTAL = "grandTotal";

    @Override
    public int process(ModelResultContext ctx) {
        DbQueryRequestDef requestDef = ctx.getRequest().getParam();

        // 前置检查：未启用、无 groupBy、无数据 → 跳过
        if (!requestDef.isWithSubtotals()) {
            return CONTINUE;
        }
        if (!requestDef.hasGroupBy()) {
            return CONTINUE;
        }
        if (ctx.getPagingResult() == null || ctx.getPagingResult().isEmpty()) {
            return CONTINUE;
        }

        try {
            appendSubtotals(ctx, requestDef);
        } catch (Exception e) {
            log.warn("SubtotalStep 处理失败，跳过小计生成: {}", e.getMessage());
            // 非致命错误，不影响原始查询结果
        }

        return CONTINUE;
    }

    @Override
    public int processOrder() {
        // DataSetResultStep 使用小值优先；小计在大部分后处理之后执行
        return 200;
    }

    /** Pagination describes the underlying data, independent of presentation rows. */
    public static int dataRowCount(DbQueryRequestDef request, List<?> items) {
        if (request == null || !request.isWithSubtotals() || !request.hasGroupBy()) return items.size();
        int count = items.size();
        for (Object item : items) {
            if (item instanceof Map<?, ?> row && (ROW_TYPE_SUBTOTAL.equals(row.get(ROW_TYPE_FIELD))
                    || ROW_TYPE_GRAND_TOTAL.equals(row.get(ROW_TYPE_FIELD)))) count--;
        }
        return count;
    }

    private record Measure(String operation, boolean negated) {
        Measure(String operation) {
            this(operation, false);
        }
    }

    @SuppressWarnings("unchecked")
    private void appendSubtotals(ModelResultContext ctx, DbQueryRequestDef request) {
        List<String> dimensions = new ArrayList<>();
        Map<String, Measure> measures = new LinkedHashMap<>();
        var query = ctx.getQuery();
        if (query != null && query.getSelect() != null) {
            // Use the actual SQL projection, including model defaults and explicit overrides.
            Set<String> grouped = new LinkedHashSet<>();
            if (query.getGroup() != null) {
                for (var group : query.getGroup().getGroups()) {
                    var column = group.getAggColumn();
                    if (column.getGroupByName() != null) grouped.add(column.getAlias());
                }
            }
            for (var column : query.getSelect().getColumns()) {
                DbAggregation agg = TotalDataAggregatePlanFactory.projectionAggregation(column);
                if (agg != DbAggregation.NONE && agg != DbAggregation.WINDOW) {
                    boolean negated = column instanceof CalculatedDbColumn calc && calc.hasAggregate()
                            && calc.getSqlFragment().getTotalExpression() != null
                            && calc.getSqlFragment().getTotalExpression().isNegatedProjection();
                    measures.put(column.getAlias(), new Measure(agg.name(), negated));
                } else if (column instanceof CalculatedDbColumn calc && calc.hasAggregate() && !calc.hasWindow()) {
                    // A composite metric can use totalData but cannot be summed across result rows.
                    measures.put(column.getAlias(), new Measure("CUSTOM"));
                }
            }
            // Keep the first requested dimension even when SELECT is ordered differently.
            Map<String, String> renamedDimensions = new HashMap<>();
            if (request.getCalculatedFields() != null) {
                for (var field : request.getCalculatedFields()) {
                    if (field.getOrigin() == CalculatedFieldDef.Origin.PLAIN_ALIAS && grouped.contains(field.getName())) {
                        renamedDimensions.putIfAbsent(field.getExpression(), field.getName());
                    }
                }
            }
            for (GroupRequestDef group : request.getGroupBy()) {
                String alias = QueryFieldBindings.outputName(ctx.getQueryModel(), group.getField(), request.getCalculatedFields());
                if (!grouped.contains(alias)) alias = renamedDimensions.getOrDefault(group.getField(), alias);
                if (grouped.remove(alias)) dimensions.add(alias);
            }
            dimensions.addAll(grouped);
        } else {
            // Non-JDBC result providers may only supply the request metadata.
            for (GroupRequestDef group : request.getGroupBy()) {
                if (group.getAgg() == null || group.getAgg().isBlank()) dimensions.add(group.getField());
                else measures.put(group.getField(), new Measure(group.getAgg().toUpperCase(Locale.ROOT)));
            }
            if (ctx.getParsedInlineExpressions() != null && ctx.getParsedInlineExpressions().getColumnAggregations() != null) {
                ctx.getParsedInlineExpressions().getColumnAggregations().forEach((name, agg) ->
                        measures.putIfAbsent(name, new Measure(agg.toUpperCase(Locale.ROOT))));
                dimensions.removeAll(measures.keySet());
            }
        }
        if (measures.isEmpty()) return;

        SubtotalAverages averages = ctx.getQueryResult() != null
                && ctx.getQueryResult().getQueryEngine() instanceof JdbcModelQueryEngine engine
                ? engine.getSubtotalAverages() : null;
        List<Map<String, Object>> items = ctx.getPagingResult().getItems();
        List<Map<String, Object>> result = new ArrayList<>(items.size() + 1);
        String primary = dimensions.isEmpty() ? null : dimensions.get(0);
        Map<Object, List<Map<String, Object>>> groups = new HashMap<>();
        if (dimensions.size() >= 2) {
            for (var row : items) {
                groups.computeIfAbsent(row.get(primary), ignored -> new ArrayList<>()).add(row);
            }
        }
        String label = DatasetMessages.getMessage("subtotal.sub.total");
        for (var row : items) {
            var display = new LinkedHashMap<>(row);
            display.put(ROW_TYPE_FIELD, ROW_TYPE_DATA);
            result.add(display);
            if (groups.isEmpty()) continue;
            Object key = row.get(primary);
            var group = groups.get(key);
            // ORDER BY may interleave groups. Emit exactly once, at the last occurrence.
            if (group.get(group.size() - 1) == row) {
                var subtotal = buildAggregateRow(group, measures, averages, null, ROW_TYPE_SUBTOTAL);
                subtotal.put(primary, key);
                for (int i = 1; i < dimensions.size(); i++) subtotal.put(dimensions.get(i), label);
                result.add(subtotal);
            }
        }

        Map<?, ?> totals = ctx.getPagingResult().getTotalData() instanceof Map<?, ?> map ? map : null;
        var grand = buildAggregateRow(items, measures, averages, totals, ROW_TYPE_GRAND_TOTAL);
        if (primary != null) {
            grand.put(primary, DatasetMessages.getMessage("subtotal.grand.total"));
            for (int i = 1; i < dimensions.size(); i++) grand.put(dimensions.get(i), "");
        }
        result.add(grand);
        ctx.getPagingResult().setItems(result);
    }

    private Map<String, Object> buildAggregateRow(List<Map<String, Object>> rows, Map<String, Measure> measures,
                                                   SubtotalAverages averages, Map<?, ?> totals, String rowType) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put(ROW_TYPE_FIELD, rowType);
        measures.forEach((field, measure) -> {
            // Explicit null is authoritative too, e.g. AVG over entirely null inputs.
            Object value = totals != null && totals.containsKey(field) ? totals.get(field)
                    : switch (measure.operation()) {
                        case "SUM", "COUNT" -> sumValues(rows, field);
                        // Display rows are already signed, so -MAX(x) merges as MIN(-x).
                        case "MIN" -> extremum(rows, field, measure.negated());
                        case "MAX", "PK" -> extremum(rows, field, !measure.negated());
                        case "AVG" -> {
                            if (rows.size() == 1) yield rows.get(0).get(field);
                            // Hidden SUM/COUNT states are for the argument before the outer sign.
                            BigDecimal avg = averages == null ? null : averages.average(rows, field);
                            yield avg != null && measure.negated() ? avg.negate() : avg;
                        }
                        // DISTINCT counts and composite formulas are not additive.
                        default -> rows.size() == 1 ? rows.get(0).get(field) : null;
                    };
            result.put(field, value);
        });
        return result;
    }

    private Object sumValues(List<Map<String, Object>> rows, String field) {
        BigDecimal sum = BigDecimal.ZERO;
        boolean hasValue = false;
        for (Map<String, Object> row : rows) {
            Number val = toNumber(row.get(field));
            if (val != null) {
                sum = sum.add(toBigDecimal(val));
                hasValue = true;
            }
        }
        return hasValue ? formatNumber(sum) : null;
    }

    /** Page-only fallback. Database-provided totals always win, including explicit nulls. */
    @SuppressWarnings("unchecked")
    private Object extremum(List<Map<String, Object>> rows, String field, boolean maximum) {
        Object best = null;
        for (var row : rows) {
            Object value = row.get(field);
            if (value == null) continue;
            if (best == null) {
                best = value;
                continue;
            }
            int comparison;
            if (value instanceof Number n && best instanceof Number b) {
                comparison = toBigDecimal(n).compareTo(toBigDecimal(b));
            } else if (value instanceof Comparable<?> comparable && value.getClass() == best.getClass()) {
                comparison = ((Comparable<Object>) comparable).compareTo(best);
            } else {
                return null;
            }
            if (maximum ? comparison > 0 : comparison < 0) best = value;
        }
        return best instanceof Number n ? formatNumber(toBigDecimal(n)) : best;
    }

    private Number toNumber(Object val) {
        if (val instanceof Number) {
            return (Number) val;
        }
        return null;
    }

    private BigDecimal toBigDecimal(Number val) {
        if (val instanceof BigDecimal) {
            return (BigDecimal) val;
        }
        if (val instanceof Long || val instanceof Integer) {
            return BigDecimal.valueOf(val.longValue());
        }
        return BigDecimal.valueOf(val.doubleValue());
    }

    /**
     * 格式化数字：整数返回 Long，小数返回 BigDecimal（保留原精度）
     */
    private Object formatNumber(BigDecimal bd) {
        if (bd.stripTrailingZeros().scale() <= 0) {
            try {
                return bd.longValueExact();
            } catch (ArithmeticException e) {
                return bd;
            }
        }
        return bd;
    }
}
