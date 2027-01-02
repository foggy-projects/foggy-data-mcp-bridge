package com.foggyframework.dataset.model.ecommerce;

import com.foggyframework.dataset.model.def.query.request.CalculatedFieldDef;
import com.foggyframework.dataset.model.def.query.request.WindowOrderDef;
import com.foggyframework.dataset.model.semantic.domain.SemanticQueryRequest;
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

    private static Object inWarehouse(SemanticQueryResponse response, String warehouse, String field) {
        return response.getItems().stream().filter(row -> warehouse.equals(row.get("warehouse")))
                .findFirst().orElseThrow().get(field);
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

}
