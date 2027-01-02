package com.foggyframework.dataset.model.ecommerce;

import com.foggyframework.bundle.SystemBundlesContext;
import com.foggyframework.dataset.model.def.query.request.CalculatedFieldDef;
import com.foggyframework.dataset.model.def.query.request.DbQueryRequestDef;
import com.foggyframework.dataset.model.def.query.request.PostAggregateCalculationDef;
import com.foggyframework.dataset.model.engine.JdbcModelQueryEngine;
import com.foggyframework.dataset.model.engine.formula.SqlFormulaService;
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
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.*;

/** End-to-end equivalences on A=(2,4,2), B=(4), with MAX as the model default. */
class ExpressionConsistencyTest extends EcommerceTestSupport {
    @Resource private SemanticQueryServiceV3 service;
    @Resource private SystemBundlesContext bundles;
    @Resource private SqlFormulaService formulas;

    private SemanticQueryRequest request(boolean group, boolean total, String... columns) {
        var r = new SemanticQueryRequest();
        r.setColumns(new ArrayList<>(List.of(columns)));
        r.setLimit(20);
        r.setReturnTotal(total);
        if (group) r.setGroupBy(List.of(new GroupByItem("warehouse", null)));
        return r;
    }

    private SemanticQueryResponse execute(SemanticQueryRequest request) {
        return service.queryModel("RowFormulaMeasurementQuery", request, "execute", SemanticRequestContext.empty());
    }

    private static Map<String, Double> values(SemanticQueryResponse response, String field) {
        var result = new TreeMap<String, Double>();
        assertEquals(2, response.getItems().size());
        for (var row : response.getItems()) {
            assertNull(result.put((String) row.get("warehouse"), assertInstanceOf(Number.class, row.get(field)).doubleValue()));
        }
        return result;
    }

    private void reject(SemanticQueryRequest r, String code) {
        var error = assertThrows(RuntimeException.class, () -> execute(r));
        assertTrue(error.getMessage().contains(code), error::getMessage);
    }

    private static String scalar(String text) {
        return "IF('" + text + "' == '" + text + "', orderPieces, orderPieces)";
    }

    @ParameterizedTest
    @ValueSource(strings = {"XYZ(", "SUM(", "MAX("})
    void functionNamesInLiteralsLeaveGroupingUnchanged(String text) {
        for (boolean total : List.of(false, true)) {
            var inline = request(true, total, "warehouse", scalar(text) + " AS n");
            var named = request(true, total, "warehouse", "n");
            named.setCalculatedFields(List.of(new CalculatedFieldDef("n", scalar(text))));
            var result = execute(inline);
            assertEquals(Map.of("A", 4d, "B", 4d), values(result, "n"));
            assertEquals(values(result, "n"), values(execute(named), "n"));
            if (total) assertEquals(2L, result.getTotal());
        }
    }

