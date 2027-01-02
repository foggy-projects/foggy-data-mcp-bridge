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

class RankMultiplierConsistencyTest extends EcommerceTestSupport {
    @Resource private SemanticQueryServiceV3 service;

    private static final String RANK = "RANK() OVER (ORDER BY n DESC)";

    private static SemanticQueryRequest query(String expression, boolean inline, boolean total) {
        var r = new SemanticQueryRequest();
        r.setColumns(new ArrayList<>(List.of("warehouse", "id", inline ? "SUM(orderPieces) AS n" : "n", "v")));
        r.setGroupBy(List.of(new GroupByItem("warehouse", null), new GroupByItem("id", null)));
        var defs = new ArrayList<CalculatedFieldDef>();
        if (!inline) defs.add(new CalculatedFieldDef("n", "SUM(orderPieces)"));
        defs.add(new CalculatedFieldDef("v", expression));
        r.setCalculatedFields(defs);
        var order = new OrderItem();
        order.setField("id");
        order.setDir("asc");
        r.setOrderBy(List.of(order));
        r.setReturnTotal(total);
        r.setLimit(10);
        return r;
    }

    private SemanticQueryResponse execute(SemanticQueryRequest r) {
        return service.queryModel("RowFormulaMeasurementQuery", r, "execute", SemanticRequestContext.empty());
    }

    private void unsupported(SemanticQueryRequest r) {
        var error = assertThrows(RuntimeException.class, () -> execute(r));
        assertTrue(error.getMessage().contains("WINDOW_RESULT_STAGE_WINDOW_FUNCTION_UNSUPPORTED"), error::getMessage);
    }

    private static List<Long> ranks(SemanticQueryResponse result) {
        return result.getItems().stream().map(row -> ((Number) row.get("v")).longValue()).toList();
    }

    @ParameterizedTest @ValueSource(strings = {RANK + " * 100", "100 * " + RANK, "((" + RANK + ") * 100)",
            "100 * (rank() over (order by n desc))", "RANK() * 100", "100 * RANK()"})
    void multiplierAppliesAfterRankingAndPreservesTies(String expression) {
        for (boolean inline : List.of(true, false)) {
            for (boolean total : List.of(true, false)) {
                var r = query(expression, inline, total);
                if (!supportsWindowFunctions()) {
                    unsupported(r);
                    continue;
                }
                var plain = execute(query(RANK, inline, total));
                var scaled = execute(r);
                assertEquals(List.of(3L, 1L, 1L, 3L), ranks(plain));
                assertEquals(ranks(plain).stream().map(rank -> rank * 100).toList(), ranks(scaled));
                assertEquals(plain.getTotal(), scaled.getTotal());
                assertEquals(plain.getTotalData(), scaled.getTotalData());
            }
        }
    }

    @Test void filterAndPagingSeeTheMultipliedRankOfTheRenamedMeasure() {
        var r = query(RANK + " * 100", false, true);
        r.getCalculatedFields().get(0).setAlias("z");
        var filter = new SliceItem();
        filter.setField("v");
        filter.setOp(">");
        filter.setValue(150);
        r.setPostSlice(List.of(filter));
        r.setStart(1);
        r.setLimit(1);
        if (!supportsWindowFunctions()) {
            unsupported(r);
            return;
        }
        var result = execute(r);
        assertEquals(List.of(300L), ranks(result));
        assertEquals(4, ((Number) result.getItems().get(0).get("id")).intValue());
        assertEquals(2L, result.getTotal());
        assertEquals(4, ((Number) ((Map<?, ?>) result.getTotalData()).get("z")).intValue());
    }

    @Test void unsupportedMultiplierCannotFallBackToPlainRank() {
        assertThrows(RuntimeException.class, () -> execute(query(RANK + " * 2", false, true)));
    }
}
