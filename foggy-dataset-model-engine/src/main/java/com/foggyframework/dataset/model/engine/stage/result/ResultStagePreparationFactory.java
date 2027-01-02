package com.foggyframework.dataset.model.engine.stage.result;

import com.foggyframework.core.ex.RX;
import com.foggyframework.core.utils.StringUtils;
import com.foggyframework.dataset.db.dialect.FDialect;
import com.foggyframework.dataset.model.def.query.request.CondRequestDef;
import com.foggyframework.dataset.model.def.query.request.DbQueryRequestDef;
import com.foggyframework.dataset.model.def.query.request.PostAggregateCalculationDef;
import com.foggyframework.dataset.model.def.query.request.SliceRequestDef;
import com.foggyframework.dataset.model.engine.expression.BoundSqlExpression;
import com.foggyframework.dataset.model.engine.formula.ProjectionFilterValues;
import com.foggyframework.dataset.model.engine.query.CteProjectionNames;
import com.foggyframework.dataset.model.engine.query.JdbcQuery;
import com.foggyframework.dataset.model.engine.query.OrderBySqlRenderer;
import com.foggyframework.dataset.model.engine.stage.QueryStagePlan;
import com.foggyframework.dataset.model.engine.stage.QueryStageType;
import com.foggyframework.dataset.model.engine.total.AggregateStateColumnFactory;
import com.foggyframework.dataset.model.engine.total.SubtotalAverages;
import com.foggyframework.dataset.model.engine.total.TotalDataAggregatePlan;
import com.foggyframework.dataset.model.impl.query.DbQueryOrderColumnImpl;
import com.foggyframework.dataset.model.spi.DbAggregation;
import com.foggyframework.dataset.model.spi.DbColumn;
import com.foggyframework.dataset.model.spi.DbColumnType;
import com.foggyframework.dataset.model.spi.DbQueryColumn;
import com.foggyframework.dataset.model.spi.support.AggregationDbColumn;
import com.foggyframework.dataset.model.spi.support.CalculatedDbColumn;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Prepares the immutable graph and source projections shared by MAIN and TOTAL modes.
 */
public final class ResultStagePreparationFactory {
    private final AggregateStateColumnFactory stateColumnFactory;

    public ResultStagePreparationFactory(AggregateStateColumnFactory stateColumnFactory) {
        this.stateColumnFactory = stateColumnFactory;
    }

    public ResultStagePreparation build(
            DbQueryRequestDef queryRequest,
            JdbcQuery jdbcQuery,
            QueryStagePlan stagePlan,
            TotalDataAggregatePlan totalPlan,
            List<SliceRequestDef> postAggregateSlice,
            IdentityHashMap<DbColumn, DbColumn> aggregateSourceColumns,
            FDialect dialect,
            WindowDependencyResolver windowDependencyResolver) {
        return build(queryRequest, jdbcQuery, stagePlan, totalPlan, postAggregateSlice, aggregateSourceColumns,
                dialect, windowDependencyResolver, List.of());
    }

    public ResultStagePreparation build(DbQueryRequestDef queryRequest, JdbcQuery jdbcQuery, QueryStagePlan stagePlan,
            TotalDataAggregatePlan totalPlan, List<SliceRequestDef> postAggregateSlice,
            IdentityHashMap<DbColumn, DbColumn> aggregateSourceColumns, FDialect dialect,
            WindowDependencyResolver windowDependencyResolver, List<CalculatedDbColumn> calculatedColumns) {
        return build(queryRequest, jdbcQuery, stagePlan, totalPlan, postAggregateSlice, aggregateSourceColumns,
                dialect, windowDependencyResolver, calculatedColumns, null);
    }

