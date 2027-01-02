package com.foggyframework.dataset.model.ecommerce;

import com.foggyframework.dataset.model.def.query.request.CalculatedFieldDef;
import com.foggyframework.dataset.model.def.query.request.WindowOrderDef;
import com.foggyframework.dataset.model.engine.expression.QueryCalculationException;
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

import static org.junit.jupiter.api.Assertions.*;

class GroupedProjectionConsistencyTest extends EcommerceTestSupport {
    @Resource private SemanticQueryServiceV3 service;

    private static SemanticQueryRequest query(boolean total, List<String> columns, CalculatedFieldDef... fields) {
        var request = new SemanticQueryRequest();
        request.setColumns(new ArrayList<>(columns));
        request.setCalculatedFields(List.of(fields));
        request.setGroupBy(List.of(new GroupByItem("warehouse", null)));
        request.setReturnTotal(total);
        request.setLimit(20);
        return request;
    }

    private SemanticQueryResponse execute(SemanticQueryRequest request) {
        return service.queryModel("RowFormulaMeasurementQuery", request, "execute", SemanticRequestContext.empty());
    }

    private void rejects(SemanticQueryRequest request, String... diagnostics) {
        var failure = assertThrows(RuntimeException.class, () -> execute(request));
        if (supportsWindowFunctions() || diagnostics[0].equals("ILLEGAL_DOUBLE_AGGREGATION")
                || diagnostics[0].equals("UNGROUPED_COLUMN")) {
            var typed = QueryCalculationException.find(failure);
            assertNotNull(typed, failure::getMessage);
            assertEquals(diagnostics[0], typed.getCode());
            assertNotNull(typed.getField());
            assertNotNull(typed.getPath());
        }
        for (String diagnostic : diagnostics) {
            assertTrue(failure.getMessage().contains(diagnostic), failure::getMessage);
        }
    }

    private static List<Integer> numbers(SemanticQueryResponse result, String name) {
        return result.getItems().stream().map(row -> row.get(name)).filter(java.util.Objects::nonNull)
                .map(value -> assertInstanceOf(Number.class, value).intValue()).sorted().toList();
    }

