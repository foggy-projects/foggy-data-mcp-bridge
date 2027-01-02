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
        return query(expression, grouped, empty, total, List.of());
    }

    private SemanticQueryResponse query(String expression, boolean grouped, boolean empty, boolean total,
                                        List<CalculatedFieldDef> inputs) {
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
        var fields = new ArrayList<>(inputs);
        fields.add(new CalculatedFieldDef("v", expression));
        request.setCalculatedFields(fields);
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

    private static List<CalculatedFieldDef> nullAliases() {
        return List.of(new CalculatedFieldDef("nil", "NULL"), new CalculatedFieldDef("again", "(nil)"));
    }

    @ParameterizedTest @ValueSource(strings = {"SUM", "AVG", "COUNT"})
    void aliasChainAndLiteralAgreeForGroupedAndEmptyInputs(String fn) {
        for (boolean grouped : List.of(false, true)) {
            for (boolean empty : List.of(false, true)) {
                var expected = query(fn + "(NULL)", grouped, empty, true);
                var actual = query(fn + "(again)", grouped, empty, true, nullAliases());
                assertEquals(expected.getItems(), actual.getItems());
                assertEquals(expected.getTotal(), actual.getTotal());
                assertEquals(expected.getTotalData(), actual.getTotalData());
                actual.getItems().forEach(row -> check(row, fn.equals("COUNT")));
            }
        }
    }

    @ParameterizedTest @ValueSource(strings = {"COUNTD", "COUNT_DISTINCT"})
    void distinctCountIgnoresNullAliases(String fn) {
        var result = query(fn + "(nil)", false, false, false, nullAliases());
        check(result.getItems().get(0), true);
    }

    @ParameterizedTest @ValueSource(strings = {"MIN", "MAX"})
    void aliasExtremaRequireTypeAndPreserveTypedNulls(String fn) {
        for (String ref : List.of("nil", "again")) {
            var error = assertThrows(RuntimeException.class,
                    () -> query(fn + "(" + ref + ")", true, false, false, nullAliases()));
            assertTrue(error.getMessage().contains("UNTYPED_NULL_AGGREGATE"), error::getMessage);
        }
        var result = query(fn + "(blank)", true, false, true,
                List.of(new CalculatedFieldDef("blank", "NULLIF(warehouse,warehouse)")));
        assertEquals(2, result.getItems().size());
        result.getItems().forEach(row -> check(row, false));
    }

    @ParameterizedTest @ValueSource(strings = {"IF(id>1,NULL,NULL)", "COALESCE(NULL,NULL)", "NULLIF(NULL,NULL)",
            "IF(id>1,nil,again)", "COALESCE(nil,NULL,again)", "NULLIF(again,id)", "COALESCE(IF(id>1,nil,NULL),id)"})
    void invalidInnerNullsAreRejectedBeforeSqlEvenBehindAnAlias(String input) {
        for (String fn : List.of("SUM", "AVG", "MIN", "MAX", "COUNT")) {
            var error = assertThrows(RuntimeException.class,
                    () -> query(fn + "(" + input + ")", true, false, true, nullAliases()));
            assertTrue(error.getMessage().contains("UNTYPED_NULL_EXPRESSION"), error::getMessage);
        }
        var fields = new ArrayList<>(nullAliases());
        fields.add(new CalculatedFieldDef("blank", input));
        var error = assertThrows(RuntimeException.class, () -> query("COUNT(blank)", false, false, false, fields));
        assertTrue(error.getMessage().contains("UNTYPED_NULL_EXPRESSION"), error::getMessage);
    }

    @Test void nullAliasesDoNotEraseConditionsOrTypedBranches() {
        var result = query("SUM(IF(id>2,id,again))", false, false, true, nullAliases());
        assertEquals(7, ((Number) result.getItems().get(0).get("v")).intValue());
        var avg = query("AVG(COALESCE(again,id))", false, false, true, nullAliases());
        assertEquals(2.5, ((Number) avg.getItems().get(0).get("v")).doubleValue());
        var error = assertThrows(RuntimeException.class,
                () -> query("SUM(IF(missingField>0,NULL,nil))", false, false, false, nullAliases()));
        assertTrue(error.getMessage().contains("missingField"), error::getMessage);
    }

    @Test void arithmeticNullRequiresATypeAndKeepsTheOtherOperand() {
        for (String expression : List.of("NULL+0", "0+again", "nil+id")) {
            var actual = query("COUNT(" + expression + ")", false, false, true, nullAliases());
            check(actual.getItems().get(0), true);
        }
        for (String expression : List.of("-NULL", "-nil", "NULL+again", "IF(id==nil,1,0)")) {
            var error = assertThrows(RuntimeException.class,
                    () -> query("SUM(" + expression + ")", false, false, false, nullAliases()));
            assertTrue(error.getMessage().contains("UNTYPED_NULL_EXPRESSION"), error::getMessage);
        }
    }
}