    @Test void predefinedFormulaUsesTheSameGroupingRules() {
        assertEquals(Map.of("A", 4d, "B", 4d),
                values(execute(request(true, true, "warehouse", "literalOrderPieces")), "literalOrderPieces"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"XYZ(", "SUM(", "MAX("})
    void aLiteralCannotAuthorizeReplacingAnExistingColumn(String text) {
        reject(request(true, false, "warehouse", scalar(text) + " AS orderPieces"), "CALCULATED_FIELD_NAME_COLLISION");
    }

    @Test void actualAggregateCanUseItsSourceName() {
        var rows = execute(request(true, true, "warehouse", "(SUM(pieces)) AS pieces"));
        assertEquals(Map.of("A", 3d, "B", 0d), values(rows, "pieces"));
    }

    @Test void directJdbcKeepsItsStricterNameCollisionContract() {
        var model = getQueryModel("RowFormulaMeasurementQuery");
        var engine = new JdbcModelQueryEngine(model, formulas);
        var direct = new DbQueryRequestDef();
        direct.setQueryModel("RowFormulaMeasurementQuery");
        direct.setColumns(List.of("(SUM(pieces)) AS n"));
        engine.analysisQueryRequest(bundles, direct);
        assertEquals(3, jdbcTemplate.queryForObject(engine.getSql(), Integer.class, engine.getValues().toArray()));

        for (String projection : List.of("SUM(pieces) AS pieces", scalar("MAX(") + " AS orderPieces")) {
            var collision = new DbQueryRequestDef();
            collision.setQueryModel("RowFormulaMeasurementQuery");
            collision.setColumns(List.of(projection));
            var error = assertThrows(RuntimeException.class,
                    () -> new JdbcModelQueryEngine(model, formulas).analysisQueryRequest(bundles, collision));
            assertTrue(error.getMessage().contains("CALCULATED_FIELD_NAME_COLLISION"), error::getMessage);
        }
    }

    @Test void aliasInLiteralIsNotAReference() {
        for (String text : List.of("zz", "metricX")) {
            String formula = "IF('" + text + "' == '" + text + "', SUM(pieces), SUM(pieces))";
            var named = request(true, true, "warehouse", "SUM(orderPieces) AS metricX", "outField");
            named.setCalculatedFields(List.of(new CalculatedFieldDef("outField", formula)));
            var inline = request(true, true, "warehouse", "SUM(orderPieces) AS metricX", formula + " AS outField");
            var result = values(execute(inline), "outField");
            assertEquals(Map.of("A", 3d, "B", 0d), result);
            assertEquals(result, values(execute(named), "outField"));
        }
    }

    @Test void realReferenceToGroupedAliasIsStillRejected() {
        var r = request(true, false, "warehouse", "(SUM(orderPieces)) AS metricX", "outField");
        r.setCalculatedFields(List.of(new CalculatedFieldDef("outField", "metricX + 1")));
        reject(r, "POST_AGGREGATE_CALCULATED_FIELD_UNSUPPORTED");
    }

    @ParameterizedTest
    @ValueSource(strings = {"SUM(orderPieces)", "SUM (orderPieces)", "(SUM(orderPieces))", "((SUM(orderPieces)))"})
    void ratioRecognizesTheSameAggregateInEveryForm(String expression) {
        for (boolean group : List.of(false, true)) {
            for (boolean total : List.of(false, true)) {
                String inline = expression + " AS n";
                var baseline = values(execute(request(group, total, "warehouse", inline)), "n");
                assertEquals(Map.of("A", 8d, "B", 4d), baseline);
                var sugar = request(group, total, "warehouse", inline, "share");
                sugar.setCalculatedFields(List.of(new CalculatedFieldDef("share", "ratio_to_total(n)")));
                var named = request(group, total, "warehouse", "n", "share");
                named.setCalculatedFields(List.of(new CalculatedFieldDef("n", expression),
                        new CalculatedFieldDef("share", "ratio_to_total(n)")));
                var explicit = request(group, total, "warehouse", inline);
                explicit.setPostAggregateCalculations(List.of(
                        new PostAggregateCalculationDef("share", "ratioToTotal", "n", "grandTotal", "ratio")));
                for (var variant : List.of(sugar, named, explicit)) {
                    if (!supportsWindowFunctions()) {
                        reject(variant, "WINDOW_RESULT_STAGE_WINDOW_FUNCTION_UNSUPPORTED");
                        continue;
                    }
                    var response = execute(variant);
                    assertEquals(baseline, values(response, "n"));
                    var shares = values(response, "share");
                    assertEquals(2d / 3, shares.get("A"), 0.0001);
                    assertEquals(1d / 3, shares.get("B"), 0.0001);
                    if (total) {
                        assertEquals(2L, response.getTotal());
                        var totals = (Map<?, ?>) response.getTotalData();
                        assertEquals(12d, assertInstanceOf(Number.class, totals.get("n")).doubleValue());
                    }
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"SUM(orderPieces)+0", "-SUM(orderPieces)", "ABS(SUM(orderPieces))"})
    void compositeFormulaIsNotASingleAggregate(String expression) {
        var r = request(true, false, "warehouse", expression + " AS n", "share");
        r.setCalculatedFields(List.of(new CalculatedFieldDef("share", "ratio_to_total(n)")));
        reject(r, "POST_AGGREGATE_MEASURE_NOT_FOUND");
    }
}
