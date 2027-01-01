package com.foggyframework.dataset.model.ecommerce;

import com.foggyframework.dataset.model.def.query.request.CalculatedFieldDef;
import com.foggyframework.dataset.model.def.query.request.PostAggregateCalculationDef;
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
class QueryEngineFollowupReviewTest extends EcommerceTestSupport {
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

    private boolean windowUnsupported(List<String> columns, Consumer<SemanticQueryRequest> configure) {
        if (supportsWindowFunctions()) return false;
        var failure = assertThrows(RuntimeException.class, () -> execute(columns, configure));
        assertTrue(failure.getMessage().contains("WINDOW_RESULT_STAGE_WINDOW_FUNCTION_UNSUPPORTED"),
                failure::getMessage);
        return true;
    }

    private static void byWarehouse(SemanticQueryRequest r) {
        r.setGroupBy(List.of(new GroupByItem("warehouse", null)));
    }

    private static void byWarehouseSum(SemanticQueryRequest r) {
        r.setGroupBy(List.of(new GroupByItem("warehouse", null), new GroupByItem("orderPieces", "SUM")));
    }

    private static List<Double> numbers(SemanticQueryResponse response, String field) {
        return response.getItems().stream().map(row -> number(row.get(field))).sorted().toList();
    }

    @Test
    void hiddenRankInputDoesNotCollapseDetails() {
        Consumer<SemanticQueryRequest> rank = r -> {
            var rn = new CalculatedFieldDef("rn", "RANK()");
            rn.setWindowOrderBy(List.of(new WindowOrderDef("orderPieces", "desc")));
            r.setCalculatedFields(List.of(rn));
        };
        if (windowUnsupported(List.of("id", "warehouse", "rn"), rank)) return;
        var exposed = execute(List.of("id", "warehouse", "orderPieces", "rn"), rank);
        assertEquals(List.of(1d, 1d, 3d, 3d), numbers(exposed, "rn"));
        var hidden = execute(List.of("id", "warehouse", "rn"), rank);
        assertEquals(numbers(exposed, "rn"), numbers(hidden, "rn"));
        assertEquals(4L, hidden.getTotal());
    }

    @Test
    void partitionedSumIsNotAnOrdinaryGroupBy() {
        Consumer<SemanticQueryRequest> window = r -> {
            var sum = new CalculatedFieldDef("qty", "SUM(orderPieces)");
            sum.setPartitionBy(List.of("warehouse"));
            r.setCalculatedFields(List.of(sum));
        };
        if (windowUnsupported(List.of("warehouse", "qty"), window)) return;
        var exposed = execute(List.of("id", "warehouse", "qty"), window);
        assertEquals(List.of(4d, 8d, 8d, 8d), numbers(exposed, "qty"));
        var hidden = execute(List.of("warehouse", "qty"), window);
        assertEquals(numbers(exposed, "qty"), numbers(hidden, "qty"));
    }

    @Test
    void parenthesesPreserveImplicitGroups() {
        var plain = execute(List.of("warehouse", "SUM(pieces)/SUM(orderPieces) AS rt"), r -> {});
        assertEquals(2L, plain.getTotal());
        var wrapped = execute(List.of("warehouse", "(SUM(pieces)/SUM(orderPieces)) AS rt"), r -> {});
        assertEquals(plain.getTotal(), wrapped.getTotal());
        assertEquals(0.375, number(inWarehouse(wrapped, "A", "rt")), 1e-9);
        assertEquals(0.25, number(totalData(wrapped, "rt")), 1e-9);
    }

    @Test
    void namedRatioAlsoTriggersAutomaticGrouping() {
        var result = execute(List.of("warehouse", "rt"), r -> r.setCalculatedFields(
                List.of(new CalculatedFieldDef("rt", "SUM(pieces)/SUM(orderPieces)"))));
        assertEquals(2L, result.getTotal());
        assertEquals(0.375, number(inWarehouse(result, "A", "rt")), 1e-9);
    }

    @Test
    void plainRenamePreservesModelDefaultInGroups() {
        var plain = execute(List.of("warehouse", "orderPieces"), QueryEngineFollowupReviewTest::byWarehouse);
        assertEquals(2L, plain.getTotal());
        var renamed = execute(List.of("warehouse", "orderPieces AS n"), QueryEngineFollowupReviewTest::byWarehouse);
        assertEquals(plain.getTotal(), renamed.getTotal());
        assertEquals(numbers(plain, "orderPieces"), numbers(renamed, "n"));
    }

