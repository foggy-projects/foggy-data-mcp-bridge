package com.foggyframework.dataset.model.engine.expression;

import com.foggyframework.dataset.model.def.query.request.CalculatedFieldDef;
import com.foggyframework.dataset.model.def.query.request.DbQueryRequestDef;
import com.foggyframework.dataset.model.engine.expression.sql.SqlColumnRefExp;
import com.foggyframework.dataset.model.engine.postagg.PostAggregateRatioToTotalSupport;
import com.foggyframework.dataset.model.spi.support.CalculatedDbColumn;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SqlExpressionAnalysisTest {
    private static SqlExpressionAnalysis analyze(String expression) {
        return SqlExpressionAnalysis.analyze(CalculatedFieldService.compileExpression(expression));
    }

    @Test void sameColumnCanBeBothAnArgumentAndARowReference() {
        var analysis = analyze("SUM(x) / x");
        assertEquals(List.of(new SqlExpressionAnalysis.ColumnUse("x", true),
                new SqlExpressionAnalysis.ColumnUse("x", false)), analysis.columnUses());
        assertEquals("SUM", analysis.singleAggregateType());
        assertFalse(SqlExpressionAnalysis.isRootAggregate(CalculatedFieldService.compileExpression("SUM(x) / x")));
        assertNull(analyze("SUM(x) + MAX(y)").singleAggregateType());
    }

    @Test void typedNullAggregateKeepsAliasDependenciesAndDoesNotRetypeTheProducer() {
        var context = new SqlExpContext(null, null, null);
        var nil = new CalculatedDbColumn("nil", "nil", SqlFragment.ofLiteral("NULL"));
        context.getCalculatedColumns().put("nil", nil);
        var alias = new CalculatedDbColumn("again", "again", SqlFragment.ofColumn(nil, "NULL"));
        context.getCalculatedColumns().put("again", alias);
        assertTrue(SqlFragment.ofColumn(alias, "projected_alias").isUntypedNull());
        assertFalse(SqlFragment.ofColumn(mock(CalculatedDbColumn.class), "NULL").isUntypedNull());
        for (String fn : List.of("SUM", "AVG", "COUNT", "COUNTD", "STDDEV_POP", "STDDEV_SAMP", "VAR_POP", "VAR_SAMP")) {
            var expression = CalculatedFieldService.compileExpression(fn + "(again)");
            var output = CalculatedFieldService.evaluateExpression(expression, context, null);
            assertEquals(Set.of(alias, nil), output.getReferencedColumns(), fn);
            assertTrue(output.getSql().contains("CAST(NULL AS DECIMAL(38,12))"), output::getSql);
            assertFalse(output.isUntypedNull());
            assertFalse(context.isInsideAggregateFunctionArgument());
        }
        assertTrue(alias.getSqlFragment().isUntypedNull());
        assertEquals("NULL", nil.getSqlFragment().getSql());
    }

    @Test void legacyProcessorRejectsLiteralOrInferredAggregationAsCollisionExemptions() {
        var context = mock(SqlExpContext.class);
        when(context.hasColumn("x")).thenReturn(true);
        for (String formula : List.of("IF('SUM(' == 'SUM(', x, x)", "x + 1")) {
            var field = new CalculatedFieldDef("x", formula);
            field.setOrigin(CalculatedFieldDef.Origin.INLINE_EXPRESSION);
            if (formula.equals("x + 1")) field.setAgg("SUM");
            var failure = assertThrows(RuntimeException.class,
                    () -> CalculatedFieldService.processCalculatedField(field, context, null));
            assertTrue(failure.getMessage().contains("CALCULATED_FIELD_NAME_COLLISION"));
        }
    }

    @Test void listUnaryAndNestedFunctionArgumentsIgnoreQuotedText() {
        var analysis = analyze("IF(x in (y, z), -ABS(amount), IF('SUM(' == 'MAX(', 1, 0))");
        assertEquals(Set.of("x", "y", "z", "amount"), analysis.columns());
        assertFalse(analysis.hasAggregate());
        assertFalse(analysis.hasWindowFunction());
        assertTrue(SqlExpressionAnalysis.isRootAggregate(
                CalculatedFieldService.compileExpression("((SUM(IF(x > 0, y, z))))")));
    }

    @Test void calculateOwnsItsAggregateButExposesItsSourceAndRemoveDependencies() {
        var analysis = analyze("CALCULATE(SUM(pieces), REMOVE(warehouse))");
        assertTrue(analysis.hasCalculate());
        assertFalse(analysis.hasAggregate());
        assertEquals(Set.of("pieces", "warehouse"), analysis.columns());
        assertThrows(IllegalArgumentException.class, () -> analyze("REMOVE(warehouse + 1)"));
    }

    @Test void liftedExpressionExposesOnlyTheNewStageDependency() {
        var original = CalculatedFieldService.compileExpression("LAG(n) + 1");
        var before = SqlExpressionAnalysis.analyze(original);
        var lifted = WindowExpressionLowering.lift(original, fn -> new SqlColumnRefExp("hidden"));
        var after = SqlExpressionAnalysis.analyze(lifted);
        assertTrue(before.hasWindowFunction());
        assertEquals(Set.of("n"), before.columns());
        assertFalse(after.hasWindowFunction());
        assertEquals(Set.of("hidden"), after.columns());
    }

    @Test void selectedAliasesAreIndependentOfCompilationAndRespectWindowOptions() {
        var field = new CalculatedFieldDef("n", "((SUM(x)))");
        var request = new DbQueryRequestDef();
        request.setColumns(List.of("n", "(MAX(y)) AS m", "ABS(MAX(y)) AS scalar"));
        request.setCalculatedFields(List.of(field));
        assertEquals(Set.of("m"), PostAggregateRatioToTotalSupport.selectedAggregateAliases(request.getColumns()));
        assertEquals(Set.of("m", "n"), PostAggregateRatioToTotalSupport.selectedAggregateAliases(request));
        var tree = CalculatedFieldService.compiledExpression(field);
        assertSame(tree, CalculatedFieldService.compiledExpression(field));
        assertEquals(Set.of("m", "n"), PostAggregateRatioToTotalSupport.selectedAggregateAliases(request));
        field.setPartitionBy(List.of("warehouse"));
        assertEquals(Set.of("m"), PostAggregateRatioToTotalSupport.selectedAggregateAliases(request));
        field.setPartitionBy(null);
        field.setExpression("IF('SUM(' == 'SUM(', y, 0)");
        assertNull(field.getCompiledExp());
        assertEquals(Set.of("m"), PostAggregateRatioToTotalSupport.selectedAggregateAliases(request));
        assertEquals(Set.of("y"), SqlExpressionAnalysis.analyze(CalculatedFieldService.compiledExpression(field)).columns());
    }

    @Test void constantProofExcludesVolatileAndAggregateCallsEvenWithoutColumnReferences() {
        for (String expression : List.of("3", "null", "'hi'", "ABS(-3)+2", "NULLIF(1,1)")) {
            assertTrue(SqlExpressionAnalysis.isConstant(CalculatedFieldService.compileExpression(expression),
                    java.util.Map.of()), expression);
        }
        for (String expression : List.of("NOW()", "SUM(1)", "ROW_NUMBER()", "x+3", "ABS(x)")) {
            assertFalse(SqlExpressionAnalysis.isConstant(CalculatedFieldService.compileExpression(expression),
                    java.util.Map.of()), expression);
        }
    }
}
