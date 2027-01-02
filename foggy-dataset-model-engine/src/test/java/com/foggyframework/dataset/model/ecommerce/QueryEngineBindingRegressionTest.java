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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/** Semantic query regressions on four rows, including one NULL weight in warehouse A. */
class QueryEngineBindingRegressionTest extends EcommerceTestSupport {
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

    private void checkWindowQuery(List<String> columns, Consumer<SemanticQueryRequest> configure,
                                  Consumer<SemanticQueryResponse> verify) {
        if (supportsWindowFunctions()) {
            verify.accept(execute(columns, configure));
        } else {
            var failure = assertThrows(RuntimeException.class, () -> execute(columns, configure));
            assertTrue(failure.getMessage().contains("WINDOW_RESULT_STAGE_WINDOW_FUNCTION_UNSUPPORTED"),
                    failure::getMessage);
        }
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

    @Test
    void conditionalMeasureHavingUsesTheSelectedExpression() {
        var result = execute(List.of("warehouse",
                "SUM(IF(pieces==0,orderPieces,0)) AS orderPieces"),
                r -> r.setHaving(List.of(condition("orderPieces", ">", 0))));
        assertEquals(List.of("B"), result.getItems().stream().map(row -> row.get("warehouse")).toList());
    }

    @Test
    void havingResolvesShadowedAliasOnRightHandSide() {
        var result = execute(List.of("warehouse", "SUM(pieces) AS n",
                "SUM(IF(pieces==0,orderPieces,0)) AS orderPieces"),
                r -> r.setHaving(List.of(condition("n", ">", Map.of("$field", "orderPieces")))));
        assertEquals(List.of("A"), result.getItems().stream().map(row -> row.get("warehouse")).toList());
    }

    @Test
    void formulaTotalPreservesTheModelRowCount() {
        var result = execute(List.of("warehouse", "orderWeight", "adjusted"), r -> {
            r.setCalculatedFields(List.of(new CalculatedFieldDef("adjusted", "orderWeight + 1")));
            r.setGroupBy(List.of(new GroupByItem("warehouse", null), new GroupByItem("orderWeight", "COUNT")));
        });
        assertEquals(4, number(inWarehouse(result, "A", "adjusted")), 1e-9);
        assertEquals(4, number(totalData(result, "orderWeight")), 1e-9);
        assertEquals(5, number(totalData(result, "adjusted")), 1e-9);
    }

    @Test
    void explicitCountOfFieldStillIgnoresNulls() {
        var result = execute(List.of("warehouse", "COUNT(orderWeight) + 1 AS adjusted"), r -> {});
        assertEquals(3, number(inWarehouse(result, "A", "adjusted")), 1e-9);
        assertEquals(4, number(totalData(result, "adjusted")), 1e-9);
    }

    @Test
    void groupByOnBaseFieldAppliesToRenamedProjection() {
        var result = execute(List.of("warehouse", "orderPieces AS n"), r ->
                r.setGroupBy(List.of(new GroupByItem("warehouse", null), new GroupByItem("orderPieces", "SUM"))));
        assertEquals(2, result.getItems().size(), result.getItems().toString());
        assertEquals(8, number(inWarehouse(result, "A", "n")), 1e-9);
        assertEquals(12, number(totalData(result, "n")), 1e-9);
    }

    @Test
    void conflictingAggregationsOnSourceAndAliasAreRejected() {
        var failure = assertThrows(RuntimeException.class, () -> execute(List.of("warehouse", "orderPieces AS n"),
                r -> r.setGroupBy(List.of(new GroupByItem("warehouse", null),
                        new GroupByItem("orderPieces", "SUM"), new GroupByItem("n", "MAX")))));
        assertTrue(failure.getMessage().contains("Conflicting groupBy aggregations"), failure::getMessage);
    }

    @Test
    void havingOnCountOfTextBindsANumericThreshold() {
        var result = execute(List.of("id", "warehouse"), r -> {
            r.setGroupBy(List.of(new GroupByItem("id", null), new GroupByItem("warehouse", "COUNT")));
            r.setHaving(List.of(condition("warehouse", ">", 0)));
        });
        assertEquals(4L, result.getTotal());
    }

    @Test
    void countDistinctOfTextUsesNumericListParameters() {
        var result = execute(List.of("id", "warehouse"), r -> {
            r.setReturnTotal(false); // Distinct counts cannot be merged across groups.
            r.setGroupBy(List.of(new GroupByItem("id", null), new GroupByItem("warehouse", "COUNT_DISTINCT")));
            r.setHaving(List.of(condition("warehouse", "in", List.of("1", "2"))));
        });
        assertEquals(4, result.getItems().size());
    }

    @Test
    void ratioOfIntegerSumsPreservesFractions() {
        var result = execute(List.of("warehouse", "SUM(pieces) / SUM(orderPieces) AS share",
                "SUM(orderPieces) / SUM(pieces) AS inverseShare"), r -> {});
        assertAll(
                () -> assertEquals(3.0 / 8, number(inWarehouse(result, "A", "share")), 1e-9),
                () -> assertEquals(8.0 / 3, number(inWarehouse(result, "A", "inverseShare")), 1e-9),
                () -> assertEquals(3.0 / 12, number(totalData(result, "share")), 1e-9));
    }

    @Test
    void detailDivisionKeepsFractionAndZeroDenominatorReturnsNull() {
        var detail = execute(List.of("id", "pieces / orderPieces AS fraction"),
                r -> r.setSlice(List.of(condition("id", "=", 1))));
        assertEquals(0.5, number(detail.getItems().get(0).get("fraction")), 1e-9);
        var grouped = execute(List.of("warehouse", "SUM(orderPieces) / SUM(pieces) AS fraction"),
                r -> r.setSlice(List.of(condition("warehouse", "=", "B"))));
        assertNull(inWarehouse(grouped, "B", "fraction"));
        assertNull(totalData(grouped, "fraction"));
    }

    private static SemanticQueryRequest.OrderItem descending(String field) {
        var item = new SemanticQueryRequest.OrderItem();
        item.setField(field);
        item.setDir("desc");
        return item;
    }

    @Test
    void postAggregateKeepsOrderBoundThroughAnAlias() {
        var columns = List.of("warehouse AS wh", "SUM(orderPieces) AS n");
        Consumer<SemanticQueryRequest> firstPage = r -> {
            r.setLimit(1);
            r.setOrderBy(List.of(descending("warehouse")));
        };
        var plain = execute(columns, firstPage);
        assertEquals("B", plain.getItems().get(0).get("wh"));
        Consumer<SemanticQueryRequest> withShare = r -> r.setPostAggregateCalculations(List.of(
                new PostAggregateCalculationDef("share", "ratioToTotal", "n", "grandTotal", "ratio")));
        checkWindowQuery(columns, firstPage.andThen(withShare),
                post -> assertEquals("B", post.getItems().get(0).get("wh")));
        checkWindowQuery(columns, firstPage.andThen(withShare).andThen(r ->
                        r.setOrderBy(List.of(descending("share"), descending("warehouse")))),
                post -> assertEquals("A", post.getItems().get(0).get("wh")));
    }

    @Test
    void windowReadsTheSameStageColumnWhetherSelectedOrHidden() {
        Consumer<SemanticQueryRequest> window = r -> {
            var previous = new CalculatedFieldDef("prev", "LAG(orderPieces)");
            previous.setWindowOrderBy(List.of(new WindowOrderDef("id", "asc")));
            r.setCalculatedFields(List.of(previous));
            r.setSlice(List.of(condition("id", ">", 1)));
            r.setOrderBy(List.of(descending("id")));
        };
        checkWindowQuery(List.of("id", "prev"), window, hidden -> {
            var visible = execute(List.of("id", "orderPieces", "prev"), window);
            assertEquals(3L, hidden.getTotal());
            assertEquals(visible.getTotal(), hidden.getTotal());
            for (int i = 0; i < 3; i++) {
                var row = hidden.getItems().get(i);
                assertFalse(row.containsKey("orderPieces"));
                assertEquals(4 - i, number(row.get("id")));
                assertEquals(visible.getItems().get(i).get("prev"), row.get("prev"));
                if (i == 2) assertNull(row.get("prev"));
                else assertEquals(4, number(row.get("prev")));
            }
        });
    }

    @Test
    void windowKeepsAnUnselectedDetailOrderFieldAvailable() {
        checkWindowQuery(List.of("warehouse", "rn"), r -> {
            var rank = new CalculatedFieldDef("rn", "RANK()");
            rank.setWindowOrderBy(List.of(new WindowOrderDef("id", "asc")));
            r.setCalculatedFields(List.of(rank));
            r.setOrderBy(List.of(descending("orderPieces"), descending("id")));
            r.setLimit(1);
        }, result -> {
            // The two rows with four pieces have ids 2 and 3. The descending id tie-break selects 3.
            assertEquals(3, number(result.getItems().get(0).get("rn")), 1e-9);
            assertFalse(result.getItems().get(0).containsKey("orderPieces"));
        });
    }

    @Test
    void aggregateFieldComparisonInSliceMatchesHaving() {
        var fields = List.of("warehouse", "SUM(pieces) AS n", "MIN(orderPieces) AS lo");
        var control = execute(fields, r -> r.setHaving(List.of(condition("n", ">", Map.of("$field", "lo")))));
        assertEquals("A", control.getItems().get(0).get("warehouse"));
        var result = execute(fields, r -> r.setSlice(List.of(condition("n", ">", Map.of("$field", "lo")))));
        assertEquals(control.getItems(), result.getItems());
    }

    @Test
    void sliceCannotCompareAnAggregateAliasToARow() {
        var failure = assertThrows(RuntimeException.class, () ->
                execute(List.of("warehouse", "SUM(pieces) AS n"),
                        r -> r.setSlice(List.of(condition("id", ">", Map.of("$field", "n"))))));
        assertTrue(failure.getMessage().contains("MIXED_ROW_AND_AGGREGATE_SLICE"), failure::getMessage);
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 0})
    void totalsOnlyRequestDoesNotClaimNoMatches(int limit) {
        var result = execute(List.of("warehouse", "id"), r -> r.setLimit(limit));
        assertEquals(4L, result.getPagination().getTotalCount());
        assertTrue(result.getItems().isEmpty());
        assertFalse(result.getPagination().getHasMore());
        assertEquals("未请求明细，共 4 条", result.getPagination().getRangeDescription());
        if (result.getSemantic() != null) {
            assertNotEquals("NO_MATCHING_ROWS", result.getSemantic().getEmptyReason());
        }
    }

    @Test
    void totalsOnlyRequestStillReportsKnownEmptySet() {
        var result = execute(List.of("id"), r -> {
            r.setLimit(-1);
            r.setSlice(List.of(condition("id", "=", 12345)));
        });
        assertEquals(0L, result.getPagination().getTotalCount());
        assertEquals("NO_MATCHING_ROWS", result.getSemantic().getEmptyReason());
    }
}