    public ResultStagePreparation build(DbQueryRequestDef queryRequest, JdbcQuery jdbcQuery, QueryStagePlan stagePlan,
            TotalDataAggregatePlan totalPlan, List<SliceRequestDef> postAggregateSlice,
            IdentityHashMap<DbColumn, DbColumn> aggregateSourceColumns, FDialect dialect,
            WindowDependencyResolver windowDependencyResolver, List<CalculatedDbColumn> calculatedColumns,
            SubtotalAverages subtotalAverages) {
        return build(queryRequest, jdbcQuery, stagePlan, totalPlan, postAggregateSlice, aggregateSourceColumns,
                dialect, windowDependencyResolver, calculatedColumns, subtotalAverages, Map.of());
    }

    public ResultStagePreparation build(DbQueryRequestDef queryRequest, JdbcQuery jdbcQuery, QueryStagePlan stagePlan,
            TotalDataAggregatePlan totalPlan, List<SliceRequestDef> postAggregateSlice,
            IdentityHashMap<DbColumn, DbColumn> aggregateSourceColumns, FDialect dialect,
            WindowDependencyResolver windowDependencyResolver, List<CalculatedDbColumn> calculatedColumns,
            SubtotalAverages subtotalAverages, Map<String, List<String>> postAggregatePartitions) {
        if (!stagePlan.requiresPostAggregateRenderer()
                && !stagePlan.requiresWindowResultRenderer()) {
            return null;
        }
        List<DbColumn> originalColumns =
                new ArrayList<>(jdbcQuery.getSelect().getColumns());
        List<DbColumn> mainBaseColumns;
        ResultStagePlan.Graph graph;
        String hiddenLastConsumerStageId = null;

        if (stagePlan.requiresPostAggregateRenderer()) {
            mainBaseColumns = new ArrayList<>(originalColumns);
            graph = preparePostAggregateResultStageGraph(
                    stagePlan, queryRequest, originalColumns,
                    postAggregateSlice, jdbcQuery.getOrder(), dialect, postAggregatePartitions);
        } else {
            List<WindowColumnInfo> windowColumns = identifyWindowColumns(originalColumns, aggregateSourceColumns);
            for (CalculatedDbColumn calculated : com.foggyframework.dataset.model.engine.stage.QueryStagePlanner
                    .requiredCalculations(queryRequest, jdbcQuery, calculatedColumns)) {
                if (calculated.isResultStage() && windowColumns.stream().noneMatch(w -> w.column.getAlias().equals(calculated.getAlias())))
                    windowColumns.add(new WindowColumnInfo(-1, calculated));
            }
            if (windowColumns.isEmpty()) {
                throw new IllegalArgumentException(
                        "Window result-stage plan has no window output column");
            }
            mainBaseColumns = new ArrayList<>();
            for (DbColumn column : originalColumns) {
                if (!isWindowResultColumn(column, windowColumns)) {
                    mainBaseColumns.add(column);
                }
            }
            // Walk the symbol dependency closure, keeping result producers out of the aggregate relation.
            Set<String> visited = new LinkedHashSet<>();
            List<WindowColumnInfo> closure = new ArrayList<>(windowColumns);
            for (int i = 0; i < closure.size(); i++) {
                CalculatedDbColumn calculated = sourceCalculatedColumn(closure.get(i).column, aggregateSourceColumns);
                if (calculated == null || !visited.add(calculated.getName())) continue;
                for (DbQueryColumn reference : calculated.getReferencedColumns()) {
                    if (reference instanceof CalculatedDbColumn dependent && dependent.isResultStage()) {
                        if (closure.stream().noneMatch(w -> w.column.getAlias().equals(dependent.getAlias())))
                            closure.add(new WindowColumnInfo(-1, dependent));
                    } else if (!containsProjectionAlias(mainBaseColumns, reference)) {
                        mainBaseColumns.add(windowDependencyResolver.resolve(reference));
                    }
                }
            }
            windowColumns = closure.stream().map(info -> {
                CalculatedDbColumn source = sourceCalculatedColumn(info.column, aggregateSourceColumns);
                return source == null ? info : new WindowColumnInfo(info.originalIndex, source);
            }).toList();
            // Detail ORDER BY may use columns absent from both SELECT and the window.
            // Carry them through the CTE as hidden inputs without changing DISTINCT or grouped keys.
            if (!queryRequest.hasGroupBy() && !jdbcQuery.getSelect().isDistinct() && jdbcQuery.getOrder() != null) {
                for (var order : jdbcQuery.getOrder().getOrders()) {
                    DbColumn source = order.getSelectColumn();
                    if (!isWindowResultColumn(source, windowColumns) && !containsProjectionAlias(mainBaseColumns, source)) {
                        mainBaseColumns.add(source);
                    }
                }
            }
            graph = prepareWindowResultStageGraph(
                    stagePlan, queryRequest, originalColumns,
                    windowColumns, mainBaseColumns, jdbcQuery.getOrder(), dialect);
            hiddenLastConsumerStageId = stageId(stagePlan, QueryStageType.FINAL_STAGE);
        }

        Set<String> publicBaseAliases = originalColumns.stream()
                .filter(column -> graph.stages().stream()
                        .flatMap(stage -> stage.computedColumns().stream())
                        .noneMatch(computed -> computed.alias().equals(column.getAlias())))
                .map(column -> baseOutputAlias(graph, column))
                .collect(Collectors.toCollection(LinkedHashSet::new));

        List<DbColumn> totalBaseColumns = new ArrayList<>(mainBaseColumns);
        List<Object> stateExpressionValues = new ArrayList<>();
        if (totalPlan.getStatus() == TotalDataAggregatePlan.LoweringStatus.LOWERED) {
            for (TotalDataAggregatePlan.AggregateStateSpec state : totalPlan.getStates()) {
                stateColumnFactory.append(totalBaseColumns, state, stateExpressionValues);
            }
        }

        List<Object> mainExpressionValues = new ArrayList<>();
        if (subtotalAverages != null) {
            subtotalAverages.appendStates(originalColumns, mainBaseColumns, totalPlan, mainExpressionValues);
        }
        ResultStagePreparation.BaseProjection mainProjection = buildPreparedBaseProjection(
                graph, mainBaseColumns, publicBaseAliases,
                hiddenLastConsumerStageId, mainExpressionValues, dialect);
        ResultStagePreparation.BaseProjection totalProjection = buildPreparedBaseProjection(
                graph, totalBaseColumns, publicBaseAliases,
                hiddenLastConsumerStageId, stateExpressionValues, dialect);
        return new ResultStagePreparation(
                graph,
                new ResultStagePreparation.BaseProjectionPlan(
                        mainProjection, totalProjection));
    }

