package com.foggyframework.dataset.model.ecommerce;

import com.foggyframework.dataset.model.def.query.request.CalculatedFieldDef;
import com.foggyframework.dataset.model.def.query.request.WindowOrderDef;
import com.foggyframework.dataset.model.semantic.domain.SemanticQueryRequest;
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

/** Group inference belongs to this execution, even when a Java caller reuses field definitions. */
class CalculationScopeConsistencyTest extends EcommerceTestSupport {
    @Resource private SemanticQueryServiceV3 service;

    private SemanticQueryRequest request(boolean total, List<String> columns, CalculatedFieldDef... fields) {
        var request = new SemanticQueryRequest();
        request.setColumns(new ArrayList<>(columns));
        request.setCalculatedFields(List.of(fields));
        request.setReturnTotal(total);
        request.setLimit(20);
        return request;
    }
    private SemanticQueryResponse execute(SemanticQueryRequest request) {
        return service.queryModel("RowFormulaMeasurementQuery", request, "execute", SemanticRequestContext.empty());
    }

    private static List<Integer> numbers(SemanticQueryResponse response, String field) {
        return response.getItems().stream().map(row -> assertInstanceOf(Number.class, row.get(field)).intValue())
                .sorted().toList();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void changingAnExpressionAfterSuccessMatchesAFreshDefinition(boolean total) {
        var q = new CalculatedFieldDef("q", "SUM(orderPieces)");
        var columns = List.of("warehouse", "q");
        assertEquals(List.of(4, 8), numbers(execute(request(total, columns, q)), "q"));
        q.setExpression("id+1");
        var reused = execute(request(total, columns, q));
        var fresh = execute(request(total, columns, new CalculatedFieldDef("q", "id+1")));
        assertEquals(List.of(2, 3, 4, 5), numbers(reused, "q"));
        assertEquals(numbers(fresh, "q"), numbers(reused, "q"));
        assertEquals(fresh.getTotal(), reused.getTotal());
        assertEquals(fresh.getTotalData(), reused.getTotalData());
        assertNull(q.getAgg());
    }

    @Test void rejectedMixedQueryStaysRejectedOnRetry() {
        var q = new CalculatedFieldDef("q", "SUM(orderPieces)");
        var request = request(true, List.of("warehouse", "q", "pieces"), q);
        var first = assertThrows(RuntimeException.class, () -> execute(request));
        assertTrue(first.getMessage().contains("pieces"), first::getMessage);
        var retry = assertThrows(RuntimeException.class, () -> execute(request));
        assertEquals(first.getMessage(), retry.getMessage());
        assertNull(q.getAgg());
    }

    @Test void explicitOperationSurvivesExpressionChanges() {
        var q = new CalculatedFieldDef("q", "id+1");
        q.setAgg("SUM");
        var request = request(true, List.of("warehouse", "q"), q);
        assertEquals(List.of(4, 10), numbers(execute(request), "q"));
        q.setExpression("id+2");
        assertEquals(List.of(5, 13), numbers(execute(request), "q"));
        assertEquals("SUM", q.getAgg());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void unusedAggregateDefinitionsDoNotChangeDetailRowsOrTotals(boolean total) {
        var declared = new CalculatedFieldDef("hinted", "orderPieces");
        declared.setAgg("SUM");
        for (var columns : List.of(List.of("warehouse"), List.of("warehouse", "orderPieces"))) {
            var plain = execute(request(total, columns));
            assertEquals(4, plain.getItems().size());
            for (var unused : List.of(new CalculatedFieldDef("unused", "SUM(orderPieces)"),
                    new CalculatedFieldDef("ratio", "SUM(pieces)/SUM(orderPieces)"), declared)) {
                var result = execute(request(total, columns, unused));
                assertEquals(plain.getItems(), result.getItems(), unused::getName);
                assertEquals(plain.getTotal(), result.getTotal());
                assertEquals(plain.getTotalData(), result.getTotalData());
            }
        }
    }

    @Test void aTransitiveAggregateOnlyGroupsWhenConsumed() {
        var sum = new CalculatedFieldDef("n", "SUM(orderPieces)");
        var next = new CalculatedFieldDef("nextN", "n+1");
        var pair = new CalculatedFieldDef("twice", "nextN*2");
        var unused = execute(request(true, List.of("warehouse"), pair, next, sum));
        assertEquals(4L, unused.getTotal());
        var used = execute(request(true, List.of("warehouse", "twice"), pair, next, sum));
        var inline = execute(request(true, List.of("warehouse", "nextN*2 AS twice"), next, sum));
        for (var result : List.of(used, inline)) {
            assertEquals(2L, result.getTotal());
            assertEquals(List.of(10, 18), numbers(result, "twice"));
            assertEquals(26, ((Number) ((Map<?, ?>) result.getTotalData()).get("twice")).intValue());
        }
    }

    @Test void havingAloneCanRequireAHiddenAggregate() {
        var filter = new SemanticQueryRequest.SliceItem();
        filter.setField("n");
        filter.setOp(">");
        filter.setValue(5);
        var r = request(true, List.of("warehouse"), new CalculatedFieldDef("n", "SUM(orderPieces)"));
        r.setHaving(List.of(filter));
        var result = execute(r);
        assertEquals(1L, result.getTotal());
        assertEquals(List.of(Map.of("warehouse", "A")), result.getItems());
    }

    @Test void hiddenWindowArgumentStillRequiresGrouping() {
        var prev = new CalculatedFieldDef("prev", "LAG(n)");
        prev.setWindowOrderBy(List.of(new WindowOrderDef("warehouse", "asc")));
        var r = request(true, List.of("warehouse", "prev"), prev, new CalculatedFieldDef("n", "SUM(orderPieces)"));
        if (!supportsWindowFunctions()) {
            var error = assertThrows(RuntimeException.class, () -> execute(r));
            assertTrue(error.getMessage().contains("WINDOW_DIALECT_UNSUPPORTED"), error::getMessage);
            return;
        }
        var result = execute(r);
        assertEquals(2L, result.getTotal());
        for (var row : result.getItems()) {
            assertFalse(row.containsKey("n"));
            if ("B".equals(row.get("warehouse"))) assertEquals(8, ((Number) row.get("prev")).intValue());
            else assertNull(row.get("prev"));
        }
    }

    @Test void unusedDeclarationsStillRequireFieldAccess() {
        var r = request(true, List.of("warehouse"), new CalculatedFieldDef("n", "SUM(orderPieces)"));
        var restricted = SemanticRequestContext.of(null, null, Set.of("warehouse", "n"));
        var error = assertThrows(RuntimeException.class,
                () -> service.queryModel("RowFormulaMeasurementQuery", r, "execute", restricted));
        assertTrue(error.getMessage().contains("orderPieces"), error::getMessage);
    }

    @Test void unusedDeclarationsStillRejectCycles() {
        var r = request(true, List.of("warehouse"),
                new CalculatedFieldDef("leftN", "rightN+1"),
                new CalculatedFieldDef("rightN", "leftN+1"));
        var error = assertThrows(RuntimeException.class, () -> execute(r));
        assertTrue(error.getMessage().contains("CALCULATED_FIELD_DEPENDENCY_CYCLE"), error::getMessage);
    }
}
