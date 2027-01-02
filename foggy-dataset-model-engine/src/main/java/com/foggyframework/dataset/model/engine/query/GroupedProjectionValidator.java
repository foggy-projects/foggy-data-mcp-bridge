package com.foggyframework.dataset.model.engine.query;

import com.foggyframework.dataset.model.engine.expression.QueryCalculationException;
import com.foggyframework.dataset.model.spi.DbColumn;
import com.foggyframework.dataset.model.spi.DbQueryColumn;
import com.foggyframework.dataset.model.spi.support.CalculatedDbColumn;

import java.util.*;

/** Validate consumed expressions against the SELECT grain before JDBC wraps aggregate projections. */
public final class GroupedProjectionValidator {
    private final GroupAggregations groups;
    private final Set<DbColumn> keys = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Set<DbColumn> checked = Collections.newSetFromMap(new IdentityHashMap<>());

    private GroupedProjectionValidator(GroupAggregations groups) {
        this.groups = groups;
    }

    public static void validate(List<ProjectionBinding> projections, GroupAggregations groups) {
        validate(projections, groups, List.of());
    }

    public static void validate(List<ProjectionBinding> projections, GroupAggregations groups,
                                List<CalculatedDbColumn> consumers) {
        var validator = new GroupedProjectionValidator(groups);
        for (var projection : projections) {
            if (projection.stage() == ProjectionBinding.Stage.GROUP_KEY) validator.keys.add(projection.source());
        }
        for (var projection : projections) {
            if (projection.alreadyAggregated() || projection.window()) {
                var column = (CalculatedDbColumn) projection.column();
                validator.check(column, column, new ArrayDeque<>());
            }
        }
        // Hidden consumers read the same grain. They must never add their own keys to it.
        for (var consumer : consumers) validator.check(consumer, consumer, new ArrayDeque<>());
    }

    private void check(CalculatedDbColumn root, CalculatedDbColumn expression, Deque<String> path) {
        if (!checked.add(expression)) return;
        path.addLast(expression.getName());
        // A result stage consumes symbols, including ORDER/PARTITION inputs. A base expression
        // reads inline SQL. Its flattened JOIN dependencies also include consumed aggregate arguments.
        boolean result = expression.isResultStage();
        Collection<DbQueryColumn> inputs = result ? expression.getReferencedColumns()
                : expression.getSqlFragment().getScalarInputs();
        for (var input : inputs) {
            var binding = groups.projection(input);
            if (keys.contains(binding.source())) continue;
            // Only a stage boundary materializes the default/explicit operation on a hidden input.
            if (result && binding.stage() == ProjectionBinding.Stage.AGGREGATE && !binding.alreadyAggregated()) continue;
            if (input instanceof CalculatedDbColumn dependency) {
                check(root, dependency, path);
            } else {
                String chain = String.join(" -> ", path) + " -> " + input.getName();
                throw new QueryCalculationException("UNGROUPED_COLUMN", root.getName(),
                        root.getSqlFragment().getSourcePath(), "Column is unavailable after grouping: " + chain,
                        "Group by the input or use an explicit aggregate.",
                        Map.of("dependency", input.getName(), "consumerStage", result ? "window_result" : "group",
                                "safeToAutoRepair", false));
            }
        }
        path.removeLast();
    }
}