    @Test
    void explicitGroupKeyTakesPrecedenceOverRenamedMeasureDefault() {
        for (String key : List.of("orderPieces", "n")) {
            var result = execute(List.of("orderPieces AS n", "SUM(pieces) AS qty"),
                    r -> r.setGroupBy(List.of(new GroupByItem(key, null))));
            assertEquals(2L, result.getTotal(), key);
            assertEquals(List.of(2d, 4d), numbers(result, "n"), key);
            assertEquals(List.of(1d, 2d), numbers(result, "qty"), key);
        }
    }

    @Test
    void plainRenamePreservesDetailTotal() {
        var plain = execute(List.of("warehouse", "orderPieces"), r -> {});
        var renamed = execute(List.of("warehouse", "orderPieces AS n"), r -> {});
        assertEquals(numbers(plain, "orderPieces"), numbers(renamed, "n"));
        assertEquals(4, number(totalData(plain, "orderPieces")), 1e-9);
        assertEquals(totalData(plain, "orderPieces"), totalData(renamed, "n"));
    }

    @Test
    void formulaUsesExplicitAggregationThroughRename() {
        var plain = execute(List.of("warehouse", "orderPieces AS n", "orderPieces+1 AS more"),
                QueryEngineFollowupReviewTest::byWarehouseSum);
        assertEquals(9, number(inWarehouse(plain, "A", "more")), 1e-9);
        var renamed = execute(List.of("warehouse", "orderPieces AS n", "n+1 AS more"),
                QueryEngineFollowupReviewTest::byWarehouseSum);
        assertEquals(plain.getTotal(), renamed.getTotal());
        assertEquals(9, number(inWarehouse(renamed, "A", "more")), 1e-9);
        assertEquals(13, number(totalData(renamed, "more")), 1e-9);
    }

    @Test
    void formulaUsesExplicitCountOnProperty() {
        var result = execute(List.of("warehouse", "id", "more"), r -> {
            r.setGroupBy(List.of(new GroupByItem("warehouse", null), new GroupByItem("id", "COUNT")));
            r.setCalculatedFields(List.of(new CalculatedFieldDef("more", "id+1")));
        });
        assertEquals(2L, result.getTotal());
        assertEquals(4, number(inWarehouse(result, "A", "more")), 1e-9);
    }

    @Test
    void ratioUsesBothProjectedAggregateValues() {
        var result = execute(List.of("warehouse", "SUM(pieces) AS n", "orderPieces AS m", "n/m AS fraction"),
                QueryEngineFollowupReviewTest::byWarehouseSum);
        assertEquals(3, number(inWarehouse(result, "A", "n")), 1e-9);
        assertEquals(8, number(inWarehouse(result, "A", "m")), 1e-9);
        assertEquals(0.375, number(inWarehouse(result, "A", "fraction")), 1e-9);
        assertEquals(0.25, number(totalData(result, "fraction")), 1e-9);
    }

    @Test
    void explicitDenominatorAggregationStillAppliesWithoutTotal() {
        var result = execute(List.of("warehouse", "SUM(pieces)/orderPieces AS fraction"), r -> {
            byWarehouseSum(r);
            r.setReturnTotal(false);
        });
        assertEquals(0.375, number(inWarehouse(result, "A", "fraction")), 1e-9);
    }

    @Test
    void firstSubtotalDimensionSurvivesRename() {
        var result = execute(List.of("id", "warehouse AS wh", "SUM(pieces) AS n"), r -> {
            r.setGroupBy(List.of(new GroupByItem("warehouse", null), new GroupByItem("id", null)));
            r.setWithSubtotals(true);
        });
        var subtotals = result.getItems().stream().filter(row -> "subtotal".equals(row.get("_rowType"))).toList();
        assertEquals(2, subtotals.size(), subtotals.toString());
        assertEquals(List.of("A", "B"), subtotals.stream().map(row -> row.get("wh").toString()).sorted().toList());
    }