    private ResultStagePreparation.BaseProjection buildPreparedBaseProjection(
            ResultStagePlan.Graph graph,
            List<DbColumn> sourceColumns,
            Set<String> publicAliases,
            String hiddenLastConsumerStageId,
            List<Object> expressionValues,
            FDialect dialect) {
        String producerStageId = lastBaseStageId(graph);
        String finalStageId = stageId(graph.diagnostics(), QueryStageType.FINAL_STAGE);
        List<ResultStagePreparation.Projection> projections = new ArrayList<>();
        for (DbColumn source : sourceColumns) {
            String alias = baseOutputAlias(graph, source);
            boolean aggregateState = alias.toLowerCase(Locale.ROOT).startsWith("__foggy_");
            boolean publicResult = publicAliases.contains(alias);
            ResultStagePlan.ColumnRole role = aggregateState
                    ? ResultStagePlan.ColumnRole.INTERNAL_AGGREGATE_STATE
                    : publicResult
                    ? ResultStagePlan.ColumnRole.PUBLIC_RESULT
                    : ResultStagePlan.ColumnRole.HIDDEN_DEPENDENCY;
            String lastConsumerStageId =
                    role == ResultStagePlan.ColumnRole.HIDDEN_DEPENDENCY
                            && hiddenLastConsumerStageId != null
                            ? hiddenLastConsumerStageId : finalStageId;
            String lineage = StringUtils.isNotEmpty(source.getAlias())
                    ? source.getAlias() : alias;
            ResultStagePlan.Column column = new ResultStagePlan.Column(
                    alias, role, producerStageId, lastConsumerStageId,
                    source.getType(), lineage,
                    BoundSqlExpression.of(dialect.quoteIdentifier(alias)));
            projections.add(new ResultStagePreparation.Projection(source, column));
        }
        return new ResultStagePreparation.BaseProjection(projections, expressionValues);
    }

