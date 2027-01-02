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

class ComputedKeyHavingConsistencyTest extends EcommerceTestSupport {
    @Resource private SemanticQueryServiceV3 service;

    private static SemanticQueryRequest query(String expression, boolean total) {
        var r = new SemanticQueryRequest();
        r.setColumns(new ArrayList<>(List.of("warehouse", "k", "n")));
        r.setCalculatedFields(List.of(new CalculatedFieldDef("k", expression),
                new CalculatedFieldDef("n", "SUM(orderPieces)")));
        r.setGroupBy(List.of(new GroupByItem("warehouse", null), new GroupByItem("k", null)));
        r.setReturnTotal(total);
        var key = new OrderItem();
        key.setField("k");
        key.setDir("asc");
        var tie = new OrderItem();
        tie.setField("warehouse");
        tie.setDir("asc");
        r.setOrderBy(List.of(key, tie));
        r.setLimit(20);
        return r;
    }

    private static SliceItem filter(String field, String op, Object value) {
        var f = new SliceItem();
        f.setField(field);
        f.setOp(op);
        f.setValue(value);
        return f;
    }

    private SemanticQueryResponse execute(SemanticQueryRequest r) {
        return service.queryModel("RowFormulaMeasurementQuery", r, "execute", SemanticRequestContext.empty());
    }

    private static List<Integer> values(SemanticQueryResponse result, String key) {
        return result.getItems().stream().map(row -> ((Number) row.get(key)).intValue()).toList();
    }

    private static void totals(SemanticQueryResponse result, long count, int sum) {
        assertEquals(count, result.getTotal());
        assertEquals(sum, ((Number) ((Map<?, ?>) result.getTotalData()).get("n")).intValue());
    }

    @ParameterizedTest @ValueSource(strings = {"id+1", "id*2", "id+0", "COALESCE(id,0)", "ABS(id)", "id%2"})
    void keyHavingAndRowFilterSelectTheSameGroups(String expression) {
        for (boolean total : List.of(false, true)) {
            boolean remainder = expression.equals("id%2");
            int threshold = remainder ? 0 : 2;
            var before = query(expression, total);
            before.setSlice(List.of(filter("k", ">", threshold)));
            var after = query(expression, total);
            after.setHaving(List.of(filter("k", ">", threshold)));
            var control = execute(before);
            var result = execute(after);
            assertEquals(control.getItems(), result.getItems());
            int sum = switch (expression) {
                case "id+1", "id*2" -> 10;
                default -> 6;
            };
            assertEquals(sum, values(result, "n").stream().mapToInt(Integer::intValue).sum());
            if (total) totals(result, sum == 10 ? 3 : 2, sum);
        }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void mixedLogicalGroupStaysInHaving(boolean renamed) {
        var r = query("id+1", true);
        if (renamed) r.getCalculatedFields().get(0).setAlias("adjusted");
        var any = new SliceItem();
        any.setOr(List.of(filter("k", ">", 4), filter("n", ">", 3)));
        r.setHaving(List.of(any));
        r.setStart(1);
        r.setLimit(1);
        var result = execute(r);
        totals(result, 3, 10);
        assertEquals(List.of(4), values(result, renamed ? "adjusted" : "k"));
        assertEquals("B", result.getItems().get(0).get("warehouse"));
        if (renamed) assertFalse(result.getItems().get(0).containsKey("k"));
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void inferredKeysAndTypedListsPreserveParameters(boolean inferred) {
        var r = query("id+1", true);
        if (inferred) r.setGroupBy(null);
        r.setHaving(List.of(filter("k", "in", List.of("2", "5")), filter("n", ">", 1)));
        var result = execute(r);
        totals(result, 2, 4);
        assertEquals(List.of(2, 5), values(result, "k"));
    }

    @Test void emptyHavingResultKeepsZeroCount() {
        var r = query("id+1", true);
        r.setHaving(List.of(filter("k", ">", 10)));
        var result = execute(r);
        assertTrue(result.getItems().isEmpty());
        assertEquals(0L, result.getTotal());
    }

    @Test void measureAndPlainGroupKeyRemainSupported() {
        var r = query("id+1", true);
        r.setHaving(List.of(filter("warehouse", "=", "A"), filter("n", ">", 3)));
        var result = execute(r);
        totals(result, 1, 4);
        assertEquals(List.of(3), values(result, "k"));
    }
}
