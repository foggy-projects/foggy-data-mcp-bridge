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
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class WindowInputConsistencyTest extends EcommerceTestSupport {
    @Resource private SemanticQueryServiceV3 service;

    private static CalculatedFieldDef lag(String name, String field) {
        var previous = new CalculatedFieldDef(name, "LAG(" + field + ")");
        previous.setWindowOrderBy(List.of(new WindowOrderDef("warehouse", "asc")));
        return previous;
    }

    private static SemanticQueryRequest query(String operation, boolean visible, boolean total) {
        var r = new SemanticQueryRequest();
        r.setColumns(new ArrayList<>(visible ? List.of("warehouse", "n", "prev") : List.of("warehouse", "prev")));
        r.setGroupBy(List.of(new GroupByItem("warehouse", null)));
        r.setCalculatedFields(List.of(new CalculatedFieldDef("n", operation + "(orderPieces)"), lag("prev", "n")));
        var order = new OrderItem();
        order.setField("warehouse");
        order.setDir("asc");
        r.setOrderBy(List.of(order));
        r.setReturnTotal(total);
        r.setLimit(20);
        return r;
    }

    private SemanticQueryResponse execute(SemanticQueryRequest request) {
        return service.queryModel("RowFormulaMeasurementQuery", request, "execute", SemanticRequestContext.empty());
    }

    private boolean unsupported(SemanticQueryRequest r) {
        if (supportsWindowFunctions()) return false;
        var error = assertThrows(RuntimeException.class, () -> execute(r));
        assertTrue(error.getMessage().contains("WINDOW_RESULT_STAGE_WINDOW_FUNCTION_UNSUPPORTED"), error::getMessage);
        return true;
    }

    private static double value(Map<String, Object> row, String field) {
        return assertInstanceOf(Number.class, row.get(field)).doubleValue();
    }

    @ParameterizedTest
    @CsvSource({"SUM,8", "MAX,4", "AVG,2.666666666666667"})
    void hidingAnAggregateOnlyChangesThePublicProjection(String op, double expected) {
        for (boolean total : List.of(false, true)) {
            var visible = query(op, true, total);
            var hidden = query(op, false, total);
            if (unsupported(hidden)) {
                unsupported(visible);
                continue;
            }
            var control = execute(visible);
            var result = execute(hidden);
            assertEquals(2, control.getItems().size());
            assertEquals(2, result.getItems().size());
            assertEquals(expected, value(control.getItems().get(0), "n"), 1e-4);
            for (int i = 0; i < 2; i++) {
                var row = result.getItems().get(i);
                assertEquals(Set.of("warehouse", "prev"), row.keySet());
                assertEquals(i == 0 ? "A" : "B", row.get("warehouse"));
                assertEquals(control.getItems().get(i).get("prev"), row.get("prev"));
            }
            assertNull(result.getItems().get(0).get("prev"));
            assertEquals(expected, value(result.getItems().get(1), "prev"), 1e-4);
            if (total) {
                assertEquals(2L, result.getTotal());
                assertFalse(((Map<?, ?>) result.getTotalData()).containsKey("n"));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void siblingInputsAndRepeatedReferencesKeepTheirOwnOperations(boolean showSum) {
        var r = query("SUM", showSum, true);
        r.getColumns().addAll(List.of("previousMax", "again"));
        r.setCalculatedFields(List.of(new CalculatedFieldDef("n", "SUM(orderPieces)"),
                new CalculatedFieldDef("m", "MAX(orderPieces)"), lag("prev", "n"),
                lag("previousMax", "m"), lag("again", "n")));
        if (unsupported(r)) return;
        var row = execute(r).getItems().get(1);
        assertEquals(8, value(row, "prev"));
        assertEquals(8, value(row, "again"));
        assertEquals(4, value(row, "previousMax"));
        assertEquals(showSum, row.containsKey("n"));
        assertFalse(row.containsKey("m"));
    }

    private static SliceItem above(String field, int threshold) {
        var condition = new SliceItem();
        condition.setField(field);
        condition.setOp(">");
        condition.setValue(threshold);
        return condition;
    }

    @Test void filteringBeforeAndAfterTheWindowPreservesParameterOrderAndTotals() {
        for (int limit : List.of(1, -1)) {
            var r = query("SUM", false, true);
            r.setSlice(List.of(above("id", 1)));
            r.setPostSlice(List.of(above("prev", 5)));
            r.setLimit(limit);
            if (unsupported(r)) continue;
            var response = execute(r);
            assertEquals(1L, response.getTotal());
            if (limit == 1) {
                assertEquals("B", response.getItems().get(0).get("warehouse"));
                assertEquals(6, value(response.getItems().get(0), "prev"));
            }
            assertFalse(((Map<?, ?>) response.getTotalData()).containsKey("n"));
        }
    }

    @Test void distinctAndPaginationNeverExposeTheHiddenInput() {
        var r = query("SUM", false, true);
        r.setDistinct(true);
        r.setStart(1);
        r.setLimit(1);
        if (unsupported(r)) return;
        var result = execute(r);
        assertEquals(2L, result.getTotal());
        assertEquals(1, result.getItems().size());
        assertEquals(8, value(result.getItems().get(0), "prev"));
        assertFalse(result.getItems().get(0).containsKey("n"));
    }

    @Test void hiddenMeasureStillRequiresFieldAccess() {
        var restricted = SemanticRequestContext.of(null, null, Set.of("warehouse", "n", "prev"));
        var failure = assertThrows(RuntimeException.class, () -> service.queryModel("RowFormulaMeasurementQuery",
                query("SUM", false, true), "execute", restricted));
        assertTrue(failure.getMessage().contains("orderPieces"), failure::getMessage);
    }

    @Test void applyingAnAggregateToAWindowResultRemainsUnsupported() {
        var r = query("SUM", false, true);
        r.getColumns().add("bad");
        r.setCalculatedFields(List.of(new CalculatedFieldDef("n", "SUM(orderPieces)"),
                lag("prev", "n"), new CalculatedFieldDef("bad", "SUM(prev)")));
        if (unsupported(r)) return;
        var failure = assertThrows(RuntimeException.class, () -> execute(r));
        assertTrue(failure.getMessage().contains("WINDOW_RESULT_REAGGREGATION_UNSUPPORTED"), failure::getMessage);
    }
}
