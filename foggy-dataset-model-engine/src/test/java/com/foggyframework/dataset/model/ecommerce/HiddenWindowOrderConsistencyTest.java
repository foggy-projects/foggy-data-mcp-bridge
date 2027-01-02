package com.foggyframework.dataset.model.ecommerce;

import com.foggyframework.dataset.model.def.query.request.CalculatedFieldDef;
import com.foggyframework.dataset.model.def.query.request.WindowOrderDef;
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

class HiddenWindowOrderConsistencyTest extends EcommerceTestSupport {
    @Resource private SemanticQueryServiceV3 service;

    private static OrderItem order(String field, String dir) {
        var order = new OrderItem();
        order.setField(field);
        order.setDir(dir);
        return order;
    }

    private static SemanticQueryRequest query(boolean grouped, boolean visible, boolean total, int start) {
        var r = new SemanticQueryRequest();
        var columns = new ArrayList<>(List.of("warehouse", grouped ? "SUM(orderPieces) AS n" : "id"));
        if (visible) columns.add("w");
        r.setColumns(columns);
        if (grouped) r.setGroupBy(List.of(new GroupByItem("warehouse", null)));
        String key = grouped ? "warehouse" : "id";
        var w = new CalculatedFieldDef("w", "ROW_NUMBER()");
        w.setWindowOrderBy(List.of(new WindowOrderDef(key, "asc")));
        r.setCalculatedFields(List.of(w));
        r.setOrderBy(List.of(order("w", "desc")));
        r.setStart(start);
        r.setLimit(1);
        r.setReturnTotal(total);
        return r;
    }

    private SemanticQueryResponse execute(SemanticQueryRequest r) {
        return service.queryModel("RowFormulaMeasurementQuery", r, "execute", SemanticRequestContext.empty());
    }

    private void check(SemanticQueryRequest r, boolean visible, boolean total, String warehouse, int id) {
        if (!supportsWindowFunctions()) {
            var error = assertThrows(RuntimeException.class, () -> execute(r));
            assertTrue(error.getMessage().contains("WINDOW_RESULT_STAGE_WINDOW_FUNCTION_UNSUPPORTED"), error::getMessage);
            return;
        }
        boolean grouped = id == 0;
        var result = execute(r);
        assertEquals(warehouse == null ? 0 : 1, result.getItems().size());
        if (warehouse != null) {
            var row = result.getItems().get(0);
            assertEquals(warehouse, row.get("warehouse"));
            assertEquals(visible, row.containsKey("w"));
            if (!grouped) assertEquals(id, ((Number) row.get("id")).intValue());
        }
        if (total) {
            assertEquals(grouped ? 2L : 4L, result.getTotal());
            if (grouped) {
                var totals = (Map<?, ?>) result.getTotalData();
                assertEquals(12, ((Number) totals.get("n")).intValue());
                if (!visible) assertFalse(totals.containsKey("w"));
            }
        }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void groupedOrderMatchesVisibleAndFilteredControls(boolean total) {
        check(query(true, true, total, 0), true, total, "B", 0);
        var filtered = query(true, false, total, 0);
        var positive = new SliceItem();
        positive.setField("w");
        positive.setOp(">");
        positive.setValue(0);
        filtered.setPostSlice(List.of(positive));
        check(filtered, false, total, "B", 0);
        check(query(true, false, total, 0), false, total, "B", 0);
        check(query(true, false, total, 1), false, total, "A", 0);
        check(query(true, false, total, 2), false, total, null, 0);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void detailAndMultipleOrdersKeepTheirPrecedence(boolean total) {
        for (boolean visible : List.of(true, false)) {
            check(query(false, visible, total, 0), visible, total, "A", 4);
            var withTieBreaker = query(false, visible, total, 0);
            withTieBreaker.setOrderBy(List.of(order("w", "desc"), order("id", "asc")));
            check(withTieBreaker, visible, total, "A", 4);
            var r = query(false, visible, total, 1);
            r.setOrderBy(List.of(order("warehouse", "asc"), order("w", "desc"), order("id", "asc")));
            check(r, visible, total, "A", 2);
        }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void nullableWindowHonorsExplicitNullOrdering(boolean first) {
        for (boolean visible : List.of(true, false)) {
            var r = query(true, visible, true, 0);
            var lag = new CalculatedFieldDef("w", "LAG(warehouse)");
            lag.setWindowOrderBy(List.of(new WindowOrderDef("warehouse", "asc")));
            r.setCalculatedFields(List.of(lag));
            r.getOrderBy().get(0).setNullFirst(first);
            r.getOrderBy().get(0).setNullLast(!first);
            check(r, visible, true, first ? "A" : "B", 0);
        }
    }

    @Test void distinctStillRequiresTheSortColumn() {
        var r = query(false, false, false, 0);
        r.setDistinct(true);
        var error = assertThrows(RuntimeException.class, () -> execute(r));
        // Unsupported dialects reject window definitions before order binding.
        String expected = supportsWindowFunctions() ? "DISTINCT_ORDER_BY_NOT_SELECTED"
                : "WINDOW_RESULT_STAGE_WINDOW_FUNCTION_UNSUPPORTED";
        assertTrue(error.getMessage().contains(expected), error::getMessage);
    }
}
