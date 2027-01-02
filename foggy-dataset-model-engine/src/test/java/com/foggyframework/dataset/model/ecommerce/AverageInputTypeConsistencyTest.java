package com.foggyframework.dataset.model.ecommerce;

import com.foggyframework.dataset.model.def.query.request.CalculatedFieldDef;
import com.foggyframework.dataset.model.semantic.domain.SemanticQueryRequest;
import com.foggyframework.dataset.model.semantic.domain.SemanticQueryRequest.GroupByItem;
import com.foggyframework.dataset.model.semantic.domain.SemanticQueryRequest.OrderItem;
import com.foggyframework.dataset.model.semantic.domain.SemanticQueryRequest.SliceItem;
import com.foggyframework.dataset.model.semantic.domain.SemanticQueryResponse;
import com.foggyframework.dataset.model.semantic.domain.SemanticRequestContext;
import com.foggyframework.dataset.model.semantic.service.SemanticQueryServiceV3;
import com.foggyframework.dataset.model.engine.expression.SqlFragment;
import com.foggyframework.dataset.model.spi.DbColumnType;
import jakarta.annotation.Resource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class AverageInputTypeConsistencyTest extends EcommerceTestSupport {
    @Resource private SemanticQueryServiceV3 service;

    private SemanticQueryResponse average(String input, boolean grouped, boolean inline, boolean having, int limit) {
        var r = new SemanticQueryRequest();
        var columns = new ArrayList<String>();
        if (grouped) {
            columns.add("warehouse");
            r.setGroupBy(List.of(new GroupByItem("warehouse", null)));
            var order = new OrderItem();
            order.setField("warehouse");
            order.setDir("asc");
            r.setOrderBy(List.of(order));
        }
        var defs = new ArrayList<CalculatedFieldDef>();
        if ("optionalId".equals(input)) defs.add(new CalculatedFieldDef(input, "IF(id < 1, NULL, id)"));
        String expression = "AVG(" + input + ")";
        columns.add(inline ? expression + " AS n" : "n");
        if (!inline) defs.add(new CalculatedFieldDef("n", expression));
        r.setCalculatedFields(defs);
        r.setColumns(columns);
        if (having) {
            var filter = new SliceItem();
            filter.setField("n");
            filter.setOp(">");
            filter.setValue(2.25);
            r.setHaving(List.of(filter));
        }
        r.setReturnTotal(true);
        r.setLimit(limit);
        return service.queryModel("RowFormulaMeasurementQuery", r, "execute", SemanticRequestContext.empty());
    }

    private static double value(Map<?, ?> row) {
        return ((Number) row.get("n")).doubleValue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"id", "NULLIF(id,0)", "COALESCE(NULL,id)", "COALESCE(NULL,NULL,id)",
            "IF(id<1,NULL,id)", "IF(id<1,NULL,ABS(id))", "optionalId"})
    void equivalentIntegerInputsPreserveFractionsAndHavingGroups(String input) {
        var all = average(input, false, false, false, 10);
        assertEquals(2.5, value(all.getItems().get(0)), .00001);
        assertEquals(2.5, value((Map<?, ?>) all.getTotalData()), .00001);
        var control = average("id", true, false, false, 10);
        // MySQL returns AVG(integer) to four decimal places by default.
        double tolerance = "mysql".equals(getDialectKey()) ? .00005 : .00001;
        for (boolean inline : List.of(false, true)) {
            var grouped = average(input, true, inline, false, 10);
            assertEquals(control.getItems(), grouped.getItems());
            assertEquals(7.0 / 3, value(grouped.getItems().get(0)), tolerance);
            assertEquals(3, value(grouped.getItems().get(1)), .00001);
            var page = average(input, true, inline, true, 1);
            assertEquals(2L, page.getTotal());
            assertEquals(List.of(grouped.getItems().get(0)), page.getItems());
            assertEquals("A", page.getItems().get(0).get("warehouse"));
            assertEquals(2.5, value((Map<?, ?>) page.getTotalData()), .00001);
        }
    }

    @Test void mixedBranchesDoNotNarrowDecimalInputs() {
        var integer = SqlFragment.ofLiteral("1");
        var decimal = SqlFragment.ofLiteral("0.123456789012345");
        var condition = SqlFragment.ofLiteral("true");
        for (var branches : List.of(List.of(integer, decimal), List.of(decimal, integer))) {
            assertEquals(DbColumnType.NUMBER, SqlFragment.function("COALESCE", branches).getInferredType());
            assertEquals(DbColumnType.NUMBER, SqlFragment.function("IF",
                    List.of(condition, branches.get(0), branches.get(1))).getInferredType());
        }
        var result = average("IF(id < 4, id, 0.25)", false, false, false, 10);
        assertEquals(1.5625, value(result.getItems().get(0)), .00001);
    }

    @Test void nullLiteralAndUnknownInputHaveDifferentInferenceRules() {
        var nil = SqlFragment.ofLiteral("NULL");
        var integer = SqlFragment.ofLiteral("1");
        var unknown = SqlFragment.ofLiteral("unknown_input", DbColumnType.UNKNOWN);
        var big = SqlFragment.ofLiteral("big_input", DbColumnType.BIGINT);
        assertEquals(DbColumnType.INTEGER, SqlFragment.function("NULLIF", List.of(integer, nil)).getInferredType());
        assertEquals(DbColumnType.BIGINT, SqlFragment.function("COALESCE", List.of(nil, integer, big)).getInferredType());
        assertEquals(DbColumnType.UNKNOWN, SqlFragment.function("COALESCE", List.of(nil, nil)).getInferredType());
        assertEquals(DbColumnType.UNKNOWN, SqlFragment.function("COALESCE", List.of(integer, unknown)).getInferredType());
    }

    @Test void branchInferencePreservesDialectAndNonNumericTypes() {
        var nil = SqlFragment.ofLiteral("NULL");
        var one = SqlFragment.ofLiteral("1");
        var decimal = SqlFragment.ofLiteral("1.25");
        assertEquals(DbColumnType.INTEGER, SqlFragment.function("ISNULL", List.of(one, decimal)).getInferredType());
        assertEquals(DbColumnType.NUMBER, SqlFragment.function("ISNULL", List.of(nil, decimal)).getInferredType());
        var day = SqlFragment.ofLiteral("day_value", DbColumnType.DAY);
        var time = SqlFragment.ofLiteral("time_value", DbColumnType.DATETIME);
        assertEquals(DbColumnType.DATETIME, SqlFragment.function("COALESCE", List.of(day, nil, time)).getInferredType());
        var label = SqlFragment.ofLiteral("'A'");
        assertEquals(DbColumnType.TEXT, SqlFragment.function("IF", List.of(one, nil, label)).getInferredType());
        assertEquals(DbColumnType.UNKNOWN, SqlFragment.function("COALESCE", List.of(day, one)).getInferredType());
    }
}
