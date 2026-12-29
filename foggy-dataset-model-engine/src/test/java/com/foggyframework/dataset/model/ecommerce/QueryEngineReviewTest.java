package com.foggyframework.dataset.model.ecommerce;

import com.foggyframework.dataset.model.def.query.request.CalculatedFieldDef;
import com.foggyframework.dataset.model.semantic.domain.SemanticQueryRequest;
import com.foggyframework.dataset.model.semantic.domain.SemanticQueryRequest.GroupByItem;
import com.foggyframework.dataset.model.semantic.domain.SemanticQueryRequest.SliceItem;
import com.foggyframework.dataset.model.semantic.domain.SemanticQueryResponse;
import com.foggyframework.dataset.model.semantic.domain.SemanticRequestContext;
import com.foggyframework.dataset.model.semantic.service.SemanticQueryServiceV3;
import com.foggyframework.fsscript.parser.spi.Exp;
import jakarta.annotation.Resource;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/** End-to-end regressions for grouped queries, totals and pagination across the JDBC dialects. */
class QueryEngineReviewTest extends EcommerceTestSupport {
    private static final String STOCK = "RowFormulaMeasurementQuery";
    private static final String SALES = "OrderSalesSiblingAggregateQueryModel";
    @Resource private SemanticQueryServiceV3 service;

