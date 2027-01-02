package com.foggyframework.dataset.model.ecommerce;

import com.foggyframework.dataset.model.def.query.request.CalculatedFieldDef;
import com.foggyframework.dataset.model.def.query.request.WindowOrderDef;
import com.foggyframework.dataset.model.semantic.domain.SemanticQueryRequest;
import com.foggyframework.dataset.model.semantic.domain.SemanticQueryRequest.GroupByItem;
import com.foggyframework.dataset.model.semantic.domain.SemanticQueryRequest.SliceItem;
import com.foggyframework.dataset.model.semantic.domain.SemanticQueryResponse;
import com.foggyframework.dataset.model.semantic.domain.SemanticRequestContext;
import com.foggyframework.dataset.model.semantic.service.SemanticQueryServiceV3;
import jakarta.annotation.Resource;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/** Semantic query regressions on four rows, including one NULL weight in warehouse A. */
class QueryEngineBoundaryReviewTest extends EcommerceTestSupport {
    private static final String STOCK = "RowFormulaMeasurementQuery";
    @Resource private SemanticQueryServiceV3 service;

    private SemanticQueryResponse execute(List<String> columns, Consumer<SemanticQueryRequest> configure) {
        var request = new SemanticQueryRequest();
        request.setColumns(new ArrayList<>(columns));
        request.setLimit(20);
        request.setReturnTotal(true);
        configure.accept(request);
        return service.queryModel(STOCK, request, "execute", SemanticRequestContext.empty());
    }

    private static SliceItem condition(String field, String op, Object value) {
        var item = new SliceItem();
        item.setField(field);
        item.setOp(op);
        item.setValue(value);
        return item;
    }

    private static double number(Object value) {
        return assertInstanceOf(Number.class, value).doubleValue();
    }

    private static Object totalData(SemanticQueryResponse response, String field) {
        return ((Map<?, ?>) response.getTotalData()).get(field);
    }

    private static Object inWarehouse(SemanticQueryResponse response, String warehouse, String field) {
        return response.getItems().stream().filter(row -> warehouse.equals(row.get("warehouse")))
                .findFirst().orElseThrow().get(field);
    }

    private static void group(SemanticQueryRequest r, String key, String function) {
        r.setGroupBy(List.of(new GroupByItem("warehouse", null), new GroupByItem(key, function)));
    }

    private static void partition(SemanticQueryRequest r) {
        var n = new CalculatedFieldDef("n", "SUM(orderPieces)");
        n.setPartitionBy(List.of("warehouse"));
        r.setCalculatedFields(List.of(n));
    }

    private void checkWindow(List<String> columns, Consumer<SemanticQueryRequest> configure,
                             Consumer<SemanticQueryResponse> verify) {
        if (supportsWindowFunctions()) {
            verify.accept(execute(columns, configure));
        } else {
            var failure = assertThrows(RuntimeException.class, () -> execute(columns, configure));
            assertTrue(failure.getMessage().contains("WINDOW_RESULT_STAGE_WINDOW_FUNCTION_UNSUPPORTED"),
                    failure::getMessage);
        }
    }

    @Test void distinctRunsAfterPartitionSum() {
        checkWindow(List.of("warehouse", "n"), r -> {
            partition(r);
            r.setDistinct(true);
        }, result -> {
            assertEquals(8, number(inWarehouse(result, "A", "n")), 1e-9);
            assertEquals(2L, result.getTotal());
            assertEquals(2, result.getItems().size());
        });
    }

    @Test void distinctDoesNotRemoveRowsBeforeRowNumber() {
        checkWindow(List.of("rn"), r -> {
            var rn = new CalculatedFieldDef("rn", "ROW_NUMBER()");
            rn.setWindowOrderBy(List.of(new WindowOrderDef("orderPieces", "desc")));
            r.setCalculatedFields(List.of(rn));
            r.setDistinct(true);
        }, result -> assertEquals(List.of(1d, 2d, 3d, 4d),
                result.getItems().stream().map(x -> number(x.get("rn"))).sorted().toList()));
    }

