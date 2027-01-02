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

    private static SemanticQueryRequest previous(String input, boolean visible, String op, Object value) {
        var r = query("LAG(" + input + ")", visible, op, value);
        if ("label".equals(input)) {
            r.setCalculatedFields(List.of(new CalculatedFieldDef("label", "COALESCE(NULL,warehouse)"),
                    r.getCalculatedFields().get(0)));
        }
        return r;
    }

    private void reject(SemanticQueryRequest r, String code) {
        var error = assertThrows(RuntimeException.class, () -> execute(r));
        assertTrue(error.getMessage().contains(supportsWindowFunctions() ? code
                : "WINDOW_RESULT_STAGE_WINDOW_FUNCTION_UNSUPPORTED"), error::getMessage);
    }

    private SemanticQueryResponse check(SemanticQueryRequest r, Integer... ids) {
        if (!supportsWindowFunctions()) {
            reject(r, "WINDOW_RESULT_STAGE_WINDOW_FUNCTION_UNSUPPORTED");
            return null;
        }
        var result = execute(r);
        assertEquals((long) ids.length, result.getTotal());
        assertEquals(List.of(ids), result.getItems().stream().map(row -> ((Number) row.get("id")).intValue()).toList());
        if (!r.getColumns().contains("w")) result.getItems().forEach(row -> assertFalse(row.containsKey("w")));
        return result;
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

    @ParameterizedTest
    @ValueSource(strings = {"COALESCE(NULL,warehouse)", "NULLIF(warehouse,'Z')",
            "IF(id<1,NULL,warehouse)", "label", "COALESCE(NULL,NULLIF(warehouse,'Z'))"})
    void wrappedTextAndDirectColumnAgreeForVisibleAndHiddenWindows(String input) {
        for (boolean visible : List.of(true, false)) {
            reject(previous(input, visible, ">", 1), "POST_AGGREGATE_SLICE_TYPE_MISMATCH");
            var valid = check(previous(input, visible, ">", "1"), 2, 3, 4);
            if (valid != null) {
                var direct = execute(previous("warehouse", visible, ">", "1"));
                assertEquals(direct.getItems(), valid.getItems());
            }
        }
    }

    @ParameterizedTest @ValueSource(strings = {"in", "not in", "[]", "[)", "(]", "()"})
    void aliasKeepsTextTypeForEveryMemberAndBound(String op) {
        reject(previous("label", true, op, List.of("A", 2)), "POST_AGGREGATE_SLICE_TYPE_MISMATCH");
        reject(previous("label", false, op, List.of(1, "B")), "POST_AGGREGATE_SLICE_TYPE_MISMATCH");
    }

    @Test void namedTextMembershipRangeAndNullTestsPreserveRows() {
        check(previous("label", true, "in", List.of("A")), 2, 3);
        check(previous("label", false, "[)", List.of("A", "B")), 2, 3);
        check(previous("label", false, "is null", null), 1);
        check(previous("IF(id>0,NULL,warehouse)", true, "is null", null), 1, 2, 3, 4);
        reject(previous("IF(id>0,NULL,warehouse)", true, ">", 1), "POST_AGGREGATE_SLICE_TYPE_MISMATCH");
        reject(previous("label", true, "in", java.util.Arrays.asList("A", null)),
                "POST_AGGREGATE_SLICE_VALUE_INVALID");
        for (Object v : List.of(1, "1")) check(previous("COALESCE(NULL,id)", false, ">", v), 3, 4);
    }

    @ParameterizedTest @ValueSource(strings = {"COALESCE(NULL,warehouse)", "NULLIF(warehouse,'Z')"})
    void scalarFilteredAfterAWindowUsesItsOwnType(String input) {
        for (Object v : List.of(1, "1")) {
            var r = query("ROW_NUMBER()", true, ">", v);
            var window = r.getCalculatedFields().get(0);
            window.setName("rn");
            r.getColumns().add("rn");
            r.setCalculatedFields(List.of(window, new CalculatedFieldDef("w", input)));
            if (v instanceof String) check(r, 1, 2, 3, 4);
            else reject(r, "POST_AGGREGATE_SLICE_TYPE_MISMATCH");
        }
    }

    @ParameterizedTest @ValueSource(strings = {">", "in", "[]"})
    void incompatibleBranchesCannotDelegateComparisonToTheDriver(String op) {
        Object value = ">".equals(op) ? 1 : List.of(1, 2);
        reject(previous("IF(id>0,warehouse,id)", false, op, value),
                "POST_AGGREGATE_SLICE_TYPE_UNKNOWN");
    }
}
