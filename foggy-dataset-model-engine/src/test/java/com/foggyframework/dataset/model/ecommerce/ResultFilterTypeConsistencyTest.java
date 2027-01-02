package com.foggyframework.dataset.model.ecommerce;

import com.foggyframework.dataset.model.def.query.request.CalculatedFieldDef;
import com.foggyframework.dataset.model.def.query.request.WindowOrderDef;
import com.foggyframework.dataset.model.semantic.domain.SemanticQueryRequest;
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

import static org.junit.jupiter.api.Assertions.*;

class ResultFilterTypeConsistencyTest extends EcommerceTestSupport {
    @Resource private SemanticQueryServiceV3 service;

    private static SemanticQueryRequest query(String expression, boolean visible, String op, Object value) {
        var r = new SemanticQueryRequest();
        var columns = new ArrayList<>(List.of("id", "warehouse"));
        if (visible) columns.add("w");
        r.setColumns(columns);
        var window = new CalculatedFieldDef("w", expression);
        window.setWindowOrderBy(List.of(new WindowOrderDef("id", "asc")));
        r.setCalculatedFields(List.of(window));
        var order = new OrderItem();
        order.setField("id");
        order.setDir("asc");
        r.setOrderBy(List.of(order));
        var filter = new SliceItem();
        filter.setField("w");
        filter.setOp(op);
        filter.setValue(value);
        r.setPostSlice(List.of(filter));
        r.setReturnTotal(true);
        r.setLimit(10);
        return r;
    }

    private SemanticQueryResponse execute(SemanticQueryRequest r) {
        return service.queryModel("RowFormulaMeasurementQuery", r, "execute", SemanticRequestContext.empty());
    }

    private void reject(SemanticQueryRequest r, String code) {
        var error = assertThrows(RuntimeException.class, () -> execute(r));
        assertTrue(error.getMessage().contains(supportsWindowFunctions() ? code
                : "WINDOW_RESULT_STAGE_WINDOW_FUNCTION_UNSUPPORTED"), error::getMessage);
    }

    private void check(SemanticQueryRequest r, Integer... ids) {
        if (!supportsWindowFunctions()) {
            reject(r, "WINDOW_RESULT_STAGE_WINDOW_FUNCTION_UNSUPPORTED");
            return;
        }
        var result = execute(r);
        assertEquals((long) ids.length, result.getTotal());
        assertEquals(List.of(ids), result.getItems().stream().map(row -> ((Number) row.get("id")).intValue()).toList());
        if (!r.getColumns().contains("w")) result.getItems().forEach(row -> assertFalse(row.containsKey("w")));
    }

    @ParameterizedTest @ValueSource(strings = {"LAG", "LEAD", "FIRST_VALUE", "LAST_VALUE"})
    void textWindowRejectsNumericComparisonsWhetherVisibleOrHidden(String function) {
        for (boolean visible : List.of(true, false)) {
            String expression = function + "(warehouse)";
            reject(query(expression, visible, ">", 1), "POST_AGGREGATE_SLICE_TYPE_MISMATCH");
            var valid = query(expression, visible, ">", "1");
            switch (function) {
                case "LAG" -> check(valid, 2, 3, 4);
                case "LEAD" -> check(valid, 1, 2, 3);
                default -> check(valid, 1, 2, 3, 4);
            }
        }
    }

    @ParameterizedTest @ValueSource(strings = {"in", "not in", "[]", "[)", "(]", "()"})
    void everyListElementAndBoundMustBeText(String op) {
        reject(query("LAG(warehouse)", true, op, List.of("A", 2)), "POST_AGGREGATE_SLICE_TYPE_MISMATCH");
        reject(query("LAG(warehouse)", false, op, List.of(1, "B")), "POST_AGGREGATE_SLICE_TYPE_MISMATCH");
    }

    @Test void validMembershipRangeAndScalarIdentifyTheSameRows() {
        check(query("LAG(warehouse)", true, "=", "A"), 2, 3);
        check(query("LAG(warehouse)", false, "in", List.of("A")), 2, 3);
        check(query("LAG(warehouse)", true, "[)", List.of("A", "B")), 2, 3);
        check(query("LAG(warehouse)", false, "not in", List.of("B")), 2, 3);
    }

    @Test void nullTestsNeedNoValueAndNullListEntriesRemainInvalid() {
        check(query("LAG(warehouse)", false, "is null", null), 1);
        check(query("LAG(warehouse)", true, "is not null", null), 2, 3, 4);
        reject(query("LAG(warehouse)", true, "in", java.util.Arrays.asList("A", null)),
                "POST_AGGREGATE_SLICE_VALUE_INVALID");
    }

    @ParameterizedTest @ValueSource(strings = {"ROW_NUMBER()", "RANK()", "LAG(id)"})
    void numericOutputsAcceptEquivalentStringAndNumber(String expression) {
        for (Object value : List.of("1", 1)) {
            if ("LAG(id)".equals(expression)) check(query(expression, true, ">", value), 3, 4);
            else check(query(expression, false, ">", value), 2, 3, 4);
        }
    }
}