    @Test void postFilterSeesFullPartitionBeforeDistinct() {
        checkWindow(List.of("warehouse", "n"), r -> {
            partition(r);
            r.setDistinct(true);
            r.setPostSlice(List.of(condition("n", "=", 8)));
        }, response -> {
            assertEquals(1L, response.getTotal());
            assertEquals("A", response.getItems().get(0).get("warehouse"));
        });
    }

    @Test void explicitMeasureKeyDoesNotRequireRename() {
        var named = execute(List.of("warehouse", "orderPieces AS n"), r -> group(r, "orderPieces", null));
        assertEquals(3L, named.getTotal());
        var raw = execute(List.of("warehouse", "orderPieces"), r -> group(r, "orderPieces", null));
        assertEquals(named.getTotal(), raw.getTotal());
        assertEquals(groupRows(named, "n"), groupRows(raw, "orderPieces"));
    }

    @Test void rawGroupingKeyAndRenamedGroupingKeyAllowSameAggregate() {
        var named = execute(List.of("orderPieces AS n", "SUM(pieces) AS qty"),
                r -> r.setGroupBy(List.of(new GroupByItem("orderPieces", null))));
        assertEquals(2L, named.getTotal());
        var raw = execute(List.of("orderPieces", "SUM(pieces) AS qty"),
                r -> r.setGroupBy(List.of(new GroupByItem("orderPieces", null))));
        assertEquals(named.getTotal(), raw.getTotal());
        assertEquals(quantitiesByKey(named, "n"), quantitiesByKey(raw, "orderPieces"));
    }

    private static Map<Double, Double> quantitiesByKey(SemanticQueryResponse result, String key) {
        return result.getItems().stream().collect(java.util.stream.Collectors.toMap(
                row -> number(row.get(key)), row -> number(row.get("qty"))));
    }

    private SemanticQueryResponse negativeAggregates(boolean total) {
        return execute(List.of("warehouse", "id", "-AVG(orderWeight) AS av",
                "-MAX(orderPieces) AS hi", "-MIN(orderPieces) AS lo"), r -> {
            r.setWithSubtotals(true);
            r.setReturnTotal(total);
        });
    }

    private static Map<?, ?> subtotalA(SemanticQueryResponse response) {
        return response.getItems().stream().filter(row -> "subtotal".equals(row.get("_rowType"))
                && "A".equals(row.get("warehouse"))).findFirst().orElseThrow();
    }

    @Test void negativeAverageSubtotalKeepsSign() {
        assertEquals(-16.0, number(subtotalA(negativeAggregates(true)).get("av")), 1e-8);
    }

    @Test void negativeMaximumSubtotalUsesOriginalExtremum() {
        var subtotal = subtotalA(negativeAggregates(true));
        assertEquals(-4.0, number(subtotal.get("hi")), 1e-8);
        assertEquals(-2.0, number(subtotal.get("lo")), 1e-8);
    }

    @Test void pageOnlyGrandTotalKeepsAverageSign() {
        var row = negativeAggregates(false).getItems().stream()
                .filter(x -> "grandTotal".equals(x.get("_rowType"))).findFirst().orElseThrow();
        assertEquals(-52.0 / 3, number(row.get("av")), 1e-8);
    }

    @Test void havingThresholdForRenamedAverageRetainsFraction() {
        var plain = execute(List.of("warehouse", "orderPieces"), r -> {
            group(r, "orderPieces", "AVG");
            r.setHaving(List.of(condition("orderPieces", "<", 2.8)));
        });
        assertEquals(1L, plain.getTotal());
        var renamed = execute(List.of("warehouse", "orderPieces AS n"), r -> {
            group(r, "orderPieces", "AVG");
            r.setHaving(List.of(condition("n", "<", 2.8)));
        });
        assertEquals(plain.getTotal(), renamed.getTotal());
        assertEquals("A", renamed.getItems().get(0).get("warehouse"));
    }

