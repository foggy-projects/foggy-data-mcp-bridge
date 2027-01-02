package com.foggyframework.dataset.model.ecommerce;

import com.foggyframework.dataset.model.def.query.request.CalculatedFieldDef;
import com.foggyframework.dataset.model.def.query.request.WindowOrderDef;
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
}
