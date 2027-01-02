package com.foggyframework.dataset.model.ecommerce;

import com.foggyframework.dataset.model.def.query.request.CalculatedFieldDef;
import com.foggyframework.dataset.model.def.query.request.PostAggregateCalculationDef;
import com.foggyframework.dataset.model.semantic.domain.SemanticQueryRequest;
import com.foggyframework.dataset.model.semantic.domain.SemanticQueryRequest.GroupByItem;
import com.foggyframework.dataset.model.semantic.domain.SemanticQueryRequest.OrderItem;
import com.foggyframework.dataset.model.semantic.domain.SemanticQueryRequest.SliceItem;
import com.foggyframework.dataset.model.semantic.domain.SemanticQueryResponse;
import com.foggyframework.dataset.model.semantic.domain.SemanticRequestContext;
import com.foggyframework.dataset.model.semantic.service.SemanticQueryServiceV3;
import jakarta.annotation.Resource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class PostAggregateMeasureConsistencyTest extends EcommerceTestSupport {
    @Resource private SemanticQueryServiceV3 service;

    private static SemanticQueryRequest query(boolean explicit, boolean total, String alias, String kind) {
        var r = new SemanticQueryRequest();
        var n = new CalculatedFieldDef("n", "SUM(orderPieces)");
        n.setAlias(alias);
        var columns = new ArrayList<>(List.of("warehouse", "SUM(pieces) AS m", "n"));
        var fields = new ArrayList<>(List.of(n));
        if (explicit) {
            String format = kind.toLowerCase(java.util.Locale.ROOT).contains("ratio") ? "ratio" : "value";
            r.setPostAggregateCalculations(List.of(new PostAggregateCalculationDef("v", kind, "n", "grandTotal", format)));
        } else {
            columns.add("v");
            String operation = switch (kind) {
                case "ratioToTotal" -> "ratio_to_total(n)";
                case "rankByMeasure" -> "rank_by(n)";
                case "cumulativeSum" -> "cumulative_sum(n)";
                case "cumulativeRatioToTotal" -> "cumulative_ratio_to_total(n)";
                default -> throw new IllegalArgumentException(kind);
            };
            fields.add(new CalculatedFieldDef("v", operation));
        }
        r.setColumns(columns);
        r.setCalculatedFields(fields);
        r.setGroupBy(List.of(new GroupByItem("warehouse", null)));
        var order = new OrderItem();
        order.setField("warehouse");
        order.setDir("asc");
        r.setOrderBy(List.of(order));
        r.setLimit(10);
        r.setReturnTotal(total);
        return r;
    }

    private SemanticQueryResponse execute(SemanticQueryRequest r) {
        return service.queryModel("RowFormulaMeasurementQuery", r, "execute", SemanticRequestContext.empty());
    }

    private void reject(SemanticQueryRequest r, String code) {
        var error = assertThrows(RuntimeException.class, () -> execute(r));
        assertTrue(error.getMessage().contains(code), error::getMessage);
    }

    private void check(SemanticQueryRequest r, String key, double first, double second) {
        if (!supportsWindowFunctions()) {
            reject(r, "WINDOW_RESULT_STAGE_WINDOW_FUNCTION_UNSUPPORTED");
            return;
        }
        var result = execute(r);
        assertEquals(2, result.getItems().size());
        for (int i = 0; i < 2; i++) {
            var row = result.getItems().get(i);
            assertEquals(i == 0 ? "A" : "B", row.get("warehouse"));
            assertEquals(i == 0 ? 8 : 4, ((Number) row.get(key)).intValue());
            assertEquals(i == 0 ? first : second, ((Number) row.get("v")).doubleValue(), .0001);
            if (!key.equals("n")) assertFalse(row.containsKey("n"));
        }
        if (r.getReturnTotal()) {
            assertEquals(2L, result.getTotal());
            var totals = (Map<?, ?>) result.getTotalData();
            assertEquals(12, ((Number) totals.get(key)).intValue());
            assertNull(totals.get("v"));
            if (!key.equals("n")) assertFalse(totals.containsKey("n"));
        }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void namedAndInlineMeasuresShareTheExplicitContract(boolean total) {
        for (boolean explicit : List.of(false, true)) {
            for (boolean inferred : List.of(false, true)) {
                var named = query(explicit, total, null, "ratioToTotal");
                var inline = query(explicit, total, null, "ratioToTotal");
                inline.getColumns().set(2, "SUM(orderPieces) AS n");
                inline.getCalculatedFields().remove(0);
                for (var r : List.of(named, inline)) {
                    if (inferred) r.setGroupBy(null);
                    check(r, "n", 2d / 3, 1d / 3);
                }
            }
        }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void realOutputAliasIsUsedForAllPostAggregateKinds(boolean explicit) {
        for (boolean total : List.of(false, true)) {
            check(query(explicit, total, "z", "ratioToTotal"), "z", 2d / 3, 1d / 3);
            check(query(explicit, total, "z", "rankByMeasure"), "z", 1, 2);
            check(query(explicit, total, "z", "cumulativeSum"), "z", 8, 12);
            check(query(explicit, total, "z", "cumulativeRatioToTotal"), "z", 2d / 3, 1);
        }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void declarationAloneCannotSatisfyAMeasureReference(boolean explicit) {
        for (boolean total : List.of(false, true)) {
            var r = query(explicit, total, null, "ratioToTotal");
            r.getColumns().remove("n");
            reject(r, "POST_AGGREGATE_MEASURE_NOT_FOUND");
            var scalar = query(explicit, total, null, "ratioToTotal");
            scalar.getCalculatedFields().get(0).setExpression("id+1");
            reject(scalar, "POST_AGGREGATE_MEASURE_NOT_FOUND");
        }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void renamedMeasureWorksAcrossFilteringPagingAndTotal(boolean explicit) {
        var r = query(explicit, true, "z", "ratioToTotal");
        var condition = new SliceItem();
        condition.setField("v");
        condition.setOp(">");
        condition.setValue(.5);
        r.setPostSlice(List.of(condition));
        r.setLimit(1);
        r.getOrderBy().get(0).setField("v");
        if (!supportsWindowFunctions()) {
            reject(r, "WINDOW_RESULT_STAGE_WINDOW_FUNCTION_UNSUPPORTED");
            return;
        }
        var result = execute(r);
        assertEquals(1L, result.getTotal());
        assertEquals("A", result.getItems().get(0).get("warehouse"));
        assertEquals(8, ((Number) ((Map<?, ?>) result.getTotalData()).get("z")).intValue());
    }

    @Test void orderedTextCanUseTheSelectedNamedMeasureAlongsideAnInlineMeasure() {
        var r = query(false, true, "z", "cumulativeSum");
        r.getCalculatedFields().get(1).setExpression("SUM(n) OVER (ORDER BY n DESC)");
        check(r, "z", 8, 12);
    }
}