    @Test
    void integerAverageRetainsFraction() {
        var result = execute(List.of("warehouse", "AVG(orderPieces) AS av"), r -> {});
        assertEquals(8.0/3, number(inWarehouse(result, "A", "av")), 1e-4);
    }

    @Test
    void averageTotalMatchesUngroupedFormulaAverage() {
        var plain = execute(List.of("AVG(weight) AS av"), r -> {});
        double expected = number(plain.getItems().get(0).get("av"));
        assertEquals(11.0/3, expected, 1e-9);
        var grouped = execute(List.of("warehouse", "AVG(weight) AS av"), r -> {});
        assertEquals(expected, number(totalData(grouped, "av")), 1e-9);
    }

    @Test
    void havingNumericStringMatchesNumericValue() {
        var columns = List.of("warehouse", "SUM(orderPieces) AS n");
        var numeric = execute(columns, r -> r.setHaving(List.of(condition("n", "=", 8))));
        assertEquals(1L, numeric.getTotal());
        var text = execute(columns, r -> r.setHaving(List.of(condition("n", "=", "8"))));
        assertEquals(numeric.getItems(), text.getItems());
    }

    @Test
    void postFilterNumericStringMatchesNumericValue() {
        Consumer<SemanticQueryRequest> post = r -> r.setPostAggregateCalculations(List.of(
                new PostAggregateCalculationDef("share", "ratioToTotal", "n", "grandTotal", "ratio")));
        var columns = List.of("warehouse", "SUM(orderPieces) AS n");
        if (windowUnsupported(columns, post)) return;
        var numeric = execute(columns, post.andThen(r -> r.setPostSlice(List.of(condition("n", "=", 8)))));
        assertEquals(1L, numeric.getTotal());
        var text = execute(columns, post.andThen(r -> r.setPostSlice(List.of(condition("n", "=", "8")))));
        assertEquals(numeric.getItems(), text.getItems());
    }

    @Test
    void hiddenPartitionMeasurePreservesDetailRowsAndNumericBounds() {
        var columns = List.of("id", "rn");
        Consumer<SemanticQueryRequest> rank = r -> {
            var rn = new CalculatedFieldDef("rn", "RANK()");
            rn.setPartitionBy(List.of("pieces"));
            rn.setWindowOrderBy(List.of(new WindowOrderDef("id", "asc")));
            r.setCalculatedFields(List.of(rn));
            r.setPostSlice(List.of(condition("rn", "[]", List.of("1", "2"))));
        };
        if (windowUnsupported(columns, rank)) return;
        var result = execute(columns, rank);
        assertEquals(List.of(1d, 2d, 3d), numbers(result, "id"));
        assertTrue(result.getItems().stream().noneMatch(row -> row.containsKey("pieces")));
    }

    @Test
    void conditionalAggregateIsGroupedEvenWithoutASingleAggregateType() {
        var result = execute(List.of("warehouse", "IF(SUM(pieces)==0,0,SUM(orderPieces)) AS qty"), r -> {});
        assertEquals(2L, result.getTotal());
        assertEquals(8, number(inWarehouse(result, "A", "qty")), 1e-9);
        assertEquals(12, number(totalData(result, "qty")), 1e-9);
    }

    @Test
    void groupAverageAndItsDerivedValueRetainFractions() {
        var result = execute(List.of("warehouse", "orderPieces", "adjusted"), r -> {
            r.setGroupBy(List.of(new GroupByItem("warehouse", null), new GroupByItem("orderPieces", "AVG")));
            r.setCalculatedFields(List.of(new CalculatedFieldDef("adjusted", "orderPieces+1")));
        });
        assertEquals(8.0 / 3, number(inWarehouse(result, "A", "orderPieces")), 1e-4);
        assertEquals(11.0 / 3, number(inWarehouse(result, "A", "adjusted")), 1e-4);
        assertEquals(4, number(totalData(result, "adjusted")), 1e-9);
    }

    @Test
    void decimalListOperandsRetainFractionsOnCalculatedFields() {
        var result = execute(List.of("warehouse", "SUM(pieces)/SUM(orderPieces) AS portion"),
                r -> r.setHaving(List.of(condition("portion", "in", List.of("0.375", "0.5")))));
        assertEquals(List.of("A"), result.getItems().stream().map(row -> row.get("warehouse")).toList());
    }
}
