package com.foggyframework.dataset.model.ecommerce;

import com.foggyframework.dataset.model.def.query.request.CalculatedFieldDef;
import com.foggyframework.dataset.model.semantic.domain.SemanticQueryRequest;
import com.foggyframework.dataset.model.semantic.domain.SemanticQueryRequest.GroupByItem;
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
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.*;

/** Warehouse A has 2+4+2 pieces, B has 4. Removing warehouse must yield 12 in both rows. */
class CalculatePartitionConsistencyTest extends EcommerceTestSupport {
    @Resource private SemanticQueryServiceV3 service;

    private SemanticQueryRequest request(boolean total, String removed, String... columns) {
        var r = new SemanticQueryRequest();
        r.setColumns(new ArrayList<>(List.of(columns)));
        r.setLimit(20);
        r.setReturnTotal(total);
        r.setGroupBy(List.of(new GroupByItem("warehouse", null)));
        r.setCalculatedFields(List.of(new CalculatedFieldDef("totalN",
                "CALCULATE(SUM(orderPieces), REMOVE(" + removed + "))")));
        return r;
    }

    private SemanticQueryResponse execute(SemanticQueryRequest r) {
        return service.queryModel("RowFormulaMeasurementQuery", r, "execute", SemanticRequestContext.empty());
    }

    private void reject(SemanticQueryRequest request, String code) {
        var error = assertThrows(RuntimeException.class, () -> execute(request));
        assertTrue(error.getMessage().contains(code), error::getMessage);
    }

    private static int number(Map<String, Object> row, String field) {
        return assertInstanceOf(Number.class, row.get(field)).intValue();
    }

