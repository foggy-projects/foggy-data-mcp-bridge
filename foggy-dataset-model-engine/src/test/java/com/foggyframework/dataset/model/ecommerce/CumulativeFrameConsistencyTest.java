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

class CumulativeFrameConsistencyTest extends EcommerceTestSupport {
    private static final String ROWS = " ROWS BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW";
    private static final String DEFAULT_SUM = "SUM(n) OVER (ORDER BY n DESC)";
    private static final String ROW_SUM = "SUM(n) OVER (ORDER BY n DESC" + ROWS + ")";
    private static final String DENOMINATOR = " / NULLIF(SUM(n) OVER (), 0)";

    @Resource private SemanticQueryServiceV3 service;

    private static SemanticQueryRequest query(boolean total, String expression) {
        var request = new SemanticQueryRequest();
        request.setColumns(new ArrayList<>(List.of("warehouse", "id", "SUM(orderPieces) AS n", "v")));
        request.setCalculatedFields(List.of(new CalculatedFieldDef("v", expression)));
        request.setGroupBy(List.of(new GroupByItem("warehouse", null), new GroupByItem("id", null)));
        var order = new OrderItem();
        order.setField("id");
        order.setDir("asc");
        request.setOrderBy(List.of(order));
        request.setLimit(20);
        request.setReturnTotal(total);
        return request;
    }

    private static SemanticQueryRequest structured(boolean total, boolean rows) {
        var result = query(total, "SUM(n)");
        var field = result.getCalculatedFields().get(0);
        field.setWindowOrderBy(List.of(new WindowOrderDef("n", "desc")));
        if (rows) field.setWindowFrame(ROWS.trim());
        return result;
    }

    private SemanticQueryResponse execute(SemanticQueryRequest request) {
        return service.queryModel("RowFormulaMeasurementQuery", request, "execute", SemanticRequestContext.empty());
    }

    private void check(SemanticQueryRequest request, boolean rows, double scale) {
        if (!supportsWindowFunctions()) {
            var error = assertThrows(RuntimeException.class, () -> execute(request));
            assertTrue(error.getMessage().contains("WINDOW_RESULT_STAGE_WINDOW_FUNCTION_UNSUPPORTED"), error::getMessage);
            return;
        }
        var result = execute(request);
        assertEquals(4, result.getItems().size());
        if (request.getReturnTotal()) {
            assertEquals(4L, result.getTotal());
            assertEquals(12, ((Number) ((Map<?, ?>) result.getTotalData()).get("n")).intValue());
        }
        var values = result.getItems().stream()
                .map(row -> ((Number) row.get("v")).doubleValue()).toList();
        // Within a tie ROWS has no specified traversal order. Compare each peer group separately.
        var twos = List.of(values.get(0), values.get(3)).stream().sorted().toList();
        var fours = List.of(values.get(1), values.get(2)).stream().sorted().toList();
        assertEquals((rows ? 10 : 12) * scale, twos.get(0), .0001);
        assertEquals(12 * scale, twos.get(1), .0001);
        assertEquals((rows ? 4 : 8) * scale, fours.get(0), .0001);
        assertEquals(8 * scale, fours.get(1), .0001);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void implicitFramePreservesPeersLikeAStructuredWindow(boolean total) {
        check(structured(total, false), false, 1);
        check(query(total, DEFAULT_SUM), false, 1);
        check(query(total, "100 * " + DEFAULT_SUM), false, 100);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void explicitRowsAndCumulativeSugarStayRowBased(boolean total) {
        check(structured(total, true), true, 1);
        check(query(total, ROW_SUM), true, 1);
        check(query(total, ROW_SUM + " * 100"), true, 100);
        check(query(total, "cumulative_sum(n)"), true, 1);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void cumulativeRatioKeepsTheNumeratorFrame(boolean total) {
        check(query(total, ROW_SUM + DENOMINATOR), true, 1d / 12);
        check(query(total, "cumulative_ratio_to_total(n)"), true, 1d / 12);
        check(query(total, DEFAULT_SUM + DENOMINATOR), false, 1d / 12);
        check(query(total, DEFAULT_SUM + " * 100" + DENOMINATOR), false, 100d / 12);
        check(query(total, "100 * (" + DEFAULT_SUM + " / SUM(n) OVER ())"), false, 100d / 12);
    }

    @Test void peerGroupIsCompleteBeforePostFilterAndPaging() {
        var request = query(true, DEFAULT_SUM);
        request.setLimit(1);
        var filter = new SliceItem();
        filter.setField("v");
        filter.setOp(">");
        filter.setValue(10);
        request.setPostSlice(List.of(filter));
        if (!supportsWindowFunctions()) {
            check(request, false, 1);
            return;
        }
        var result = execute(request);
        assertEquals(2L, result.getTotal());
        assertEquals(4, ((Number) ((Map<?, ?>) result.getTotalData()).get("n")).intValue());
        assertEquals(1, result.getItems().size());
        assertEquals(1, ((Number) result.getItems().get(0).get("id")).intValue());
        assertEquals(12, ((Number) result.getItems().get(0).get("v")).intValue());
    }
}
