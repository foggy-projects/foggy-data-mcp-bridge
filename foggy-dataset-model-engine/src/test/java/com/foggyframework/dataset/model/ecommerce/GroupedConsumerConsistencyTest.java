package com.foggyframework.dataset.model.ecommerce;

import com.foggyframework.dataset.model.def.query.request.CalculatedFieldDef;
import com.foggyframework.dataset.model.def.query.request.WindowOrderDef;
import com.foggyframework.dataset.model.engine.expression.QueryCalculationException;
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

class GroupedConsumerConsistencyTest extends EcommerceTestSupport {
    @Resource private SemanticQueryServiceV3 service;

    private static SemanticQueryRequest query(boolean total, String visible, String formula) {
        var r = new SemanticQueryRequest();
        var columns = new ArrayList<>(List.of("warehouse", "n"));
        if (visible != null) columns.add(visible);
        r.setColumns(columns);
        r.setCalculatedFields(new ArrayList<>(List.of(new CalculatedFieldDef("n", "SUM(orderPieces)"),
                new CalculatedFieldDef("q", formula))));
        r.setGroupBy(List.of(new GroupByItem("warehouse", null)));
        r.setReturnTotal(total);
        r.setLimit(10);
        return r;
    }

    private static SliceItem above(String field, Object value) {
        var filter = new SliceItem();
        filter.setField(field);
        filter.setOp(">");
        filter.setValue(value);
        return filter;
    }

    private static void window(SemanticQueryRequest r, String order, boolean sort) {
        var w = new CalculatedFieldDef("w", "LAG(q)");
        w.setWindowOrderBy(List.of(new WindowOrderDef(order, "asc")));
        r.getCalculatedFields().add(w);
        if (sort) {
            var desc = new OrderItem();
            desc.setField("w");
            desc.setDir("desc");
            desc.setNullLast(true);
            r.setOrderBy(List.of(desc));
        } else {
            r.setPostSlice(List.of(above("w", 1)));
        }
    }

    private SemanticQueryResponse execute(SemanticQueryRequest r) {
        return service.queryModel("RowFormulaMeasurementQuery", r, "execute", SemanticRequestContext.empty());
    }

    private void reject(SemanticQueryRequest r, String field, String chain) {
        var failure = assertThrows(RuntimeException.class, () -> execute(r));
        if ("w".equals(field) && !supportsWindowFunctions()) {
            assertTrue(failure.getMessage().contains("WINDOW_RESULT_STAGE_WINDOW_FUNCTION_UNSUPPORTED"), failure::getMessage);
            return;
        }
        var typed = QueryCalculationException.find(failure);
        assertNotNull(typed, failure::getMessage);
        assertEquals("UNGROUPED_COLUMN", typed.getCode());
        assertEquals(field, typed.getField());
        assertTrue(typed.getMessage().contains(chain), typed::getMessage);
        assertEquals("id", typed.getDetails().get("dependency"));
        assertEquals(false, typed.getDetails().get("safeToAutoRepair"));
        assertTrue(typed.getPath().startsWith("calculatedFields[" + ("w".equals(field) ? 2 : 1) + "]"), typed::getPath);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void explicitAndLiftedHavingCheckTheSameFormula(boolean total) {
        for (boolean lifted : List.of(false, true)) {
            for (String visible : new String[]{"q", null}) {
                var r = query(total, visible, "SUM(orderPieces)+id");
                if (lifted) r.setSlice(List.of(above("q", 6)));
                else r.setHaving(List.of(above("q", 6)));
                reject(r, "q", "q -> id");
            }
        }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void nestedAggregateFiltersValidateBothOperands(boolean lifted) {
        var r = query(true, null, "SUM(orderPieces)+id");
        var group = new SliceItem();
        group.setOr(List.of(above("n", 1), above("n", Map.of("$field", "q"))));
        if (lifted) r.setSlice(List.of(group));
        else r.setHaving(List.of(group));
        reject(r, "q", "q -> id");
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void hiddenWindowInputsMatchVisibleOnes(boolean sort) {
        for (boolean total : List.of(false, true)) {
            for (String visible : new String[]{"w", null}) {
                for (String formula : List.of("id", "id+1", "SUM(orderPieces)+id")) {
                    var r = query(total, visible, formula);
                    window(r, "warehouse", sort);
                    reject(r, "w", "w -> q -> id");
                }
            }
        }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void hiddenOrderAndPartitionKeysMustBeGrouped(boolean sort) {
        for (boolean partition : List.of(false, true)) {
            var r = query(true, null, "SUM(orderPieces)");
            window(r, partition ? "warehouse" : "id", sort);
            if (partition) r.getCalculatedFields().get(2).setPartitionBy(List.of("id"));
            reject(r, "w", "w -> id");
        }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void hiddenAggregateHavingPreservesRowsAndEmptyResults(boolean lifted) {
        for (String visible : new String[]{null, "q"}) {
            for (int threshold : List.of(10, 20)) {
                var r = query(true, visible, "SUM(orderPieces)+MAX(id)");
                if (lifted) r.setSlice(List.of(above("q", threshold)));
                else r.setHaving(List.of(above("q", threshold)));
                var result = execute(r);
                assertEquals(threshold == 10 ? 1L : 0L, result.getTotal());
                assertEquals(threshold == 10 ? 1 : 0, result.getItems().size());
                if (threshold == 10) {
                    var row = result.getItems().get(0);
                    assertEquals("A", row.get("warehouse"));
                    assertEquals(visible != null, row.containsKey("q"));
                    assertEquals(8, ((Number) ((Map<?, ?>) result.getTotalData()).get("n")).intValue());
                }
            }
        }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void validHiddenAggregateWindowKeepsGroupGrain(boolean sort) {
        for (String visible : new String[]{null, "w"}) {
            var r = query(true, visible, "SUM(orderPieces)+MAX(id)");
            window(r, "warehouse", sort);
            r.setLimit(1);
            if (!supportsWindowFunctions()) {
                reject(r, "w", "");
                continue;
            }
            var result = execute(r);
            assertEquals(sort ? 2L : 1L, result.getTotal());
            var row = result.getItems().get(0);
            assertEquals("B", row.get("warehouse"));
            assertFalse(row.containsKey("q"));
            assertEquals(visible != null, row.containsKey("w"));
            if (visible != null) assertEquals(12, ((Number) row.get("w")).intValue());
        }
    }

    @Test void unusedDefinitionsDoNotChangeGrouping() {
        var r = query(true, null, "SUM(orderPieces)+id");
        assertEquals(2L, execute(r).getTotal());
        window(r, "id", false);
        r.setPostSlice(null);
        if (!supportsWindowFunctions()) {
            reject(r, "w", "");
            return;
        }
        var result = execute(r);
        assertEquals(2L, result.getTotal());
        assertEquals(List.of(4, 8), result.getItems().stream()
                .map(row -> ((Number) row.get("n")).intValue()).sorted().toList());
    }
}
