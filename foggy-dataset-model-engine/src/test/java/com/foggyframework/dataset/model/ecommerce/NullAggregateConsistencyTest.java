package com.foggyframework.dataset.model.ecommerce;

import com.foggyframework.dataset.model.def.query.request.CalculatedFieldDef;
import com.foggyframework.dataset.model.semantic.domain.SemanticQueryRequest;
import com.foggyframework.dataset.model.semantic.domain.SemanticQueryRequest.GroupByItem;
import com.foggyframework.dataset.model.semantic.domain.SemanticQueryRequest.OrderItem;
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

import static org.junit.jupiter.api.Assertions.*;

class NullAggregateConsistencyTest extends EcommerceTestSupport {
    @Resource private SemanticQueryServiceV3 service;

    private SemanticQueryResponse query(String expression, boolean grouped, boolean empty, boolean total) {
        var request = new SemanticQueryRequest();
        var columns = new ArrayList<String>();
        if (grouped) {
            columns.add("warehouse");
            request.setGroupBy(List.of(new GroupByItem("warehouse", null)));
            var order = new OrderItem();
            order.setField("warehouse");
            order.setDir("asc");
            request.setOrderBy(List.of(order));
        }
        columns.add("v");
        request.setColumns(columns);
        request.setCalculatedFields(List.of(new CalculatedFieldDef("v", expression)));
        if (empty) {
            var filter = new SliceItem();
            filter.setField("id");
            filter.setOp(">");
            filter.setValue(10);
            request.setSlice(List.of(filter));
        }
        request.setReturnTotal(total);
        request.setLimit(10);
        return service.queryModel("RowFormulaMeasurementQuery", request, "execute", SemanticRequestContext.empty());
    }

    private static void check(Map<?, ?> row, boolean count) {
        assertTrue(row.containsKey("v"));
        if (count) assertEquals(0L, ((Number) row.get("v")).longValue());
        else assertNull(row.get("v"));
    }

    @ParameterizedTest @ValueSource(strings = {"SUM", "AVG", "COUNT"})
    void bareNullMatchesTypedNullForEmptyAndNonemptyInputs(String fn) {
        for (boolean grouped : List.of(true, false)) {
            for (boolean empty : List.of(true, false)) {
                var expected = query(fn + "(NULLIF(id,id))", grouped, empty, true);
                var result = query(fn + "(NULL)", grouped, empty, true);
                int rows = grouped ? (empty ? 0 : 2) : 1;
                assertEquals(rows, result.getItems().size());
                assertEquals((long) rows, result.getTotal());
                assertEquals(expected.getItems(), result.getItems());
                assertEquals(expected.getTotalData(), result.getTotalData());
                for (var row : result.getItems()) check(row, fn.equals("COUNT"));
                check((Map<?, ?>) result.getTotalData(), rows > 0 && fn.equals("COUNT"));
            }
        }
    }

    @ParameterizedTest @ValueSource(strings = {"MIN", "MAX"})
    void ambiguousExtremaRequireATypeButTypedAllNullInputIsValid(String fn) {
        for (String expression : List.of(fn + "(NULL)", fn + "((null))", fn + "(NULL) + 1")) {
            var error = assertThrows(RuntimeException.class, () -> query(expression, true, false, true));
            assertTrue(error.getMessage().contains("UNTYPED_NULL_AGGREGATE"), error::getMessage);
        }
        var typed = query(fn + "(NULLIF(id,id))", true, false, true);
        assertEquals(2, typed.getItems().size());
        typed.getItems().forEach(row -> check(row, false));
        check((Map<?, ?>) typed.getTotalData(), false);
    }

    @ParameterizedTest @ValueSource(strings = {"COUNTD", "COUNT_DISTINCT"})
    void distinctCountIgnoresTheNullLiteral(String fn) {
        var result = query(fn + "(null)", false, false, false);
        assertEquals(1, result.getItems().size());
        check(result.getItems().get(0), true);
    }

    @Test void nullBranchesPreserveTheOtherOperandAndFormulaTotals() {
        var conditional = query("SUM(IF(id > 2, id, NULL))", false, false, true);
        assertEquals(7, ((Number) conditional.getItems().get(0).get("v")).intValue());
        var empty = query("AVG(IF(id > 0, NULL, id))", false, false, true);
        check(empty.getItems().get(0), false);
        var increment = query("COUNT(NULL) + 1", false, false, true);
        assertEquals(1, ((Number) ((Map<?, ?>) increment.getTotalData()).get("v")).intValue());
    }

    @Test void quotedNullIsStillAValue() {
        var result = query("COUNT('NULL')", false, false, false);
        assertEquals(4, ((Number) result.getItems().get(0).get("v")).intValue());
    }
}