    @Test void aggregateMustNotReplaceAnExplicitDimension() {
        var failure = assertThrows(RuntimeException.class, () ->
                execute(List.of("warehouse", "SUM(orderPieces) AS warehouse"), r -> {}));
        assertTrue(failure.getMessage().contains("COLLISION"), failure::getMessage);
    }

    @Test void windowPredicateInHavingRequiresStageDiagnostic() {
        var failure = assertThrows(RuntimeException.class, () -> execute(
                List.of("warehouse", "SUM(orderPieces) AS n", "rn"), r -> {
                    var rn = new CalculatedFieldDef("rn", "RANK()");
                    rn.setWindowOrderBy(List.of(new WindowOrderDef("n", "desc")));
                    r.setCalculatedFields(List.of(rn));
                    r.setHaving(List.of(condition("rn", "=", 1)));
                }));
        assertWindowFilterDiagnostic(failure);
    }

    private void assertWindowFilterDiagnostic(RuntimeException failure) {
        String message = String.valueOf(failure.getMessage());
        if (supportsWindowFunctions()) {
            assertTrue(message.contains("WINDOW_CALCULATED_FIELD_HAVING_NOT_SUPPORTED")
                    && message.contains("postSlice"), message);
        } else {
            assertTrue(message.contains("WINDOW_RESULT_STAGE_WINDOW_FUNCTION_UNSUPPORTED"), message);
        }
    }

    @Test void integerAverageThroughAbsKeepsFraction() {
        var result = execute(List.of("warehouse", "AVG(ABS(orderPieces)) AS av"), r -> {});
        assertEquals(8.0 / 3, number(inWarehouse(result, "A", "av")), 1e-4);
        var direct = execute(List.of("warehouse", "AVG(orderPieces) AS av"), r -> {});
        assertEquals(groupRows(direct, "av"), groupRows(result, "av"));
    }

    private static List<String> groupRows(SemanticQueryResponse result, String measure) {
        return result.getItems().stream()
                .map(row -> row.get("warehouse") + "/" + number(row.get(measure))).sorted().toList();
    }

    @Test void distinctWindowPagesMatchGroupedSumsAndUnpagedQuery() {
        var columns = List.of("warehouse", "n");
        Consumer<SemanticQueryRequest> distinct = r -> {
            partition(r);
            r.setDistinct(true);
            var order = new SemanticQueryRequest.OrderItem();
            order.setField("warehouse");
            order.setDir("asc");
            r.setOrderBy(List.of(order));
        };
        checkWindow(columns, distinct, all -> {
            var grouped = execute(List.of("warehouse", "SUM(orderPieces) AS n"), r -> {});
            assertEquals(groupRows(grouped, "n"), groupRows(all, "n"));
            var pages = new ArrayList<Map<String, Object>>();
            for (int start : List.of(0, 1, 2)) {
                var page = execute(columns, distinct.andThen(r -> {
                    r.setStart(start);
                    r.setLimit(1);
                }));
                assertEquals(all.getTotal(), page.getTotal());
                assertEquals(all.getTotalData(), page.getTotalData());
                pages.addAll(page.getItems());
            }
            assertEquals(all.getItems(), pages);
            assertEquals(all.getItems(), execute(columns, distinct.andThen(r -> r.setReturnTotal(false))).getItems());
        });
    }

    @Test void hiddenWindowInputMatchesVisibleInputAfterProjection() {
        Consumer<SemanticQueryRequest> window = QueryEngineBoundaryReviewTest::partition;
        checkWindow(List.of("warehouse", "n"), window, hidden -> {
            var visible = execute(List.of("warehouse", "orderPieces", "n"), window);
            assertEquals(4L, hidden.getTotal());
            assertEquals(visible.getTotal(), hidden.getTotal());
            assertEquals(groupRows(visible, "n"), groupRows(hidden, "n"));
            assertTrue(hidden.getItems().stream().noneMatch(row -> row.containsKey("orderPieces")));
        });
    }

