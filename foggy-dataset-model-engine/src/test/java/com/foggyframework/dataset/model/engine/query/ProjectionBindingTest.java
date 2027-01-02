package com.foggyframework.dataset.model.engine.query;

import com.foggyframework.dataset.model.def.query.request.GroupRequestDef;
import com.foggyframework.dataset.model.engine.expression.SqlFragment;
import com.foggyframework.dataset.model.engine.query.ProjectionBinding.Stage;
import com.foggyframework.dataset.model.spi.DbAggregation;
import com.foggyframework.dataset.model.spi.DbColumnType;
import com.foggyframework.dataset.model.spi.DbQueryColumn;
import com.foggyframework.dataset.model.spi.support.CalculatedDbColumn;
import org.junit.jupiter.api.Test;

import java.util.List;

import static com.foggyframework.dataset.model.spi.DbAggregation.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ProjectionBindingTest {
    private static DbQueryColumn column(DbColumnType type) {
        var column = mock(DbQueryColumn.class);
        when(column.getName()).thenReturn("pieces");
        when(column.getAlias()).thenReturn("qty");
        when(column.getType()).thenReturn(type);
        when(column.isMeasure()).thenReturn(true);
        when(column.getAggregation()).thenReturn(MAX);
        return column;
    }

    private static GroupRequestDef group(String name, DbAggregation operation) {
        var def = new GroupRequestDef();
        def.setField(name);
        if (operation != null) def.setAgg(operation.name());
        return def;
    }

    private static CalculatedDbColumn rename(DbQueryColumn source, String name) {
        var result = new CalculatedDbColumn(name, name, SqlFragment.ofColumn(source, "t.qty"));
        result.setAggregation(source.getAggregation());
        return result;
    }

    @Test void requestChoicesArePerOccurrenceAndNeverAlterTheModel() {
        var source = column(DbColumnType.INTEGER);
        var n = rename(source, "n");
        var m = rename(source, "m");
        var groups = GroupAggregations.bind(List.of(group("n", SUM), group("m", MAX)));
        var selected = groups.select(List.of(n, m, n), true);
        assertNotSame(selected.get(0), selected.get(2));
        for (var projection : selected) {
            assertTrue(projection.selected());
            assertSame(source, projection.source());
            assertEquals(Stage.AGGREGATE, projection.stage());
            assertEquals(projection.operation(), projection.formulaOperation());
        }
        assertEquals(SUM, selected.get(0).operation());
        assertEquals(MAX, selected.get(1).operation());
        assertEquals(MAX, groups.projection(source).operation());
        assertFalse(groups.projection(source).selected());
        assertEquals(MAX, GroupAggregations.EMPTY.projection(n).operation());
        assertEquals(MAX, source.getAggregation());
    }

    @Test void explicitKeyInferenceAndDetailHaveDifferentGrain() {
        var source = column(DbColumnType.INTEGER);
        var auto = GroupAggregations.bind(List.of(GroupRequestDef.inferredProjection("pieces")));
        var key = GroupAggregations.bind(List.of(group("pieces", null)));
        var inferred = auto.select(List.of(source), true).get(0);
        assertTrue(inferred.inferred());
        assertEquals(MAX, inferred.operation());
        assertEquals(Stage.AGGREGATE, inferred.stage());
        var explicit = key.select(List.of(rename(source, "n")), true).get(0);
        assertTrue(explicit.explicitKey());
        assertEquals(Stage.GROUP_KEY, explicit.stage());
        assertNull(explicit.formulaOperation());
        assertFalse(explicit.modelMeasureCondition());
        assertEquals(Stage.ROW, GroupAggregations.EMPTY.select(List.of(source), false).get(0).stage());
    }

    @Test void orderingCannotExposeAnInternalReference() {
        var source = column(DbColumnType.INTEGER);
        var reference = GroupAggregations.EMPTY.projection(source);
        assertThrows(IllegalArgumentException.class,
                () -> OrderByFieldBindings.forSelect(List.of(reference), List.of(source)));
    }

    @Test void filterTypesFollowTheOperationRatherThanTheSourceType() {
        for (var op : List.of(COUNT, COUNT_DISTINCT, AVG, SUM)) {
            var type = op == COUNT || op == COUNT_DISTINCT ? DbColumnType.TEXT : DbColumnType.INTEGER;
            var groups = GroupAggregations.bind(List.of(group("qty", op)));
            var binding = groups.projection(column(type));
            assertEquals(type, binding.inputType());
            assertEquals(type == DbColumnType.TEXT ? DbColumnType.BIGINT : DbColumnType.NUMBER,
                    binding.outputType());
            assertTrue(binding.modelMeasureCondition());
        }
    }

    @Test void aggregateAndWindowBoundariesStopOperationInheritance() {
        var groups = GroupAggregations.bind(List.of(group("pieces", SUM)));
        for (boolean window : List.of(false, true)) {
            var expression = rename(column(DbColumnType.INTEGER), "n");
            expression.getSqlFragment().setHasWindow(window);
            expression.getSqlFragment().setHasAggregate(!window);
            var binding = groups.projection(expression);
            assertSame(expression, binding.source());
            assertEquals(window ? Stage.WINDOW : Stage.AGGREGATE, binding.stage());
            assertNull(binding.override());
            assertNull(binding.formulaOperation());
            assertFalse(binding.modelMeasureCondition());
        }
    }

    @Test void directRenameChainsPreserveOverridesAndDetectCycles() {
        var groups = GroupAggregations.bind(List.of(group("pieces", SUM)));
        var n = rename(column(DbColumnType.INTEGER), "n");
        var m = rename(n, "m");
        assertEquals(SUM, groups.projection(m).operation());
        n.getSqlFragment().setDirectColumn(m);
        var error = assertThrows(RuntimeException.class, () -> groups.projection(m));
        assertTrue(error.getMessage().contains("Cyclic projection alias"));
    }
}