    private Map<String, Integer> totals(SemanticQueryRequest request) {
        var result = execute(request);
        var values = new TreeMap<String, Integer>();
        for (var row : result.getItems()) {
            var warehouse = (String) row.get("warehouse");
            assertNull(values.put(warehouse, number(row, "totalN")));
            if (row.containsKey("n")) assertEquals("A".equals(warehouse) ? 8 : 4, number(row, "n"));
        }
        if (Boolean.TRUE.equals(request.getReturnTotal())) assertEquals(2L, result.getTotal());
        return values;
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void metricSelectionDoesNotChangeTheGrandTotal(boolean total) {
        var explicit = request(total, "warehouse", "warehouse", "orderPieces", "totalN");
        explicit.setGroupBy(List.of(new GroupByItem("warehouse", null), new GroupByItem("orderPieces", "SUM")));
        var hidden = request(total, "warehouse", "warehouse", "totalN");
        var inline = request(total, "warehouse", "warehouse", "SUM(orderPieces) AS n", "totalN");
        var defaultMax = request(total, "warehouse", "warehouse", "orderPieces", "totalN");
        var implicit = request(total, "warehouse", "warehouse", "SUM(pieces) AS p", "totalN");
        implicit.setGroupBy(null);
        for (var query : List.of(hidden, explicit, inline, defaultMax, implicit)) {
            if (supportsWindowFunctions()) assertEquals(Map.of("A", 12, "B", 12), totals(query));
            else reject(query, "CALCULATE_WINDOW_UNSUPPORTED");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void removingIdRetainsTheWarehouseEvenWhenItsAliasIsDefinedAfterCalculate(boolean total) {
        for (String dimension : List.of("warehouse", "warehouse AS wh")) {
            String key = dimension.equals("warehouse") ? "warehouse" : "wh";
            var r = request(total, "id", dimension, "id", "orderPieces", "totalN");
            r.setGroupBy(List.of(new GroupByItem(key, null), new GroupByItem("id", null),
                    new GroupByItem("orderPieces", "SUM")));
            if (!supportsWindowFunctions()) {
                reject(r, "CALCULATE_WINDOW_UNSUPPORTED");
                continue;
            }
            var rows = execute(r).getItems();
            assertEquals(4, rows.size());
            for (var row : rows) {
                assertTrue(row.containsKey(key));
                assertEquals("A".equals(row.get(key)) ? 8 : 4, number(row, "totalN"));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void removingOneWarehouseKeyRemovesItsDirectRenamesInEitherOrder(boolean total) {
        for (var columns : List.of(
                List.of("warehouse AS wh"),
                List.of("warehouse", "warehouse AS wh"),
                List.of("warehouse AS wh", "warehouse"),
                List.of("warehouse AS wh", "warehouse AS wh2"))) {
            var r = request(total, "wh", "totalN");
            r.getColumns().addAll(0, columns);
            r.setGroupBy(List.of(new GroupByItem("wh", null)));
            if (!supportsWindowFunctions()) {
                reject(r, "CALCULATE_WINDOW_UNSUPPORTED");
                continue;
            }
            var result = execute(r);
            assertEquals(2, result.getItems().size());
            if (total) assertEquals(2L, result.getTotal());
            var byWarehouse = new TreeMap<String, Integer>();
            for (var row : result.getItems()) {
                assertEquals(columns.size() + 1, row.size());
                for (var field : row.keySet()) {
                    if (!field.equals("totalN")) assertEquals(row.get("wh"), row.get(field));
                }
                byWarehouse.put((String) row.get("wh"), number(row, "totalN"));
            }
            assertEquals(Map.of("A", 12, "B", 12), byWarehouse, columns::toString);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"wh", "warehouse", "wh, warehouse"})
    void duplicateExplicitKeysAreRemovedTogetherButOtherDimensionsSurvive(String removed) {
        var r = request(true, removed, "warehouse AS wh", "warehouse", "orderPieces", "totalN");
        r.setGroupBy(List.of(new GroupByItem("warehouse", null), new GroupByItem("wh", null),
                new GroupByItem("orderPieces", null)));
        if (!supportsWindowFunctions()) {
            reject(r, "CALCULATE_WINDOW_UNSUPPORTED");
            return;
        }
        var result = execute(r);
        assertEquals(3L, result.getTotal());
        assertEquals(3, result.getItems().size());
        for (var row : result.getItems()) {
            assertEquals(number(row, "orderPieces") == 2 ? 4 : 8, number(row, "totalN"));
        }
    }

    @Test void removingAnAliasPreservesADerivedGroupingExpression() {
        var r = request(true, "wh", "warehouse AS wh", "warehouse", "IF(id>2,1,0) AS bucket", "totalN");
        r.setGroupBy(List.of(new GroupByItem("wh", null), new GroupByItem("bucket", null)));
        if (!supportsWindowFunctions()) {
            reject(r, "CALCULATE_WINDOW_UNSUPPORTED");
            return;
        }
        var result = execute(r);
        assertEquals(3L, result.getTotal());
        for (var row : result.getItems()) assertEquals(6, number(row, "totalN"));
    }

    @Test void explicitGroupKeyOverridesTheModelDefaultMax() {
        var r = request(true, "warehouse", "warehouse", "orderPieces", "totalN");
        r.setGroupBy(List.of(new GroupByItem("warehouse", null), new GroupByItem("orderPieces", null)));
        if (!supportsWindowFunctions()) {
            reject(r, "CALCULATE_WINDOW_UNSUPPORTED");
            return;
        }
        var rows = execute(r).getItems();
        assertEquals(3, rows.size());
        for (var row : rows) assertEquals(number(row, "orderPieces") == 2 ? 4 : 8, number(row, "totalN"));
    }

    @Test void inferredAliasOfAnExplicitKeyKeepsItsSourceForRemove() {
        var r = request(true, "warehouse", "warehouse AS wh", "SUM(pieces) AS p", "totalN");
        if (!supportsWindowFunctions()) {
            reject(r, "CALCULATE_WINDOW_UNSUPPORTED");
            return;
        }
        var rows = execute(r).getItems();
        assertEquals(2, rows.size());
        for (var row : rows) assertEquals(12, number(row, "totalN"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"orderPieces", "n"})
    void removeCannotTargetAnAggregate(String field) {
        var r = request(false, field, "warehouse", "orderPieces", "SUM(pieces) AS n", "totalN");
        r.setGroupBy(List.of(new GroupByItem("warehouse", null), new GroupByItem("orderPieces", "SUM")));
        // A selected aggregate alias is rejected earlier by semantic request validation.
        if (field.equals("n")) reject(r, "POST_AGGREGATE_CALCULATED_FIELD_UNSUPPORTED");
        else reject(r, supportsWindowFunctions() ? "CALCULATE_REMOVE_FIELD_NOT_GROUPED" : "CALCULATE_WINDOW_UNSUPPORTED");
    }
}