    @Test void havingRejectsNestedReferencesToDerivedWindowValues() {
        var failure = assertThrows(RuntimeException.class, () -> execute(
                List.of("warehouse", "SUM(orderPieces) AS n", "rn", "nextRank"), r -> {
                    var rn = new CalculatedFieldDef("rn", "RANK()");
                    rn.setWindowOrderBy(List.of(new WindowOrderDef("n", "desc")));
                    r.setCalculatedFields(List.of(rn, new CalculatedFieldDef("nextRank", "rn+1")));
                    var or = new SliceItem();
                    or.setOr(List.of(condition("n", ">", 0), condition("n", "=", Map.of("$field", "nextRank"))));
                    r.setHaving(List.of(or));
                }));
        assertWindowFilterDiagnostic(failure);
    }

    @Test void averageBoundsAndListsMatchInlineAggregateAfterRename() {
        for (var filter : List.of(condition("n", "[]", List.of("2.2", "2.8")),
                condition("n", "in", List.of("4.2", "2.9")))) {
            var inline = execute(List.of("warehouse", "AVG(orderPieces) AS n"),
                    r -> r.setHaving(List.of(filter)));
            var renamed = execute(List.of("warehouse", "orderPieces AS n"), r -> {
                group(r, "orderPieces", "AVG");
                r.setHaving(List.of(filter));
            });
            assertEquals("[]".equals(filter.getOp()) ? 1L : 0L, inline.getTotal());
            assertEquals(groupRows(inline, "n"), groupRows(renamed, "n"));
            assertEquals(inline.getTotal(), renamed.getTotal());
        }
    }

    @Test void explicitRatioHasIdenticalRowsWithAndWithoutTotals() {
        var columns = List.of("warehouse", "SUM(pieces)/orderPieces AS fraction");
        Consumer<SemanticQueryRequest> grouped = r -> group(r, "orderPieces", "SUM");
        var full = execute(columns, grouped);
        var rowsOnly = execute(columns, grouped.andThen(r -> r.setReturnTotal(false)));
        var explicit = execute(List.of("warehouse", "SUM(pieces)/SUM(orderPieces) AS fraction"), r -> {});
        assertEquals(groupRows(explicit, "fraction"), groupRows(full, "fraction"));
        assertEquals(groupRows(full, "fraction"), groupRows(rowsOnly, "fraction"));
        assertEquals(0.25, number(totalData(full, "fraction")), 1e-9);
    }

    @Test void negativeSubtotalsMatchDirectAggregationWithNulls() {
        var rows = negativeAggregates(true);
        var reference = execute(List.of("warehouse", "-AVG(orderWeight) AS av",
                "-MAX(orderPieces) AS hi", "-MIN(orderPieces) AS lo"), r -> {});
        for (String field : List.of("av", "hi", "lo")) {
            assertEquals(number(inWarehouse(reference, "A", field)), number(subtotalA(rows).get(field)), 1e-8);
            assertEquals(number(totalData(reference, field)), number(totalData(rows, field)), 1e-8);
        }
    }

    @Test void singleAggregateMayUseItsOwnSourceName() {
        var original = execute(List.of("warehouse", "SUM(pieces) AS pieces"), r -> {});
        var renamed = execute(List.of("warehouse", "SUM(pieces) AS n"), r -> {});
        assertEquals(groupRows(renamed, "n"), groupRows(original, "pieces"));
    }

    @Test void hiddenMixedDenominatorNeverUsesArbitraryRow() {
        for (boolean total : List.of(false, true)) {
            var failure = assertThrows(RuntimeException.class, () -> execute(
                    List.of("warehouse", "SUM(pieces)/orderPieces AS fraction"), r -> {
                        r.setGroupBy(List.of(new GroupByItem("warehouse", null)));
                        r.setReturnTotal(total);
                    }));
            assertTrue(failure.getMessage().contains("UNAGGREGATED_MEASURE"), failure::getMessage);
        }
    }
}