    private ResultStagePlan.Graph prepareWindowResultStageGraph(
            QueryStagePlan stagePlan,
            DbQueryRequestDef queryRequest,
            List<DbColumn> originalSelectCols,
            List<WindowColumnInfo> windowColumns,
            List<DbColumn> baseColumns,
            JdbcQuery.JdbcOrder savedOrder,
            FDialect dialect) {
        Map<String, DbColumnType> availableAliases = new LinkedHashMap<>();
        for (DbColumn column : originalSelectCols) {
            availableAliases.put(resultOutputAlias(column, windowColumns), ProjectionFilterValues.typeOf(column));
        }

        windowColumns.forEach(w -> availableAliases.put(w.column.getAlias(), ProjectionFilterValues.typeOf(w.column)));
        baseColumns.forEach(c -> availableAliases.putIfAbsent(projectionAlias(c), ProjectionFilterValues.typeOf(c)));
        Set<String> produced = baseColumns.stream().map(ResultStagePreparationFactory::projectionAlias)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        for (QueryStagePlan.Stage stage : stagePlan.getStages()) {
            List<DbColumn> layer = windowColumns.stream().map(w -> w.column)
                    .filter(c -> resultStageId(c).equals(stage.getId())).toList();
            for (DbColumn column : layer) {
                if (column instanceof CalculatedDbColumn calc) {
                    for (DbQueryColumn ref : calc.getReferencedColumns()) {
                        if (!produced.contains(projectionAlias(ref))) throw new IllegalArgumentException(
                                "RESULT_STAGE_INPUT_UNAVAILABLE: " + column.getAlias() + " requires " + projectionAlias(ref) + " at " + stage.getId());
                    }
                }
            }
            layer.forEach(c -> produced.add(c.getAlias()));
        }
        List<ResultStagePlan.Column> computedWindowColumns = new ArrayList<>();
        for (WindowColumnInfo window : windowColumns) {
            String alias = window.column.getAlias();
            computedWindowColumns.add(new ResultStagePlan.Column(
                    alias,
                    ResultStagePlan.ColumnRole.RESULT_STAGE_ONLY,
                    resultStageId(window.column),
                    "final",
                    window.column.getType(),
                    alias,
                    BoundSqlExpression.of(window.column.getDeclare())));
        }

        List<BoundSqlExpression> resultFilters = new ArrayList<>();
        if (queryRequest.getPostSlice() != null) {
            for (SliceRequestDef slice : queryRequest.getPostSlice()) {
                List<Object> params = new ArrayList<>();
                String filterSql = buildPostAggregateFilterSql(
                        slice, dialect, availableAliases, params);
                resultFilters.add(new BoundSqlExpression(filterSql, params));
            }
        }

        List<ResultStagePlan.Stage> stages = new ArrayList<>();
        for (QueryStagePlan.Stage diagnostic : stagePlan.getStages()) {
            QueryStageType type = diagnostic.getType();
            if (type == QueryStageType.WINDOW_RESULT_STAGE || type == QueryStageType.RESULT_CALC_STAGE) {
                List<ResultStagePlan.Column> layer = computedWindowColumns.stream()
                        .filter(c -> c.producerStageId().equals(diagnostic.getId())).toList();
                stages.add(new ResultStagePlan.Stage(
                        diagnostic.getId(), type, type == QueryStageType.WINDOW_RESULT_STAGE ? "__POST_RESULT_STAGE__" : diagnostic.getId(),
                        layer, List.of(), List.of()));
            } else if (type == QueryStageType.FINAL_STAGE) {
                stages.add(windowFinalStage(diagnostic.getId(), resultFilters, savedOrder, windowColumns, dialect));
            } else {
                stages.add(ResultStagePlan.Stage.metadata(
                        diagnostic.getId(), type, "stage1"));
            }
        }
        return ResultStagePlan.Graph.create(stagePlan, stages);
    }

