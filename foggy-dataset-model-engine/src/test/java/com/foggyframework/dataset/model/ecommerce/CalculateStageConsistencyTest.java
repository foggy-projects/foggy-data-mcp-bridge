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
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class CalculateStageConsistencyTest extends EcommerceTestSupport {
    private static final String MODEL = "RowFormulaMeasurementQuery";
    private static final String GLOBAL = "CALCULATE(SUM(orderPieces), REMOVE(warehouse))";
    @Resource private SemanticQueryServiceV3 service;

    private static CalculatedFieldDef field(String name, String expression) {
        return new CalculatedFieldDef(name, expression);
    }

    private static CalculatedFieldDef window(String name, String expression, String order) {
        var window = field(name, expression);
        window.setWindowOrderBy(List.of(new WindowOrderDef(order, "asc")));
        return window;
    }

    private static SemanticQueryRequest query(boolean total, List<String> columns, CalculatedFieldDef... fields) {
        var request = new SemanticQueryRequest();
        request.setColumns(new ArrayList<>(columns));
        request.setGroupBy(List.of(new GroupByItem("warehouse", null)));
        request.setCalculatedFields(List.of(fields));
        var order = new OrderItem();
        order.setField("warehouse");
        order.setDir("asc");
        request.setOrderBy(List.of(order));
        request.setReturnTotal(total);
        request.setLimit(20);
        return request;
    }

    private SemanticQueryResponse execute(SemanticQueryRequest request) {
        return service.queryModel(MODEL, request, "execute", SemanticRequestContext.empty());
    }

    private boolean unsupported(SemanticQueryRequest request) {
        if (supportsWindowFunctions()) return false;
        var error = assertThrows(RuntimeException.class, () -> execute(request));
        assertTrue(error.getMessage().contains("CALCULATE_WINDOW_UNSUPPORTED")
                || error.getMessage().contains("WINDOW_RESULT_STAGE_WINDOW_FUNCTION_UNSUPPORTED"), error::getMessage);
        return true;
    }

    private static double value(Map<?, ?> row, String field) {
        return assertInstanceOf(Number.class, row.get(field), field).doubleValue();
    }

    private static void assertProjection(SemanticQueryResponse response, List<String> columns, boolean total) {
        for (var row : response.getItems()) assertEquals(Set.copyOf(columns), row.keySet());
        if (!total) {
            assertNull(response.getTotalData());
            return;
        }
        var totals = assertInstanceOf(Map.class, response.getTotalData());
        var expected = new java.util.HashSet<>(columns);
        expected.add("total");
        assertEquals(expected, totals.keySet());
        assertEquals(2L, response.getTotal());
        for (var name : columns) {
            switch (name) {
                case "n" -> assertEquals(12, value(totals, name));
                case "avgPieces" -> assertEquals(3, value(totals, name), 0.0001);
                default -> assertNull(totals.get(name), name);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void namedScalarAndProtectedRatioAgreeWithInlineCalculate(boolean total) {
        for (boolean visible : List.of(false, true)) {
            var columns = visible ? List.of("warehouse", "s", "v", "share") : List.of("warehouse", "v", "share");
            SemanticQueryResponse control = null;
            for (String denominator : List.of(GLOBAL, "s")) {
                var request = query(total, columns, field("s", GLOBAL), field("v", denominator + "+1"),
                        field("share", "SUM(orderPieces)/NULLIF(" + denominator + ",0)"));
                if (unsupported(request)) continue;
                var result = execute(request);
                assertProjection(result, columns, total);
                assertEquals(2, result.getItems().size());
                for (var row : result.getItems()) {
                    if (visible) assertEquals(12, value(row, "s"));
                    assertEquals(13, value(row, "v"));
                    assertEquals("A".equals(row.get("warehouse")) ? 2.0 / 3 : 1.0 / 3, value(row, "share"), 0.0001);
                }
                if (control != null) {
                    assertEquals(control.getItems(), result.getItems());
                    assertEquals(control.getTotalData(), result.getTotalData());
                }
                control = result;
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void hiddenDenominatorDoesNotEscapeIntoTotals(boolean total) {
        var columns = List.of("warehouse", "n", "avgPieces", "share");
        var request = query(total, columns, field("n", "SUM(orderPieces)"), field("avgPieces", "AVG(orderPieces)"),
                field("s", GLOBAL), field("share", "n/NULLIF(s,0)"));
        request.setGroupBy(null);
        if (unsupported(request)) return;
        var result = execute(request);
        assertProjection(result, columns, total);
        assertEquals(2.0 / 3, value(result.getItems().get(0), "share"), 0.0001);
        assertEquals(1.0 / 3, value(result.getItems().get(1), "share"), 0.0001);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void calculateVisibilityDoesNotChangeLagOrItsScalarConsumers(boolean total) {
        for (boolean visible : List.of(false, true)) {
            var columns = visible ? List.of("warehouse", "s", "prev", "nextValue") : List.of("warehouse", "prev", "nextValue");
            var request = query(total, columns, field("s", GLOBAL), window("prev", "LAG(s)", "warehouse"),
                    field("nextValue", "prev+1"));
            if (unsupported(request)) continue;
            var result = execute(request);
            assertProjection(result, columns, total);
            assertEquals(2, result.getItems().size());
            assertNull(result.getItems().get(0).get("prev"));
            var second = result.getItems().get(1);
            if (visible) assertEquals(12, value(second, "s"));
            assertEquals(12, value(second, "prev"));
            assertEquals(13, value(second, "nextValue"));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void independentWindowAndGroupedWindowCanShareAQuery(boolean total) {
        var columns = List.of("warehouse", "n", "s", "prev", "rn", "pos");
        var request = query(total, columns, field("s", GLOBAL), field("n", "SUM(orderPieces)"),
                window("prev", "LAG(n)", "warehouse"), window("rn", "ROW_NUMBER()", "warehouse"),
                window("pos", "RANK()", "s"));
        if (unsupported(request)) return;
        var result = execute(request);
        assertProjection(result, columns, total);
        assertEquals(2, result.getItems().size());
        var second = result.getItems().get(1);
        assertEquals(8, value(second, "prev"));
        assertEquals(2, value(second, "rn"));
        assertEquals(1, value(second, "pos"));
        assertEquals(12, value(second, "s"));
    }

    private static SliceItem above(String field, int threshold) {
        var filter = new SliceItem();
        filter.setField(field);
        filter.setOp(">");
        filter.setValue(threshold);
        return filter;
    }

    @Test void windowReadsHiddenDerivedCalculateBeforeFilteringAndPaging() {
        for (int limit : List.of(1, -1)) {
            var prev = window("prev", "LAG(v)", "warehouse");
            prev.setPartitionBy(List.of("s"));
            var request = query(true, List.of("warehouse", "prev"), field("s", GLOBAL), field("v", "s+1"), prev);
            request.setSlice(List.of(above("id", 1)));
            request.setPostSlice(List.of(above("prev", 10)));
            request.setLimit(limit);
            if (unsupported(request)) continue;
            var result = execute(request);
            assertEquals(1L, result.getTotal());
            assertEquals(Set.of("warehouse", "prev", "total"), ((Map<?, ?>) result.getTotalData()).keySet());
            if (limit == 1) {
                assertEquals(1, result.getItems().size());
                var row = result.getItems().get(0);
                assertEquals(Set.of("warehouse", "prev"), row.keySet());
                assertEquals("B", row.get("warehouse"));
                assertEquals(11, value(row, "prev"));
            }
        }
    }

    @Test void hiddenCalculateInputsStillRequirePermission() {
        var request = query(true, List.of("warehouse", "v"), field("s", GLOBAL), field("v", "s+1"));
        var restricted = SemanticRequestContext.of(null, null, Set.of("warehouse", "s", "v"));
        var error = assertThrows(RuntimeException.class, () -> service.queryModel(MODEL, request, "execute", restricted));
        assertTrue(error.getMessage().contains("orderPieces"), error::getMessage);
    }

    @Test void resultExpressionsReadTheGroupedSymbolAndNeverInlineItsSourceSql() {
        var columns = List.of("warehouse", "prev", "v");
        var prev = window("prev", "LAG(orderPieces)", "warehouse");
        var request = query(true, columns, prev, field("s", GLOBAL), field("v", "prev+s"));
        if (unsupported(request)) return;
        var result = execute(request);
        assertProjection(result, columns, true);
        assertEquals(16, value(result.getItems().get(1), "v"));
        var invalid = query(true, columns, prev, field("v", "prev+" + GLOBAL));
        var error = assertThrows(RuntimeException.class, () -> execute(invalid));
        assertTrue(error.getMessage().contains("CALCULATE_EXPR_UNSUPPORTED"), error::getMessage);
    }
}