    private static CalculatedFieldDef sum() {
        return new CalculatedFieldDef("n", "SUM(orderPieces)");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void mixedFormulasCannotReadAnArbitraryRow(boolean total) {
        var inline = query(total, List.of("warehouse", "SUM(orderPieces)+id AS v"));
        inline.setGroupBy(null);
        rejects(inline, "UNGROUPED_COLUMN", "v", "id");
        rejects(query(total, List.of("warehouse", "v"), sum(), new CalculatedFieldDef("v", "n+id")),
                "UNGROUPED_COLUMN", "v", "id");
        rejects(query(total, List.of("warehouse", "v"), new CalculatedFieldDef("d", "id+1"),
                new CalculatedFieldDef("v", "SUM(orderPieces)+ABS(d)")), "UNGROUPED_COLUMN", "v", "d", "id");
    }

    @Test void aggregateArgumentsAndExpressionsOfKeysRemainValid() {
        var inline = execute(query(false, List.of("warehouse", "SUM(orderPieces)+MAX(id) AS v")));
        var named = execute(query(false, List.of("warehouse", "v"), sum(), new CalculatedFieldDef("v", "n+MAX(id)")));
        assertEquals(List.of(7, 12), numbers(inline, "v"));
        assertEquals(numbers(inline, "v"), numbers(named, "v"));
        var keyed = query(false, List.of("warehouse", "id AS k", "v"),
                new CalculatedFieldDef("v", "SUM(orderPieces)+id"));
        keyed.setGroupBy(List.of(new GroupByItem("warehouse", null), new GroupByItem("k", null)));
        assertEquals(List.of(3, 6, 6, 7), numbers(execute(keyed), "v"));
    }

    private static CalculatedFieldDef lag(String argument, String order) {
        var prev = new CalculatedFieldDef("prev", "LAG(" + argument + ")");
        prev.setWindowOrderBy(List.of(new WindowOrderDef(order, "asc")));
        return prev;
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void windowInputsMustBeAvailableAtTheActualGroupGrain(boolean total) {
        var partition = lag("n", "warehouse");
        partition.setPartitionBy(List.of("id"));
        for (var prev : List.of(lag("id", "warehouse"), lag("d", "warehouse"), lag("n", "id"), partition)) {
            var request = query(total, List.of("warehouse", "n", "prev"), sum(), new CalculatedFieldDef("d", "id+1"), prev);
            if (supportsWindowFunctions()) rejects(request, "UNGROUPED_COLUMN", "prev", "id");
            else rejects(request, "WINDOW_RESULT_STAGE_WINDOW_FUNCTION_UNSUPPORTED");
        }
    }

    @Test void hiddenExpressionOfAKeyMatchesVisibleInput() {
        for (boolean visible : List.of(false, true)) {
            var request = query(false, visible ? List.of("warehouse", "id", "d", "n", "prev")
                            : List.of("warehouse", "id", "n", "prev"),
                    sum(), new CalculatedFieldDef("d", "id+1"), lag("d", "id"));
            request.setGroupBy(List.of(new GroupByItem("warehouse", null), new GroupByItem("id", null)));
            if (supportsWindowFunctions()) assertEquals(List.of(2, 3, 4), numbers(execute(request), "prev"));
            else rejects(request, "WINDOW_RESULT_STAGE_WINDOW_FUNCTION_UNSUPPORTED");
        }
    }

    private static final String GLOBAL = "CALCULATE(SUM(orderPieces), REMOVE(warehouse))";

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rejectsSameStageReaggregationThroughDirectAndIndirectAliases(boolean total) {
        rejects(query(total, List.of("warehouse", "SUM(SUM(orderPieces)) AS v")), "ILLEGAL_DOUBLE_AGGREGATION");
        for (String expr : List.of("SUM(n)", "MAX(ABS(n)+1)", "SUM(d)")) {
            rejects(query(total, List.of("warehouse", "v"), sum(), new CalculatedFieldDef("d", "n+1"),
                    new CalculatedFieldDef("v", expr)), "ILLEGAL_DOUBLE_AGGREGATION");
        }
        var input = query(total, List.of("warehouse", "v"), sum(),
                new CalculatedFieldDef("v", "CALCULATE(SUM(n), REMOVE(warehouse))"));
        rejects(input, supportsWindowFunctions() ? "ILLEGAL_DOUBLE_AGGREGATION" : "CALCULATE_WINDOW_UNSUPPORTED");
    }

    @Test void explicitRowHintsAndRenamesCanStillBeAggregateInputs() {
        var hinted = new CalculatedFieldDef("raw", "orderPieces");
        hinted.setAgg("SUM");
        var byName = execute(query(false, List.of("warehouse", "v"), hinted, new CalculatedFieldDef("v", "SUM(raw)")));
        var direct = execute(query(false, List.of("warehouse", "SUM(orderPieces) AS v")));
        assertEquals(List.of(4, 8), numbers(direct, "v"));
        assertEquals(numbers(direct, "v"), numbers(byName, "v"));
        assertEquals(numbers(direct, "v"), numbers(execute(query(false,
                List.of("warehouse", "SUM(orderPieces) AS orderPieces"))), "orderPieces"));
    }

    @Test void calculateRestrictionsFollowAliases() {
        var s = new CalculatedFieldDef("s", GLOBAL);
        var alias = new CalculatedFieldDef("other", "s");
        for (String expr : List.of("SUM(orderPieces)/s", "SUM(orderPieces)/other", "SUM(orderPieces)/NULLIF(s,1)")) {
            rejects(query(false, List.of("warehouse", "v"), s, alias, new CalculatedFieldDef("v", expr)),
                    supportsWindowFunctions() ? "CALCULATE_RATIO_REQUIRES_NULLIF" : "CALCULATE_WINDOW_UNSUPPORTED");
        }
        rejects(query(false, List.of("warehouse", "v"), s, alias,
                new CalculatedFieldDef("v", "CALCULATE(SUM(other), REMOVE(warehouse))")),
                supportsWindowFunctions() ? "CALCULATE_NESTED_UNSUPPORTED" : "CALCULATE_WINDOW_UNSUPPORTED");
        rejects(query(false, List.of("warehouse", "v"), s, new CalculatedFieldDef("v", "SUM(s)")),
                supportsWindowFunctions() ? "CALCULATE_EXPR_UNSUPPORTED" : "CALCULATE_WINDOW_UNSUPPORTED");
    }

    @Test void namedAndInlineProtectedDenominatorsAgree() {
        for (String denominator : List.of(GLOBAL, "s")) {
            var request = query(false, List.of("warehouse", "v"), new CalculatedFieldDef("s", GLOBAL),
                    new CalculatedFieldDef("v", "SUM(orderPieces)/NULLIF(" + denominator + ",0)"));
            if (!supportsWindowFunctions()) {
                rejects(request, "CALCULATE_WINDOW_UNSUPPORTED");
                continue;
            }
            var rows = execute(request).getItems();
            assertEquals(2, rows.size());
            for (var row : rows) {
                double expected = "A".equals(row.get("warehouse")) ? 2.0 / 3 : 1.0 / 3;
                assertEquals(expected, assertInstanceOf(Number.class, row.get("v")).doubleValue(), 0.0001);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void constantsKeepTheirValuesWithEitherSelectOrder(boolean total) {
        for (String literal : List.of("3", "10", "5+5", "ABS(-3)", "'v'", "null")) {
            for (boolean swapped : List.of(false, true)) {
                var columns = swapped ? List.of("warehouse", "n", "c") : List.of("warehouse", "c", "n");
                var request = query(total, columns, new CalculatedFieldDef("c", literal), sum());
                request.setGroupBy(null);
                var result = execute(request);
                assertEquals(List.of(4, 8), numbers(result, "n"));
                for (var row : result.getItems()) {
                    assertTrue(row.containsKey("c"));
                    Object value = row.get("c");
                    switch (literal) {
                        case "'v'" -> assertEquals("v", value);
                        case "null" -> assertNull(value);
                        case "3", "ABS(-3)" -> assertEquals(3, assertInstanceOf(Number.class, value).intValue());
                        default -> assertEquals(10, assertInstanceOf(Number.class, value).intValue());
                    }
                }
                if (total) {
                    assertEquals(2L, result.getTotal());
                    var totals = (java.util.Map<?, ?>) result.getTotalData();
                    assertEquals(12, assertInstanceOf(Number.class, totals.get("n")).intValue());
                    assertTrue(totals.containsKey("c"), "totalData must retain the constant projection");
                    assertNull(totals.get("c"));
                }
            }
        }
    }

    @Test void constantAliasDoesNotBecomeACalculatePartition() {
        var request = query(false, List.of("warehouse", "c", "s"), new CalculatedFieldDef("base", "2"),
                new CalculatedFieldDef("c", "base+1"), new CalculatedFieldDef("s", GLOBAL));
        request.setGroupBy(List.of(new GroupByItem("warehouse", null), new GroupByItem("c", null)));
        if (!supportsWindowFunctions()) {
            rejects(request, "CALCULATE_WINDOW_UNSUPPORTED");
            return;
        }
        var result = execute(request);
        assertEquals(List.of(3, 3), numbers(result, "c"));
        assertEquals(List.of(12, 12), numbers(result, "s"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void groupingOnlyByAConstantPreservesEmptyInput(boolean total) {
        for (int threshold : List.of(1, 99)) {
            var request = query(total, List.of("c", "n"), new CalculatedFieldDef("c", "10"), sum());
            request.setGroupBy(List.of(new GroupByItem("c", null)));
            var filter = new SemanticQueryRequest.SliceItem();
            filter.setField("id");
            filter.setOp(">");
            filter.setValue(threshold);
            request.setSlice(List.of(filter));
            var result = execute(request);
            assertEquals(threshold == 1 ? List.of(10) : List.of(), numbers(result, "n"));
            assertEquals(threshold == 1 ? 1 : 0, result.getItems().size());
            if (total) assertEquals((long) result.getItems().size(), result.getTotal());
        }
    }

    @Test void sqlPreviewAndExecutionReportTheSameBindingFailure() {
        for (String formula : List.of("n+id", "SUM(n)")) {
            var columns = List.of("warehouse", "v");
            var preview = assertThrows(RuntimeException.class, () -> service.generateSql("RowFormulaMeasurementQuery",
                    query(false, columns, sum(), new CalculatedFieldDef("v", formula)), SemanticRequestContext.empty()));
            var execution = assertThrows(RuntimeException.class, () -> execute(
                    query(false, columns, sum(), new CalculatedFieldDef("v", formula))));
            var first = QueryCalculationException.find(preview);
            var second = QueryCalculationException.find(execution);
            assertNotNull(first, preview::getMessage);
            assertNotNull(second, execution::getMessage);
            assertEquals(first.getCode(), second.getCode());
            assertEquals(first.getPath(), second.getPath());
            assertEquals("v", first.getField());
        }
    }

    @Test void explicitlyAggregatedConstantsStillCountRows() {
        var field = new CalculatedFieldDef("c", "3");
        field.setAgg("SUM");
        var result = execute(query(false, List.of("warehouse", "c"), field));
        assertEquals(List.of(3, 9), numbers(result, "c"));
    }

    @Test void groupingOnlyAConstantWithoutMetricsStillDeduplicates() {
        var request = query(false, List.of("c"), new CalculatedFieldDef("c", "3"));
        request.setGroupBy(List.of(new GroupByItem("c", null)));
        assertEquals(List.of(3), numbers(execute(request), "c"));
    }
}