    private ResultStagePlan.Graph preparePostAggregateResultStageGraph(
            QueryStagePlan stagePlan,
            DbQueryRequestDef queryRequest,
            List<DbColumn> originalSelectCols,
            List<SliceRequestDef> postAggregateSlice,
            JdbcQuery.JdbcOrder boundOrder,
            FDialect dialect, Map<String, List<String>> partitions) {
        String postAggregateStageId = stageId(
                stagePlan, QueryStageType.POST_AGGREGATE_STAGE);
        String finalStageId = stageId(stagePlan, QueryStageType.FINAL_STAGE);
        Map<String, DbColumnType> finalAliases = new LinkedHashMap<>();
        Map<String, String> measures = new LinkedHashMap<>();
        for (DbColumn column : originalSelectCols) {
            finalAliases.put(column.getAlias(), ProjectionFilterValues.typeOf(column));
            if (column instanceof CalculatedDbColumn calculated && calculated.hasAggregate()
                    && !calculated.isResultStage()) {
                measures.put(calculated.getName(), column.getAlias());
            }
        }

        List<ResultStagePlan.Column> postAggregateColumns = new ArrayList<>();
        for (PostAggregateCalculationDef calc : queryRequest.getPostAggregateCalculations()) {
            String output = measures.get(calc.getMeasure());
            if (StringUtils.isEmpty(output)) {
                throw RX.throwAUserTip("POST_AGGREGATE_MEASURE_NOT_FOUND: no selected aggregate output for '"
                        + calc.getMeasure() + "' in '" + calc.getName() + "'.");
            }
            String measureRef = "stage1." + dialect.quoteIdentifier(output);
            String partition = "";
            if (!calc.getRemovedGroupKeys().isEmpty()) {
                var keys = partitions.get(calc.getName());
                if (keys == null) throw new IllegalStateException("Unbound CALCULATE partition for " + calc.getName());
                if (!keys.isEmpty()) partition = "PARTITION BY " + keys.stream()
                        .map(key -> "stage1." + dialect.quoteIdentifier(key)).collect(Collectors.joining(", "));
            }
            postAggregateColumns.add(new ResultStagePlan.Column(
                    calc.getName(),
                    ResultStagePlan.ColumnRole.RESULT_STAGE_ONLY,
                    postAggregateStageId,
                    finalStageId,
                    DbColumnType.NUMBER,
                    output,
                    BoundSqlExpression.of(buildPostAggregateCalculationSql(calc, measureRef, partition))));
            finalAliases.put(calc.getName(), DbColumnType.NUMBER);
        }

        List<BoundSqlExpression> resultFilters = new ArrayList<>();
        List<SliceRequestDef> resultStageSlice = new ArrayList<>();
        if (postAggregateSlice != null) {
            resultStageSlice.addAll(postAggregateSlice);
        }
        if (queryRequest.getPostSlice() != null) {
            resultStageSlice.addAll(queryRequest.getPostSlice());
        }
        for (SliceRequestDef slice : resultStageSlice) {
            List<Object> params = new ArrayList<>();
            resultFilters.add(new BoundSqlExpression(
                    buildPostAggregateFilterSql(slice, dialect, finalAliases, params),
                    params));
        }

        List<BoundSqlExpression> finalOrders = new ArrayList<>();
        Set<String> orderedAliases = new LinkedHashSet<>();
        if (boundOrder != null) {
            for (DbQueryOrderColumnImpl order : boundOrder.getOrders()) {
                String alias = order.getSelectColumn().getAlias();
                if (!finalAliases.containsKey(alias) || !orderedAliases.add(alias)) {
                    continue;
                }
                String orderSql = OrderBySqlRenderer.render(dialect.quoteIdentifier(alias),
                        order.getOrder() == null ? null : order.getOrder().toUpperCase(Locale.ROOT),
                        order.isNullFirst(), order.isNullLast(), dialect);
                finalOrders.add(BoundSqlExpression.of(orderSql));
            }
        }

        boolean hasWindowResultStage = stagePlan.hasStage(QueryStageType.WINDOW_RESULT_STAGE);
        List<ResultStagePlan.Stage> stages = new ArrayList<>();
        for (QueryStagePlan.Stage diagnostic : stagePlan.getStages()) {
            QueryStageType type = diagnostic.getType();
            if (type == QueryStageType.POST_AGGREGATE_STAGE) {
                stages.add(new ResultStagePlan.Stage(
                        diagnostic.getId(), type, "post_stage",
                        postAggregateColumns,
                        hasWindowResultStage ? List.of() : resultFilters,
                        List.of()));
            } else if (type == QueryStageType.WINDOW_RESULT_STAGE) {
                stages.add(new ResultStagePlan.Stage(
                        diagnostic.getId(), type, "__POST_RESULT_STAGE__",
                        List.of(), resultFilters, List.of()));
            } else if (type == QueryStageType.FINAL_STAGE) {
                stages.add(new ResultStagePlan.Stage(
                        diagnostic.getId(), type, "final",
                        List.of(), List.of(), finalOrders));
            } else {
                stages.add(ResultStagePlan.Stage.metadata(
                        diagnostic.getId(), type, "stage1"));
            }
        }
        return ResultStagePlan.Graph.create(stagePlan, stages);
    }

