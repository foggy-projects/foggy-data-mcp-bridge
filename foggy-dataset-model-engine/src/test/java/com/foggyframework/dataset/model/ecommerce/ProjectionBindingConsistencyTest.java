package com.foggyframework.dataset.model.ecommerce;

import com.foggyframework.dataset.model.semantic.domain.SemanticQueryRequest;
import com.foggyframework.dataset.model.semantic.domain.SemanticQueryRequest.GroupByItem;
import com.foggyframework.dataset.model.semantic.domain.SemanticQueryRequest.OrderItem;
import com.foggyframework.dataset.model.semantic.domain.SemanticQueryRequest.SliceItem;
import com.foggyframework.dataset.model.semantic.domain.SemanticQueryResponse;
import com.foggyframework.dataset.model.semantic.domain.SemanticRequestContext;
import com.foggyframework.dataset.model.semantic.service.SemanticQueryServiceV3;
import jakarta.annotation.Resource;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** A has orderPieces (2,4,2), B has (4). The source defaults to MAX. */
class ProjectionBindingConsistencyTest extends EcommerceTestSupport {
    @Resource private SemanticQueryServiceV3 service;

    private SemanticQueryRequest grouped(boolean total, String operationField, String op, String... columns) {
        var r = new SemanticQueryRequest();
        r.setColumns(new ArrayList<>(List.of(columns)));
        r.setLimit(20);
        r.setReturnTotal(total);
        r.setGroupBy(List.of(new GroupByItem("warehouse", null), new GroupByItem(operationField, op)));
        r.setOrderBy(List.of(ascending("warehouse")));
        return r;
    }

    private SemanticQueryResponse execute(SemanticQueryRequest request) {
        return service.queryModel("RowFormulaMeasurementQuery", request, "execute", SemanticRequestContext.empty());
    }

    private static OrderItem ascending(String field) {
        var order = new OrderItem();
        order.setField(field);
        order.setDir("asc");
        return order;
    }

    private static SliceItem above(String field, Object value) {
        var condition = new SliceItem();
        condition.setField(field);
        condition.setOp(">");
        condition.setValue(value);
        return condition;
    }

    private static double number(Map<?, ?> row, String field) {
        return assertInstanceOf(Number.class, row.get(field), field).doubleValue();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void sourceOperationFollowsRenameButAliasOperationStaysLocal(boolean total) {
        for (String target : List.of("n", "orderPieces")) {
            var bySource = execute(grouped(total, target, "SUM",
                    "warehouse", "orderPieces AS n", "orderPieces+1 AS x"));
            var byAlias = execute(grouped(total, target, "SUM",
                    "warehouse", "orderPieces AS n", "n+1 AS x"));
            assertEquals(2, bySource.getItems().size());
            assertEquals(2, byAlias.getItems().size());
            for (int i = 0; i < 2; i++) {
                var source = bySource.getItems().get(i);
                var alias = byAlias.getItems().get(i);
                assertEquals(i == 0 ? "A" : "B", source.get("warehouse"));
                assertEquals(source.get("warehouse"), alias.get("warehouse"));
                assertEquals(i == 0 ? 8 : 4, number(alias, "n"));
                assertEquals(number(alias, "n"), number(source, "n"));
                assertEquals(number(alias, "n") + 1, number(alias, "x"));
                assertEquals(target.equals("n") ? 5 : number(alias, "x"), number(source, "x"));
            }
            if (total) assertEquals(12, number((Map<?, ?>) byAlias.getTotalData(), "n"));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void havingUsesTheAddressedProjection(boolean total) {
        for (String field : List.of("n", "orderPieces")) {
            var r = grouped(total, "n", "SUM", "warehouse", "orderPieces AS n");
            r.setHaving(List.of(above(field, 5)));
            var result = execute(r);
            var expected = field.equals("n") ? List.of("A") : List.of();
            assertEquals(expected, result.getItems().stream().map(row -> row.get("warehouse")).toList());
            if (total) assertEquals((long) expected.size(), result.getTotal());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void averageHavingBindsDecimalThresholdsForBothNames(boolean total) {
        for (String field : List.of("orderPieces", "n")) {
            for (Object threshold : List.of("2.8", 2.8)) {
                var r = grouped(total, "orderPieces", "AVG", "warehouse", "orderPieces AS n");
                r.setHaving(List.of(above(field, threshold)));
                var result = execute(r);
                assertEquals(List.of("B"), result.getItems().stream().map(row -> row.get("warehouse")).toList());
                assertEquals(4, number(result.getItems().get(0), "n"));
                if (total) assertEquals(1L, result.getTotal());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void twoOperationsSurviveProjectionAndOrderingChanges(boolean total) {
        for (String sort : List.of("n", "m")) {
            for (boolean reverse : List.of(false, true)) {
                String sum = "orderPieces AS n", max = "orderPieces AS m";
                var r = grouped(total, "n", "SUM", "warehouse", reverse ? max : sum,
                        reverse ? sum : max, "n+1 AS x", "m+1 AS y");
                r.setGroupBy(List.of(new GroupByItem("warehouse", null),
                        new GroupByItem("n", "SUM"), new GroupByItem("m", "MAX")));
                r.setOrderBy(List.of(ascending(sort), ascending("warehouse")));
                var result = execute(r);
                assertEquals(sort.equals("n") ? List.of("B", "A") : List.of("A", "B"),
                        result.getItems().stream().map(row -> row.get("warehouse")).toList());
                for (var row : result.getItems()) {
                    assertEquals("A".equals(row.get("warehouse")) ? 8 : 4, number(row, "n"));
                    assertEquals(4, number(row, "m"));
                    assertEquals(number(row, "n") + 1, number(row, "x"));
                    assertEquals(5, number(row, "y"));
                }
                if (total) {
                    assertEquals(2L, result.getTotal());
                    assertEquals(12, number((Map<?, ?>) result.getTotalData(), "n"));
                    assertEquals(4, number((Map<?, ?>) result.getTotalData(), "m"));
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aggregateArgumentsConsumeRowsWhileOuterReferencesConsumeGroupValues(boolean total) {
        var mixed = execute(grouped(total, "orderPieces", "SUM", "warehouse",
                "SUM(orderPieces)+orderPieces AS x"));
        var explicit = execute(grouped(total, "orderPieces", "SUM", "warehouse",
                "SUM(orderPieces)+SUM(orderPieces) AS x"));
        assertEquals(2, mixed.getItems().size());
        for (int i = 0; i < 2; i++) {
            assertEquals(i == 0 ? 16 : 8, number(mixed.getItems().get(i), "x"));
            assertEquals(number(explicit.getItems().get(i), "x"), number(mixed.getItems().get(i), "x"));
        }
    }
}
