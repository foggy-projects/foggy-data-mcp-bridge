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
class QueryEngineDeepReviewTest extends EcommerceTestSupport {
    private static final String STOCK = "RowFormulaMeasurementQuery";
    @Resource private SemanticQueryServiceV3 service;

    private SemanticQueryResponse execute(List<String> columns, Consumer<SemanticQueryRequest> configure) {
        var request = new SemanticQueryRequest();
        request.setColumns(new ArrayList<>(columns));
        request.setLimit(20);
        request.setReturnTotal(true);
        configure.accept(request);
        if (request.getPostAggregateCalculations() != null) assumeCommonTableExpressionsSupported();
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

    private static double pageAverage(SemanticQueryResponse result) {
        var grand = result.getItems().stream().filter(row -> "grandTotal".equals(row.get("_rowType")))
                .findFirst().orElseThrow();
        return assertInstanceOf(Number.class, grand.get("av"), result.getItems().toString()).doubleValue();
    }

    @Test void explicitGroupMeasuresCanBeComparedInHaving() {
        var reference = execute(List.of("warehouse", "SUM(pieces) AS n", "MIN(orderPieces) AS lo"),
                r -> r.setHaving(List.of(condition("n", ">", Map.of("$field", "lo")))));
        assertEquals(1, reference.getItems().size());
        assertEquals("A", reference.getItems().get(0).get("warehouse"));
        var result = execute(List.of("warehouse", "pieces", "orderPieces"), r -> {
            r.setGroupBy(List.of(new GroupByItem("warehouse", null), new GroupByItem("pieces", "SUM"),
                    new GroupByItem("orderPieces", "MIN")));
            r.setHaving(List.of(condition("pieces", ">", Map.of("$field", "orderPieces"))));
        });
        assertEquals(1, result.getItems().size());
        assertEquals("A", result.getItems().get(0).get("warehouse"));
    }

    private static PostAggregateCalculationDef share(String alias) {
        return new PostAggregateCalculationDef(alias, "ratioToTotal", "n", "grandTotal", "ratio");
    }

    @Test void pageAverageSurvivesPostAggregateWrapping() {
        var columns = List.of("warehouse", "SUM(orderPieces) AS n", "AVG(orderWeight) AS av");
        var plain = execute(columns, r -> {
            r.setWithSubtotals(true);
            r.setReturnTotal(false);
        });
        var wrapped = execute(columns, r -> {
            r.setWithSubtotals(true);
            r.setReturnTotal(false);
            r.setPostAggregateCalculations(List.of(share("share")));
        });
        assertEquals(52.0 / 3, pageAverage(plain), 1e-6);
        assertEquals(pageAverage(plain), pageAverage(wrapped), 1e-6);
    }

    @Test void postAggregateRowTypeMustNotOverwriteUserData() {
        var regular = execute(List.of("warehouse", "SUM(orderPieces) AS n"), r ->
                r.setPostAggregateCalculations(List.of(share("_rowType"))));
        assertInstanceOf(Number.class, value(regular, "A", "_rowType"));
        assertPostAliasRejected("_rowType", true);
    }

    private void assertPostAliasRejected(String alias, boolean withSubtotals) {
        assumeCommonTableExpressionsSupported();
        try {
            var result = execute(List.of("warehouse", "SUM(orderPieces) AS n"), r -> {
                r.setWithSubtotals(withSubtotals);
                r.setPostAggregateCalculations(List.of(share(alias)));
            });
            fail("Expected an alias collision for " + alias + ", got " + result.getItems());
        } catch (RuntimeException error) {
            assertTrue(error.getMessage().contains("COLUMN_OUTPUT_ALIAS_COLLISION"), error.getMessage());
            assertTrue(error.getMessage().contains(alias), error.getMessage());
        }
    }

    @Test void postAggregateCannotOverwriteItsInput() {
        assertPostAliasRejected("n", false);
    }

    @Test void postAggregateCannotHideTheGroupingDimension() {
        assertPostAliasRejected("warehouse", false);
    }

    @Test void aggregateAliasesDifferingOnlyInCaseDoNotDuplicateValues() {
        var control = execute(List.of("warehouse", "SUM(orderPieces) AS n", "SUM(pieces) AS m"), r -> {});
        assertEquals(12, number(totalData(control, "n")), 1e-9);
        assertEquals(3, number(totalData(control, "m")), 1e-9);
        // A dialect may preserve both aliases or the engine may explicitly reject an ambiguous projection.
        try {
            var result = execute(List.of("warehouse", "SUM(orderPieces) AS n", "SUM(pieces) AS N"), r -> {});
            assertEquals(12, number(totalData(result, "n")), 1e-9);
            assertEquals(3, number(totalData(result, "N")), 1e-9);
        } catch (RuntimeException error) {
            assertTrue(error.getMessage().contains("COLUMN_OUTPUT_ALIAS_COLLISION"), error.getMessage());
        }
    }

    @Test void explicitAggregationOfAPropertyIsValidInHaving() {
        var result = execute(List.of("warehouse", "id"), r -> {
            r.setGroupBy(List.of(new GroupByItem("warehouse", null), new GroupByItem("id", "MAX")));
            r.setHaving(List.of(condition("id", ">", 3)));
        });
        assertEquals(1L, result.getTotal());
        assertEquals("A", result.getItems().get(0).get("warehouse"));
    }

    private SemanticQueryResponse shares(String kind, String format, Consumer<SemanticQueryRequest> customize) {
        return execute(List.of("warehouse", "SUM(orderPieces) AS n"), r -> {
            r.setPostAggregateCalculations(List.of(
                    new PostAggregateCalculationDef("share", kind, "n", "grandTotal", format)));
            customize.accept(r);
        });
    }

    private static Object value(SemanticQueryResponse result, String warehouse, String field) {
        return result.getItems().stream().filter(row -> warehouse.equals(row.get("warehouse")))
                .findFirst().orElseThrow().get(field);
    }

    @Test void integerRatiosRetainFractionalShares() {
        var result = shares("ratioToTotal", "ratio", r -> {});
        assertEquals(8, number(value(result, "A", "n")), 1e-9);
        assertEquals(4, number(value(result, "B", "n")), 1e-9);
        assertEquals(2.0 / 3, number(value(result, "A", "share")), 1e-6, result.getItems().toString());
    }

    @Test void cumulativePercentageDoesNotTruncateBeforeScaling() {
        var result = shares("cumulativeRatioToTotal", "percent", r -> {});
        assertEquals(100, number(value(result, "B", "share")), 1e-6);
        assertEquals(200.0 / 3, number(value(result, "A", "share")), 1e-6, result.getItems().toString());
    }

    @Test void shareFilterRetainsTheMajorityWarehouse() {
        var result = shares("ratioToTotal", "ratio",
                r -> r.setPostSlice(List.of(condition("share", ">", 0.5))));
        assertEquals(1L, result.getTotal());
        assertEquals("A", result.getItems().get(0).get("warehouse"));
    }

    @Test void postSliceInExpandsOneBindingPerRank() {
        var result = shares("rankByMeasure", "value",
                r -> r.setPostSlice(List.of(condition("share", "in", List.of(1, 3)))));
        assertEquals(1L, result.getTotal());
        assertEquals("A", result.getItems().get(0).get("warehouse"));
    }

    @Test void postSliceNullCheckDoesNotBindAnOperand() {
        var result = shares("rankByMeasure", "value",
                r -> r.setPostSlice(List.of(condition("share", "is not null", null))));
        assertEquals(2L, result.getTotal());
    }

    @Test void nestedAggregateExpressionIsAValidRatioInput() {
        var columns = List.of("warehouse", "SUM(IF(pieces>0,orderWeight,0)) AS n");
        var control = execute(columns, r -> {});
        assertEquals(32, number(value(control, "A", "n")), 1e-9);
        assertEquals(0, number(value(control, "B", "n")), 1e-9);
        var result = execute(columns, r ->
                r.setPostAggregateCalculations(List.of(share("share"))));
        assertEquals(1.0, number(value(result, "A", "share")), 1e-9);
    }

    @Test void havingFieldComparisonSupportsAConditionalAggregate() {
        var fields = List.of("warehouse", "SUM(IF(warehouse=='A',pieces,0)) AS n", "MIN(orderPieces) AS lo");
        var plain = execute(fields, r -> {});
        assertEquals(3, number(value(plain, "A", "n")), 1e-9);
        assertEquals(2, number(value(plain, "A", "lo")), 1e-9);
        assertEquals(0, number(value(plain, "B", "n")), 1e-9);
        var filtered = execute(fields, r ->
                r.setHaving(List.of(condition("n", ">", Map.of("$field", "lo")))));
        assertEquals(1L, filtered.getTotal());
        assertEquals("A", filtered.getItems().get(0).get("warehouse"));
    }

    @Test void pageAverageSurvivesWindowRanking() {
        assumeCommonTableExpressionsSupported();
        var rank = new CalculatedFieldDef("warehouseRank", "RANK()");
        rank.setWindowOrderBy(List.of(new WindowOrderDef("av", "desc")));
        var result = execute(List.of("warehouse", "AVG(orderWeight) AS av", "warehouseRank"), r -> {
            r.setCalculatedFields(List.of(rank));
            r.setWithSubtotals(true);
            r.setReturnTotal(false);
        });
        assertEquals(1, number(value(result, "B", "warehouseRank")), 1e-9);
        assertEquals(52.0 / 3, pageAverage(result), 1e-6);
    }

    @Test void windowAverageHonorsExplicitAscendingOrderAndKeepsWeightsPrivate() {
        assumeCommonTableExpressionsSupported();
        var rank = new CalculatedFieldDef("ascendingRank", "RANK()");
        rank.setWindowOrderBy(List.of(new WindowOrderDef("av", "asc")));
        var result = execute(List.of("warehouse", "AVG(orderWeight) AS av", "ascendingRank"), r -> {
            r.setCalculatedFields(List.of(rank));
            r.setWithSubtotals(true);
            r.setReturnTotal(false);
        });
        assertEquals(1, number(value(result, "A", "ascendingRank")), 1e-9);
        assertEquals(52.0 / 3, pageAverage(result), 1e-6);
        assertTrue(result.getItems().stream().flatMap(row -> row.keySet().stream())
                .noneMatch(key -> key.startsWith("__foggy_")));
    }

    @Test void postSliceNotInAliasPreservesParameterOrderWithOtherPredicates() {
        var result = shares("rankByMeasure", "value", r -> r.setPostSlice(List.of(
                condition("share", "nin", List.of(2, 3)), condition("share", ">=", 1))));
        assertEquals(1L, result.getTotal());
        assertEquals("A", result.getItems().get(0).get("warehouse"));
    }
}