    private String resultStageId(DbColumn column) {
        if (column instanceof CalculatedDbColumn calculated && calculated.getResultStageDepth() > 1)
            return "result_calc_" + calculated.getResultStageDepth();
        return "window_result";
    }

    private List<WindowColumnInfo> identifyWindowColumns(List<DbColumn> columns,
            IdentityHashMap<DbColumn, DbColumn> aggregateSourceColumns) {
        List<WindowColumnInfo> result = new ArrayList<>();
        for (int i = 0; i < columns.size(); i++) {
            DbColumn column = columns.get(i);
            // WINDOW describes how to total an output. Recover its producer before scheduling it.
            CalculatedDbColumn source = sourceCalculatedColumn(column, aggregateSourceColumns);
            if (source != null ? source.isResultStage() : column instanceof AggregationDbColumn aggregation
                    && aggregation.getAggregation() == DbAggregation.WINDOW) {
                result.add(new WindowColumnInfo(i, column));
            }
        }
        return result;
    }

    private ResultStagePlan.Stage windowFinalStage(
            String stageId,
            List<BoundSqlExpression> filters,
            JdbcQuery.JdbcOrder savedOrder,
            List<WindowColumnInfo> windowColumns,
            FDialect dialect) {
        List<BoundSqlExpression> orders = new ArrayList<>();
        boolean requiresWindowInput = false;
        List<DbQueryOrderColumnImpl> boundOrders = savedOrder == null ? List.of() : savedOrder.getOrders();
        for (DbQueryOrderColumnImpl order : boundOrders) {
            DbColumn orderCol = order.getSelectColumn();
            WindowColumnInfo window = windowColumns.stream()
                    .filter(w -> w.column.getAlias().equals(orderCol.getAlias())).findFirst().orElse(null);
            if (window != null) {
                // An omitted alias cannot be read from the final SELECT. An emulated null rank
                // also needs an input column, since it wraps the alias in an expression.
                requiresWindowInput |= window.originalIndex < 0 || (!dialect.supportsNativeNullsOrdering()
                        && (order.isNullFirst() || order.isNullLast()));
            }
            String alias = window == null ? projectionAlias(orderCol) : orderCol.getAlias();
            orders.add(BoundSqlExpression.of(OrderBySqlRenderer.render(dialect.quoteIdentifier(alias),
                    order.getOrder(), order.isNullFirst(), order.isNullLast(), dialect)));
        }
        return new ResultStagePlan.Stage(stageId, QueryStageType.FINAL_STAGE, "final",
                List.of(), filters, orders, requiresWindowInput);
    }

