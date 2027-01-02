package com.foggyframework.dataset.model.ecommerce;

import com.foggyframework.dataset.model.def.query.request.CalculatedFieldDef;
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

class PostAggregatePartitionConsistencyTest extends EcommerceTestSupport {
    @Resource private SemanticQueryServiceV3 service;

    private static String ratio(String measure, String removed) {
        return "n / NULLIF(CALCULATE(SUM(" + measure + "), REMOVE(" + removed + ")), 0)";
    }

    private static SemanticQueryRequest query(boolean total, boolean inline, String formula) {
        var request = new SemanticQueryRequest();
        request.setColumns(new ArrayList<>(List.of("warehouse", "id", inline ? "SUM(orderPieces) AS n" : "n", "v")));
        var fields = new ArrayList<CalculatedFieldDef>();
        if (!inline) fields.add(new CalculatedFieldDef("n", "SUM(orderPieces)"));
        fields.add(new CalculatedFieldDef("v", formula));
        request.setCalculatedFields(fields);
        request.setGroupBy(List.of(new GroupByItem("warehouse", null), new GroupByItem("id", null)));
        var order = new OrderItem();
        order.setField("id");
        order.setDir("asc");
        request.setOrderBy(List.of(order));
        request.setLimit(20);
        request.setReturnTotal(total);
        return request;
    }

    private SemanticQueryResponse execute(SemanticQueryRequest request) {
        return service.queryModel("RowFormulaMeasurementQuery", request, "execute", SemanticRequestContext.empty());
    }

    private void reject(SemanticQueryRequest request, String code) {
        var error = assertThrows(RuntimeException.class, () -> execute(request));
        assertTrue(error.getMessage().contains(code), error::getMessage);
    }

    private void check(SemanticQueryRequest request, double... expected) {
        if (!supportsWindowFunctions()) {
            reject(request, "WINDOW_RESULT_STAGE_WINDOW_FUNCTION_UNSUPPORTED");
            return;
        }
        var response = execute(request);
        assertEquals(expected.length, response.getItems().size());
        for (int i = 0; i < expected.length; i++) {
            var row = response.getItems().get(i);
            assertEquals(i + 1, ((Number) row.get("id")).intValue());
            assertEquals(expected[i], assertInstanceOf(Number.class, row.get("v")).doubleValue(), 0.0001);
        }
        if (request.getReturnTotal()) {
            assertEquals(4L, response.getTotal());
            var totals = (Map<?, ?>) response.getTotalData();
            assertEquals(12, ((Number) totals.get("n")).intValue());
            assertNull(totals.get("v"));
        }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void aliasAndExpandedSourcePreserveTheRemainingKeys(boolean total) {
        for (boolean inline : List.of(false, true)) {
            check(query(total, inline, ratio("n", "id")), .25, .5, 1, .25);
            check(query(total, inline, ratio("n", "warehouse")), 1, 1, 1, 1);
            var inferred = query(total, inline, ratio("n", "id"));
            inferred.setGroupBy(null);
            check(inferred, .25, .5, 1, .25);
        }
        if (supportsWindowFunctions()) {
            check(query(total, false, ratio("orderPieces", "id")), .25, .5, 1, .25);
            check(query(total, false, ratio("orderPieces", "warehouse")), 1, 1, 1, 1);
        }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void removingEveryKeyAgreesWithGrandTotal(boolean total) {
        for (String formula : List.of(ratio("n", "id,warehouse"), "ratio_to_total(n)")) {
            check(query(total, true, formula), 1d / 6, 1d / 3, 1d / 3, 1d / 6);
        }
    }

    @Test void percentAndRenamedGroupKeysUseBoundProjectionNames() {
        for (String factor : List.of("100 * n", "n * 100")) {
            String formula = factor + " / NULLIF(CALCULATE(SUM(n), REMOVE(id)), 0)";
            check(query(true, false, formula), 25, 50, 100, 25);
            if (supportsWindowFunctions()) {
                check(query(true, false, formula.replace("SUM(n)", "SUM(orderPieces)")), 25, 50, 100, 25);
            }
        }
        var request = query(true, true, "100 * (" + ratio("n", "id") + ")");
        request.getColumns().set(0, "warehouse AS wh");
        request.setGroupBy(List.of(new GroupByItem("wh", null), new GroupByItem("id", null)));
        check(request, 25, 50, 100, 25);
        var duplicate = query(true, true, ratio("n", "wh"));
        duplicate.getColumns().add(0, "warehouse AS wh");
        duplicate.setGroupBy(List.of(new GroupByItem("wh", null), new GroupByItem("warehouse", null),
                new GroupByItem("id", null)));
        check(duplicate, 1, 1, 1, 1);
    }

    @Test void partitionPrecedesPostFilterPagingAndTotals() {
        var request = query(true, true, ratio("n", "id"));
        var filter = new SliceItem();
        filter.setField("v");
        filter.setOp(">");
        filter.setValue(.3);
        request.setPostSlice(List.of(filter));
        request.setLimit(1);
        if (!supportsWindowFunctions()) {
            reject(request, "WINDOW_RESULT_STAGE_WINDOW_FUNCTION_UNSUPPORTED");
            return;
        }
        var result = execute(request);
        assertEquals(2L, result.getTotal());
        assertEquals(1, result.getItems().size());
        assertEquals(.5, ((Number) result.getItems().get(0).get("v")).doubleValue(), .0001);
        assertEquals(8, ((Number) ((Map<?, ?>) result.getTotalData()).get("n")).intValue());
    }

    @Test void zeroPartitionDenominatorReturnsNull() {
        var request = query(true, true, ratio("n", "id"));
        request.getColumns().set(2, "SUM(pieces) AS n");
        if (!supportsWindowFunctions()) {
            reject(request, "WINDOW_RESULT_STAGE_WINDOW_FUNCTION_UNSUPPORTED");
            return;
        }
        var rows = execute(request).getItems();
        assertEquals(4, rows.size());
        assertNull(rows.get(2).get("v"));
        assertEquals(1d / 3, ((Number) rows.get(0).get("v")).doubleValue(), .0001);
    }

    @Test void aliasCannotRemoveAnUngroupedMeasure() {
        reject(query(false, true, ratio("n", "orderWeight")), supportsWindowFunctions()
                ? "CALCULATE_REMOVE_FIELD_NOT_GROUPED" : "WINDOW_RESULT_STAGE_WINDOW_FUNCTION_UNSUPPORTED");
    }

    @Test void unguardedCalculateCannotBypassDenominatorValidation() {
        reject(query(false, true, "n/CALCULATE(SUM(n),REMOVE(id))"), "CALCULATE_RATIO_REQUIRES_NULLIF");
        reject(query(false, true, "100*n/CALCULATE(SUM(n),REMOVE(id))"), "CALCULATE_RATIO_REQUIRES_NULLIF");
    }
}