    private SemanticQueryResponse execute(String model, List<String> columns,
                                          Consumer<SemanticQueryRequest> configure) {
        var request = new SemanticQueryRequest();
        request.setColumns(new ArrayList<>(columns));
        request.setLimit(20);
        request.setReturnTotal(true);
        configure.accept(request);
        return service.queryModel(model, request, "execute", SemanticRequestContext.empty());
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

    private static CalculatedFieldDef calc(String name, String expression) {
        var field = new CalculatedFieldDef();
        field.setName(name);
        field.setExpression(expression);
        return field;
    }

    private Map<String, Object> calculation(CalculatedFieldDef result) {
        return execute(STOCK, List.of("id", "baseValue", "finalValue"), r -> {
            r.setCalculatedFields(List.of(calc("baseValue", "id + 1"), result));
            r.setReturnTotal(false);
            r.setSlice(List.of(condition("id", "=", 1)));
        }).getItems().get(0);
    }

    @Test void concurrentFormulasUseOnlyTheirOwnDependencies() throws Exception {
        var control = calculation(calc("finalValue", "baseValue * 2"));
        assertEquals(4, number(control.get("finalValue")), 1e-9);
        var firstBound = new CountDownLatch(1);
        var secondComplete = new CountDownLatch(1);
        // Only schedule the two real queries. Keep the expression and its AST unchanged.
        var result = new CalculatedFieldDef() {
            @Override public Exp getCompiledExp() {
                boolean compiling = StackWalker.getInstance().walk(frames ->
                        frames.anyMatch(f -> f.getMethodName().equals("doProcessCalculatedField")));
                if (compiling) {
                    firstBound.countDown();
                    try {
                        assertTrue(secondComplete.await(10, TimeUnit.SECONDS), "Second query stalled");
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(interrupted);
                    }
                }
                return super.getCompiledExp();
            }
        };
        result.setName("finalValue");
        result.setExpression("baseValue * 2");
        var executor = Executors.newSingleThreadExecutor();
        try {
            var first = executor.submit(() -> calculation(result));
            try {
                assertTrue(firstBound.await(10, TimeUnit.SECONDS), "Check the compiler hook");
                var second = execute(STOCK, List.of("id", "baseValue"), r -> {
                    r.setCalculatedFields(List.of(calc("baseValue", "id + 100")));
                    r.setReturnTotal(false);
                    r.setSlice(List.of(condition("id", "=", 1)));
                });
                assertEquals(101, number(second.getItems().get(0).get("baseValue")), 1e-9);
            } finally {
                secondComplete.countDown();
            }
            assertEquals(control, first.get(10, TimeUnit.SECONDS));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test void outerHavingDoesNotFilterIndividualOrders() {
        var reference = execute(SALES, List.of("SUM(aAmount) AS amount", "SUM(aQuantity) AS qty"),
                r -> r.setHaving(List.of(condition("amount", ">", 10000))));
        assertEquals(1, reference.getItems().size());
        var actual = execute(SALES, List.of("aAmount", "aQuantity"), r -> {
            r.setGroupBy(List.of(new GroupByItem("aAmount", "SUM"), new GroupByItem("aQuantity", "SUM")));
            r.setHaving(List.of(condition("aAmount", ">", 10000)));
        });
        assertEquals(1, actual.getItems().size());
        assertEquals(number(reference.getItems().get(0).get("amount")),
                number(actual.getItems().get(0).get("aAmount")), 1e-6);
    }

    @Test void distinctTotalsPreserveAllDistinctKeys() {
        var response = execute(STOCK, List.of("id", "pieces"), r -> {
            r.setDistinct(true);
            r.setLimit(2);
        });
        assertAll(() -> assertEquals(4L, response.getTotal()),
                () -> assertTrue(response.getPagination().getHasMore()),
                () -> assertEquals(3, number(totalData(response, "pieces")), 1e-9));
    }

    @Test void groupAggregationMatchesExplicitExpressions() {
        var response = execute(STOCK, List.of("warehouse", "pieces", "orderPieces"), r ->
                r.setGroupBy(List.of(new GroupByItem("warehouse", null),
                        new GroupByItem("pieces", "MAX"), new GroupByItem("orderPieces", "SUM"))));
        var a = response.getItems().stream().filter(row -> "A".equals(row.get("warehouse")))
                .findFirst().orElseThrow();
        assertAll(() -> assertEquals(1, number(a.get("pieces")), 1e-9),
                () -> assertEquals(8, number(a.get("orderPieces")), 1e-9));
    }

    @Test void inlineSumTotalIsIndependentOfOtherProjections() {
        var simple = execute(STOCK, List.of("warehouse", "SUM(orderPieces) AS n"), r -> {});
        var mixed = execute(STOCK, List.of("warehouse", "SUM(orderPieces) AS n", "AVG(pieces) AS av"), r -> {});
        assertEquals(12, number(totalData(mixed, "n")), 1e-9);
        assertEquals(totalData(mixed, "n"), totalData(simple, "n"));
    }

    @Test void explicitAggregateIsAlsoUsedByHavingAndTotals() {
        var response = execute(STOCK, List.of("warehouse", "orderPieces"), r -> {
            r.setGroupBy(List.of(new GroupByItem("warehouse", null), new GroupByItem("orderPieces", "SUM")));
            r.setHaving(List.of(condition("orderPieces", ">", 6)));
        });
        assertEquals(1L, response.getTotal());
        assertEquals("A", response.getItems().get(0).get("warehouse"));
        assertEquals(8, number(totalData(response, "orderPieces")), 1e-9);
    }

    @Test void rowFormulaRespectsExplicitAggregationInHaving() {
        var response = execute(STOCK, List.of("warehouse", "weight"), r -> {
            r.setGroupBy(List.of(new GroupByItem("warehouse", null), new GroupByItem("weight", "MAX")));
            r.setHaving(List.of(condition("weight", "<", 7)));
            r.setWithSubtotals(true);
        });
        assertEquals(2L, response.getTotal());
        assertEquals(6, number(totalData(response, "weight")), 1e-9);
        assertEquals(6, number(response.getItems().get(2).get("weight")), 1e-9);
    }

    @Test void metricNamedTotalDoesNotChangePagination() {
        var response = execute(STOCK, List.of("warehouse", "SUM(orderPieces) AS total",
                "AVG(pieces) AS av"), r -> {});
        assertEquals(2, response.getItems().size());
        assertEquals(2L, response.getPagination().getTotalCount());
        assertFalse(response.getPagination().getHasMore());
        assertEquals(12, number(totalData(response, "total")), 1e-9);
        assertFalse(((Map<?, ?>) response.getTotalData()).containsKey("__foggy_row_count"));
    }

    @Test void simpleTotalsKeepCountSeparateFromPublicMetric() {
        var response = execute(STOCK, List.of("warehouse", "SUM(orderPieces) AS total",
                "COUNT(orderWeight) AS n", "MIN(orderPieces) AS lo", "MAX(orderPieces) AS hi"), r -> {});
        assertEquals(2L, response.getTotal());
        assertEquals(12, number(totalData(response, "total")), 1e-9);
        assertEquals(3, number(totalData(response, "n")), 1e-9);
        assertEquals(2, number(totalData(response, "lo")), 1e-9);
        assertEquals(4, number(totalData(response, "hi")), 1e-9);
    }

    @Test void unselectedFilterColumnSurvivesRelationPruning() {
        Consumer<SemanticQueryRequest> filter =
                r -> r.setSlice(List.of(condition("aQuantity", "is null", null)));
        var control = execute(SALES, List.of("orderId", "aAmount", "aQuantity"), filter);
        assertTrue(control.getTotal() > 0);
        var actual = execute(SALES, List.of("orderId", "aAmount"), filter);
        assertEquals(control.getTotal(), actual.getTotal());
        assertTrue(actual.getItems().stream().noneMatch(row -> row.containsKey("aQuantity")));
    }

    @Test void orFilterKeepsBothRelationColumns() {
        Consumer<SemanticQueryRequest> filter = r -> {
            var or = new SliceItem();
            or.setOr(List.of(condition("aQuantity", ">", 2), condition("aAmount", ">", 500)));
            r.setSlice(List.of(or));
        };
        var control = execute(SALES, List.of("orderId", "aAmount", "aQuantity"), filter);
        assertTrue(control.getTotal() > 0);
        assertEquals(control.getTotal(), execute(SALES, List.of("orderId", "aAmount"), filter).getTotal());
    }

    @Test void grandAverageAndTotalDataAgreeOnAllGroups() {
        var response = execute(STOCK, List.of("warehouse", "AVG(pieces) AS av"),
                r -> r.setWithSubtotals(true));
        var grand = response.getItems().stream().filter(row -> "grandTotal".equals(row.get("_rowType")))
                .findFirst().orElseThrow();
        assertEquals(0.75, number(totalData(response, "av")), 1e-9);
        assertEquals(0.75, number(grand.get("av")), 1e-9);
    }

    @Test void syntheticRowsDoNotConsumeNextPage() {
        var response = execute(STOCK, List.of("warehouse", "AVG(pieces) AS av"), r -> {
            r.setWithSubtotals(true);
            r.setLimit(1);
        });
        assertEquals(2L, response.getPagination().getTotalCount());
        assertEquals(1, response.getPagination().getReturned());
        assertTrue(response.getPagination().getHasMore());
        assertEquals(0.75, number(response.getItems().get(1).get("av")), 1e-9);
        assertTrue(response.getSchema().getSummary().contains("返回 1 条数据"));
    }

    @Test void grandAverageWithoutTotalDataWeightsNonNullInputs() {
        var response = execute(STOCK, List.of("warehouse", "AVG(orderWeight) AS av"), r -> {
            r.setWithSubtotals(true);
            r.setReturnTotal(false);
        });
        assertNull(response.getTotalData());
        assertEquals(52.0 / 3, number(response.getItems().get(2).get("av")), 1e-9);
        assertTrue(response.getItems().stream().flatMap(row -> row.keySet().stream())
                .noneMatch(name -> name.startsWith("__foggy_")));
    }

    @Test void subtotalUsesWeightsWithinEachWarehouse() {
        // A has two inputs (2, 4) in bucket 0 and one input (2) in bucket 1.
        var response = execute(STOCK, List.of("warehouse", "IF(id>2,1,0) AS bucket",
                "AVG(orderPieces) AS av"), r -> r.setWithSubtotals(true));
        var subtotal = response.getItems().stream().filter(row ->
                "subtotal".equals(row.get("_rowType")) && "A".equals(row.get("warehouse")))
                .findFirst().orElseThrow();
        assertEquals(8.0 / 3, number(subtotal.get("av")), 1e-9);
        assertEquals(3, response.getPagination().getReturned());
    }

    @Test void nonContiguousRowsGetOneSubtotalPerWarehouse() {
        var response = execute(STOCK, List.of("warehouse", "id", "SUM(pieces) AS n"), r -> {
            r.setWithSubtotals(true);
            var order = new SemanticQueryRequest.OrderItem();
            order.setField("id");
            order.setDir("asc");
            r.setOrderBy(List.of(order));
        });
        var subtotals = response.getItems().stream().filter(row ->
                "subtotal".equals(row.get("_rowType")) && "A".equals(row.get("warehouse"))).toList();
        assertEquals(1, subtotals.size());
        assertEquals(3, number(subtotals.get(0).get("n")), 1e-9);
        assertEquals(List.of(1, 2, 3, 4), response.getItems().stream()
                .filter(row -> "data".equals(row.get("_rowType")))
                .map(row -> ((Number) row.get("id")).intValue()).toList());
    }

    @Test void modelMeasureParticipatesInGrandTotal() {
        var response = execute(STOCK, List.of("warehouse", "weight"), r -> {
            r.setWithSubtotals(true);
            r.setGroupBy(List.of(new GroupByItem("warehouse", null)));
        });
        assertTrue(response.getItems().stream().anyMatch(row -> "grandTotal".equals(row.get("_rowType"))
                && number(row.get("weight")) == 11.0));
    }

    @Test void detailRowsAreNotDescribedAsOverallAggregates() {
        var response = execute(STOCK, List.of("id", "pieces"), r -> r.setReturnTotal(false));
        assertEquals(4, response.getItems().size());
        String summary = response.getSchema().getSummary();
        assertFalse(summary != null && summary.contains("整体汇总"), summary);
        var aggregate = execute(STOCK, List.of("SUM(pieces) AS n"), r -> r.setReturnTotal(false));
        assertEquals(1, aggregate.getItems().size());
        assertTrue(aggregate.getSchema().getSummary().contains("整体汇总"));
    }

    @Test void requestedZeroTotalIsKnown() {
        var result = execute(STOCK, List.of("id", "warehouse"),
                r -> r.setSlice(List.of(condition("id", ">", 999))));
        assertEquals(0L, result.getPagination().getTotalCount());
        assertEquals("NO_MATCHING_ROWS", result.getSemantic().getEmptyReason());
        assertTrue(result.getSemantic().getShouldAnswerDirectly());
        var unknown = execute(STOCK, List.of("id"), r -> r.setReturnTotal(false));
        assertNull(unknown.getPagination().getTotalCount());
    }

    @Test void emptyPageDoesNotClaimThereAreNoMatches() {
        for (boolean total : List.of(true, false)) {
            var result = execute(STOCK, List.of("id", "warehouse"), r -> {
                r.setStart(4);
                r.setLimit(2);
                r.setReturnTotal(total);
            });
            if (total) assertEquals(4L, result.getTotal());
            assertEquals(0, result.getPagination().getReturned());
            assertEquals("PAGE_OUT_OF_RANGE", result.getSemantic().getEmptyReason());
            assertFalse(result.getSemantic().getShouldAnswerDirectly());
        }
    }

    @Test void subtotalRowTypeCannotOverwriteAUserMetric() {
        var cols = List.of("warehouse", "SUM(orderPieces) AS _rowType");
        var error = assertThrows(RuntimeException.class,
                () -> execute(STOCK, cols, r -> r.setWithSubtotals(true)));
        assertTrue(error.getMessage().contains("_rowType"), error.getMessage());
        var regular = execute(STOCK, cols, r -> {});
        assertEquals(12, number(totalData(regular, "_rowType")), 1e-9);
    }

    @Test void textExtremaPreserveTheActualValuesOnPageTotals() {
        var result = execute(STOCK, List.of("id", "MIN(warehouse) AS firstWarehouse",
                "MAX(warehouse) AS lastWarehouse"), r -> {
            r.setWithSubtotals(true);
            r.setReturnTotal(false);
        });
        var grand = result.getItems().stream().filter(row -> "grandTotal".equals(row.get("_rowType")))
                .findFirst().orElseThrow();
        assertEquals("A", grand.get("firstWarehouse"));
        assertEquals("B", grand.get("lastWarehouse"));
    }

    @Test void countRowsAndCountNullableValuesHaveDifferentContracts() {
        var all = execute(STOCK, List.of("warehouse", "orderWeight"), r -> r.setGroupBy(List.of(
                new GroupByItem("warehouse", null), new GroupByItem("orderWeight", "COUNT"))));
        var nonNull = execute(STOCK, List.of("warehouse", "COUNT(orderWeight) AS n"), r -> {});
        assertEquals(4, number(totalData(all, "orderWeight")), 1e-9);
        assertEquals(3, number(totalData(nonNull, "n")), 1e-9);
    }

    @Test void conditionalExpressionDoesNotSilentlyAcceptAssignment() {
        var error = assertThrows(RuntimeException.class, () ->
                execute(STOCK, List.of("id", "IF(id=2,1,0) AS bucket"), r -> r.setReturnTotal(false)));
        assertTrue(error.getMessage().contains("=="), error.getMessage());
        var valid = execute(STOCK, List.of("id", "IF(id==2,1,0) AS bucket"), r -> r.setReturnTotal(false));
        assertEquals(1, valid.getItems().stream().filter(row -> number(row.get("bucket")) == 1).count());
    }
}