    private String buildPostAggregateCalculationSql(
            PostAggregateCalculationDef calc,
            String measureRef, String partition) {
        String kind = StringUtils.isEmpty(calc.getKind()) ? "" : calc.getKind();
        return switch (kind) {
            case "ratioToTotal" -> formatRatioPostAggregate(
                    calc, measureRef + " / NULLIF(SUM(" + measureRef + ") OVER (" + partition + "), 0)");
            case "cumulativeSum" -> cumulativeSumSql(calc, measureRef);
            case "cumulativeRatioToTotal" -> formatRatioPostAggregate(calc,
                    cumulativeSumSql(calc, measureRef) + " / NULLIF(SUM(" + measureRef + ") OVER (), 0)");
            case "rankByMeasure" -> (calc.getWindowMultiplier() == 100 ? "100 * " : "")
                    + "RANK() OVER (ORDER BY " + measureRef + " DESC)";
            default -> throw RX.throwAUserTip(
                    "POST_AGGREGATE_CALCULATION_UNSUPPORTED: unsupported kind '"
                            + kind + "' for '" + calc.getName() + "'.");
        };
    }

    private static String cumulativeSumSql(PostAggregateCalculationDef calc, String measureRef) {
        String frame = calc.isDefaultWindowFrame() ? "" : " ROWS BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW";
        String factor = calc.getWindowMultiplier() == 100 ? "100e0 * " : "";
        return factor + "SUM(" + measureRef + ") OVER (ORDER BY " + measureRef + " DESC" + frame + ")";
    }

    private String formatRatioPostAggregate(PostAggregateCalculationDef calc, String expr) {
        // Promote before division. Multiplying an already-truncated ratio cannot recover its fraction.
        return ("percent".equals(calc.getFormat()) ? "100e0 * " : "1e0 * ") + expr;
    }

    private String buildPostAggregateFilterSql(
            CondRequestDef slice,
            FDialect dialect,
            Map<String, DbColumnType> availableAliases,
            List<Object> params) {
        if (slice._isLogicalGroup()) {
            List<String> parts = new ArrayList<>();
            for (CondRequestDef child : slice._getGroupChildren()) {
                parts.add(buildPostAggregateFilterSql(
                        child, dialect, availableAliases, params));
            }
            String link = " " + slice._getGroupLink() + " ";
            return "(" + String.join(link, parts) + ")";
        }
        String field = slice.getField();
        if (!availableAliases.containsKey(field)) {
            throw RX.throwAUserTip(
                    "POST_AGGREGATE_SLICE_FIELD_NOT_SELECTED: slice field '" + field
                            + "' is not available in the post-aggregate stage.");
        }
        String column = dialect.quoteIdentifier(field);
        DbColumnType type = availableAliases.get(field);
        String op = slice.getOp() == null ? "=" : slice.getOp().trim().toLowerCase(Locale.ROOT);
        Object value = slice.getValue();
        switch (op) {
            case "is null", "isnull", "null": return column + " IS NULL";
            case "is not null", "isnotnull", "!null": return column + " IS NOT NULL";
            case "in", "not in", "notin", "nin": {
                if (!(value instanceof List<?> values) || values.isEmpty() || values.stream().anyMatch(java.util.Objects::isNull)) {
                    throw RX.throwAUserTip("POST_AGGREGATE_SLICE_VALUE_INVALID: " + op + " requires a nonempty list of values.");
                }
                for (Object item : values) params.add(ProjectionFilterValues.bind(dialect, type, field, op, item));
                String bindings = String.join(", ", java.util.Collections.nCopies(values.size(), "?"));
                return column + ("in".equals(op) ? " IN (" : " NOT IN (") + bindings + ")";
            }
            case "[]", "[)", "(]", "()": {
                if (!(value instanceof List<?> bounds) || bounds.size() != 2
                        || bounds.get(0) == null || bounds.get(1) == null) {
                    throw RX.throwAUserTip("POST_AGGREGATE_SLICE_VALUE_INVALID: " + op + " requires two bounds.");
                }
                for (Object item : bounds) params.add(ProjectionFilterValues.bind(dialect, type, field, op, item));
                return "(" + column + (op.startsWith("[") ? " >= ?" : " > ?")
                        + " AND " + column + (op.endsWith("]") ? " <= ?" : " < ?") + ")";
            }
        }
        String comparison = switch (op) {
            case "eq", "=" -> "=";
            case "ne", "<>", "!=" -> "!=";
            case "gt", ">" -> ">";
            case "gte", ">=" -> ">=";
            case "lt", "<" -> "<";
            case "lte", "<=" -> "<=";
            case "like", "not like" -> op;
            default -> throw RX.throwAUserTip("POST_AGGREGATE_SLICE_OPERATOR_UNSUPPORTED: " + op);
        };
        if (value == null || value instanceof List<?> || value instanceof java.util.Map<?, ?>) {
            throw RX.throwAUserTip("POST_AGGREGATE_SLICE_VALUE_INVALID: " + op + " requires a scalar value.");
        }
        params.add(ProjectionFilterValues.bind(dialect, type, field, op, value));
        return column + " " + comparison + " ?";
    }

    private CalculatedDbColumn sourceCalculatedColumn(
            DbColumn column,
            IdentityHashMap<DbColumn, DbColumn> aggregateSourceColumns) {
        if (column instanceof CalculatedDbColumn calculated) {
            return calculated;
        }
        DbColumn source = aggregateSourceColumns.get(column);
        return source instanceof CalculatedDbColumn calculated ? calculated : null;
    }

    private static boolean containsProjectionAlias(
            List<DbColumn> columns,
            DbColumn candidate) {
        String candidateAlias = projectionAlias(candidate);
        return columns.stream()
                .anyMatch(column -> candidateAlias.equals(projectionAlias(column)));
    }

    private static String baseOutputAlias(ResultStagePlan.Graph graph, DbColumn column) {
        // Post-aggregate roots retain JDBC aliases. The window-only path wraps its inputs
        // in CteProjectedColumn and uses their logical names instead.
        return graph.diagnostics().requiresPostAggregateRenderer() ? column.getAlias() : projectionAlias(column);
    }

    private static String projectionAlias(DbColumn column) {
        return CteProjectionNames.outputOf(column);
    }

    private String resultOutputAlias(
            DbColumn column,
            List<WindowColumnInfo> windowColumns) {
        return isWindowResultColumn(column, windowColumns)
                ? column.getAlias() : projectionAlias(column);
    }

    private boolean isWindowResultColumn(
            DbColumn column,
            List<WindowColumnInfo> windowColumns) {
        return windowColumns.stream().anyMatch(window -> window.column.getAlias().equals(column.getAlias()));
    }

    private String lastBaseStageId(ResultStagePlan.Graph graph) {
        String stageId = null;
        for (ResultStagePlan.Stage stage : graph.stages()) {
            if (stage.type() == QueryStageType.WINDOW_RESULT_STAGE
                    || stage.type() == QueryStageType.POST_AGGREGATE_STAGE
                    || stage.type() == QueryStageType.FINAL_STAGE) {
                break;
            }
            stageId = stage.stageId();
        }
        if (stageId == null) {
            throw new IllegalArgumentException("Result-stage graph has no base stage");
        }
        return stageId;
    }

    private String stageId(QueryStagePlan stagePlan, QueryStageType type) {
        return stagePlan.getStages().stream()
                .filter(stage -> stage.getType() == type)
                .map(QueryStagePlan.Stage::getId)
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException(
                        "Result-stage diagnostics missing " + type));
    }

    private record WindowColumnInfo(int originalIndex, DbColumn column) {
    }

    @FunctionalInterface
    public interface WindowDependencyResolver {
        DbColumn resolve(DbQueryColumn reference);
    }
}
