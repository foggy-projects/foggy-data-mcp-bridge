package com.foggyframework.dataset.model.engine;

import com.foggyframework.bundle.SystemBundlesContext;
import com.foggyframework.core.ex.RX;
import com.foggyframework.core.trans.ObjectTransFormatter;
import com.foggyframework.core.utils.StringUtils;
import com.foggyframework.dataset.model.common.query.CondType;
import com.foggyframework.dataset.model.def.query.request.*;
import com.foggyframework.dataset.model.engine.compose.SqlGenerationResult;
import com.foggyframework.dataset.model.engine.expression.InlineExpressionParser;
import com.foggyframework.dataset.model.engine.expression.SliceExpressionProcessor;
import com.foggyframework.dataset.db.dialect.DbType;
import com.foggyframework.dataset.db.dialect.FDialect;
import com.foggyframework.dataset.model.engine.expression.CalculateDialectCapabilities;
import com.foggyframework.dataset.model.engine.expression.CalculateQueryContext;
import com.foggyframework.dataset.model.engine.expression.CalculatedFieldService;
import com.foggyframework.dataset.model.engine.expression.BoundSqlExpression;
import com.foggyframework.dataset.model.engine.expression.SqlCalculatedFieldProcessor;
import com.foggyframework.dataset.model.engine.expression.QueryCalculationException;
import com.foggyframework.dataset.model.engine.expression.SqlExpContext;
import com.foggyframework.dataset.model.engine.expression.SqlFragment;
import com.foggyframework.dataset.model.engine.formula.SqlFormulaService;
import com.foggyframework.dataset.model.engine.formula.hierarchy.HierarchyOperator;
import com.foggyframework.dataset.model.engine.formula.hierarchy.HierarchyOperatorService;
import com.foggyframework.dataset.model.engine.dictionary.DictionaryCaptionDbColumn;
import com.foggyframework.dataset.model.engine.join.JoinGraph;
import com.foggyframework.dataset.model.engine.pivot.PivotTelemetry;
import com.foggyframework.dataset.model.engine.pivot.transport.DomainRelationRenderResult;
import com.foggyframework.dataset.model.engine.pivot.transport.DomainRelationRenderer;
import com.foggyframework.dataset.model.engine.pivot.transport.DomainTransportField;
import com.foggyframework.dataset.model.engine.pivot.transport.DomainTransportPlacement;
import com.foggyframework.dataset.model.engine.pivot.transport.DomainTransportPlan;
import com.foggyframework.dataset.model.engine.pivot.transport.DomainTransportRefusalException;
import com.foggyframework.dataset.model.engine.pivot.transport.Mysql57DerivedTableDomainRenderer;
import com.foggyframework.dataset.model.engine.pivot.transport.Mysql8ValuesDomainRenderer;
import com.foggyframework.dataset.model.engine.pivot.transport.PostgresCteDomainRenderer;
import com.foggyframework.dataset.model.engine.pivot.transport.SqlServerCteDomainRenderer;
import com.foggyframework.dataset.model.engine.pivot.transport.SqliteCteDomainRenderer;
import com.foggyframework.dataset.model.engine.pivot.transport.UnsupportedDomainRenderer;
import com.foggyframework.dataset.model.engine.postagg.PostAggregateRatioToTotalSupport;
import com.foggyframework.dataset.model.engine.query.JdbcQuery;
import com.foggyframework.dataset.model.engine.query.CteProjectionNames;
import com.foggyframework.dataset.model.engine.query.GroupAggregations;
import com.foggyframework.dataset.model.engine.query.GroupedProjectionValidator;
import com.foggyframework.dataset.model.engine.query.ProjectionBinding;
import com.foggyframework.dataset.model.engine.query.OrderByFieldBindings;
import com.foggyframework.dataset.model.engine.query.OrderByPlanner;
import com.foggyframework.dataset.model.engine.query.SimpleSqlJdbcQueryVisitor;
import com.foggyframework.dataset.model.engine.query_model.PredefinedCalculatedFieldInjector;
import com.foggyframework.dataset.model.engine.stage.QueryStagePlan;
import com.foggyframework.dataset.model.engine.stage.QueryStagePlanner;
import com.foggyframework.dataset.model.engine.stage.QueryStageType;
import com.foggyframework.dataset.model.engine.stage.result.ResultStagePlan;
import com.foggyframework.dataset.model.engine.stage.result.ResultStagePreparation;
import com.foggyframework.dataset.model.engine.stage.result.ResultStagePreparationFactory;
import com.foggyframework.dataset.model.engine.stage.result.ResultStageRenderer;
import com.foggyframework.dataset.model.engine.total.TotalDataAggregatePlan;
import com.foggyframework.dataset.model.engine.total.TotalDataSqlDialect;
import com.foggyframework.dataset.model.engine.total.SubtotalAverages;
import com.foggyframework.dataset.model.engine.total.TotalDataAggregatePlanFactory;
import com.foggyframework.dataset.model.engine.total.AggregateStateColumnFactory;
import com.foggyframework.dataset.model.engine.total.AlgebraicTotalRenderer;
import com.foggyframework.dataset.model.i18n.DatasetMessages;
import com.foggyframework.dataset.model.impl.AiObject;
import com.foggyframework.dataset.model.impl.DbColumnDelegate;
import com.foggyframework.dataset.model.impl.dimension.DbModelParentChildDimensionImpl;
import com.foggyframework.dataset.model.impl.model.AggregateJoinTableModel;
import com.foggyframework.dataset.model.impl.model.AggregateRelationOutputColumn;
import com.foggyframework.dataset.model.impl.model.AggregateRelationQueryObject;
import com.foggyframework.dataset.model.impl.query.DbQueryGroupColumnImpl;
import com.foggyframework.dataset.model.impl.query.DbQueryOrderColumnImpl;
import com.foggyframework.dataset.model.impl.utils.SqlQueryObject;
import com.foggyframework.dataset.model.plugins.result_set_filter.AggregateMemberFilterPlanner;
import com.foggyframework.dataset.model.plugins.result_set_filter.AggregateMemberFilterPlanner.AggregateMemberFilterPlan;
import com.foggyframework.dataset.model.plugins.result_set_filter.ModelResultContext;
import com.foggyframework.dataset.model.semantic.member.SyntheticMemberRuntimeColumn;
import com.foggyframework.dataset.model.spi.*;
import com.foggyframework.dataset.model.spi.support.AggregationDbColumn;
import com.foggyframework.dataset.model.spi.support.CalculatedDbColumn;
import com.foggyframework.fsscript.DefaultExpEvaluator;
import com.foggyframework.fsscript.exp.FsscriptFunction;
import com.foggyframework.fsscript.parser.spi.ExpEvaluator;
import lombok.AccessLevel;
import lombok.Data;
import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationContext;

import java.sql.Connection;
import java.sql.Types;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Slf4j
@Data
public class JdbcModelQueryEngine implements QueryEngine {
    private static final String AUTO_LIFT_AGGREGATE_SLICE_TO_HAVING_PROPERTY =
            "foggy.dataset.auto-lift-aggregate-slice-to-having";
    private static final String AUTO_LIFT_AGGREGATE_SLICE_TO_HAVING_ENV =
            "FOGGY_DATASET_AUTO_LIFT_AGGREGATE_SLICE_TO_HAVING";
    private static final Set<String> SUPPORTED_POST_AGGREGATE_KINDS = Set.of(
            "ratioToTotal",
            "cumulativeSum",
            "cumulativeRatioToTotal",
            "rankByMeasure"
    );
    private static final Set<String> RATIO_POST_AGGREGATE_KINDS = Set.of(
            "ratioToTotal",
            "cumulativeRatioToTotal"
    );
    private static final Set<String> DICTIONARY_CAPTION_FILTER_OPERATORS = Set.of(
            "=", "===", "!=", "<>", "in", "not in", "nin",
            "isnull", "is null", "isnotnull", "is not null",
            "isnullandempty", "isnotnullandempty"
    );

    JdbcQueryModel jdbcQueryModel;

    JdbcQuery jdbcQuery;

    @Getter(AccessLevel.NONE)
    @Setter(AccessLevel.NONE)
    private GroupAggregations groupAggregations = GroupAggregations.EMPTY;

    SqlFormulaService sqlFormulaService;

    /**
     * 层级操作符服务（用于父子维度）
     */
    HierarchyOperatorService hierarchyOperatorService = new HierarchyOperatorService();

    /**
     * SQL 表达式上下文（用于计算字段）
     */
    SqlExpContext sqlExpContext;

    /**
     * 处理后的计算字段列表
     */
    List<CalculatedDbColumn> calculatedColumns;
    List<SliceRequestDef> postAggregateSlice = new ArrayList<>();
    Map<String, ObjectTransFormatter<?>> outputValueFormatters = new java.util.LinkedHashMap<>();

    /**
     * 内联表达式解析结果（包含聚合信息）
     * 用于判断slice条件是否为聚合条件（需要放入HAVING而非WHERE）
     */
    ModelResultContext.ParsedInlineExpressions parsedInlineExpressions;

    /**
     * 是否将 slice 中的纯聚合条件自动提升到 HAVING。
     * <p>
     * 默认开启，可通过系统属性 foggy.dataset.auto-lift-aggregate-slice-to-having
     * 或环境变量 FOGGY_DATASET_AUTO_LIFT_AGGREGATE_SLICE_TO_HAVING 关闭。
     * </p>
     */
    boolean autoLiftAggregateSliceToHaving = resolveAutoLiftAggregateSliceToHavingDefault();

    /**
     * 不含 ORDER BY 的基础SQL，用于聚合查询的子查询
     */
    String innerSqlWithoutOrder;
    String innerSql;
    String sql;
    String aggSql;

    /**
     * Whether {@link #aggSql} carries mergeable aggregate states (for example
     * AVG as SUM + COUNT). A physical pre-aggregation must not replace this
     * plan unless it exposes the same states explicitly.
     */
    @Setter(AccessLevel.NONE)
    boolean algebraicAggSql;

    /** Bind values owned by aggSql; never inferred from the main query. */
    @Setter(AccessLevel.NONE)
    List<Object> aggValues = List.of();

    /** Request-scoped totalData lowering result, also used by pre-aggregation guards. */
    @Setter(AccessLevel.NONE)
    TotalDataAggregatePlan totalDataAggregatePlan = TotalDataAggregatePlan.notApplicable();

    /** Enabled only for JDBC executions whose result is passed to SubtotalStep. */
    private SubtotalAverages subtotalAverages;

    public boolean hasSubtotalStates() {
        return subtotalAverages != null && !subtotalAverages.isEmpty();
    }

    /** Source expression captured before buildAggColumn1 applies an aggregate wrapper. */
    @Getter(AccessLevel.NONE)
    @Setter(AccessLevel.NONE)
    IdentityHashMap<DbColumn, String> aggregateSourceDeclares = new IdentityHashMap<>();

    /** Original column retained when grouped planning wraps it in AggregationDbColumn. */
    @Getter(AccessLevel.NONE)
    @Setter(AccessLevel.NONE)
    IdentityHashMap<DbColumn, DbColumn> aggregateSourceColumns = new IdentityHashMap<>();

    /**
     * 聚合SQL优化结果（用于调试和测试）
     */
    @Setter(AccessLevel.NONE)
    AggSqlOptimizer.OptimizationResult aggSqlOptimizationResult;

    /** Canonical immutable output of the shared result-stage renderer. */
    @Getter(AccessLevel.NONE)
    @Setter(AccessLevel.NONE)
    ResultStagePlan.RenderResult resultStageRenderResult;

    List values;
    @Getter(AccessLevel.NONE)
    @Setter(AccessLevel.NONE)
    QueryStagePlanner queryStagePlanner = new QueryStagePlanner();
    @Getter(AccessLevel.NONE)
    @Setter(AccessLevel.NONE)
    ResultStageRenderer resultStageRenderer = new ResultStageRenderer();
    @Getter(AccessLevel.NONE)
    @Setter(AccessLevel.NONE)
    ResultStagePreparation resultStagePreparation;
    @Getter(AccessLevel.NONE)
    @Setter(AccessLevel.NONE)
    TotalDataAggregatePlanFactory totalDataAggregatePlanFactory =
            new TotalDataAggregatePlanFactory();
    @Getter(AccessLevel.NONE)
    @Setter(AccessLevel.NONE)
    AggregateStateColumnFactory aggregateStateColumnFactory =
            new AggregateStateColumnFactory();
    @Getter(AccessLevel.NONE)
    @Setter(AccessLevel.NONE)
    ResultStagePreparationFactory resultStagePreparationFactory =
            new ResultStagePreparationFactory(aggregateStateColumnFactory);
    @Getter(AccessLevel.NONE)
    @Setter(AccessLevel.NONE)
    AlgebraicTotalRenderer algebraicTotalRenderer =
            new AlgebraicTotalRenderer(aggregateStateColumnFactory);
    private static final String PATTERN = "^[a-zA-Z\\s]+$";
    private static final Pattern PATTERN_OBJECT = Pattern.compile(PATTERN);
    private static final Pattern SAFE_INTERNAL_IDENTIFIER = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]*$");

    public static void validate(String v) {
        if (StringUtils.isEmpty(v)) {
            return;
        }
        Matcher matcher = PATTERN_OBJECT.matcher(v);

        if (!matcher.matches()) {
            throw new IllegalArgumentException("Invalid . Only letters and spaces are allowed.");
        }
    }

    public JdbcModelQueryEngine(JdbcQueryModel jdbcQueryModel, SqlFormulaService sqlFormulaService) {
        this.jdbcQueryModel = jdbcQueryModel;
        this.sqlFormulaService = sqlFormulaService;
    }

    private static boolean resolveAutoLiftAggregateSliceToHavingDefault() {
        String value = System.getProperty(AUTO_LIFT_AGGREGATE_SLICE_TO_HAVING_PROPERTY);
        if (value == null || value.isBlank()) {
            value = System.getenv(AUTO_LIFT_AGGREGATE_SLICE_TO_HAVING_ENV);
        }
        return value == null || value.isBlank() || Boolean.parseBoolean(value);
    }

    /**
     * 分析查询请求（兼容旧版本调用）
     *
     * @param systemBundlesContext 系统上下文
     * @param queryRequest         查询请求
     * @deprecated 建议使用 {@link #analysisQueryRequest(SystemBundlesContext, ModelResultContext)} 方法
     */
    @Deprecated
    public void analysisQueryRequest(SystemBundlesContext systemBundlesContext, DbQueryRequestDef queryRequest) {
        // 创建临时 Context 以兼容旧调用
        ModelResultContext context = new ModelResultContext();
        context.setRequest(new com.foggyframework.dataset.client.domain.PagingRequest<>());
        context.getRequest().setParam(queryRequest);
        analysisQueryRequest(systemBundlesContext, context);
    }

    /**
     * 分析查询请求（新版本，接受 ModelResultContext）
     * <p>
     * 如果 context 中已有预处理结果（parsedInlineExpressions），则跳过重复解析。
     * </p>
     *
     * @param systemBundlesContext 系统上下文
     * @param context              查询生命周期上下文
     */
    public void analysisQueryRequest(SystemBundlesContext systemBundlesContext, ModelResultContext context) {
        DbQueryRequestDef queryRequest = context.getRequest().getParam();
        RX.notNull(queryRequest, "查询请求不得为空");
        context.mergeRequestExtData(queryRequest.getExtData());
        clearAggregateRelationPushdowns(jdbcQueryModel);

        JdbcQuery jdbcQuery = new JdbcQuery();
        jdbcQuery.setQueryRequest(queryRequest);
        jdbcQuery.setQueryModel(jdbcQueryModel);

        // 使用 QueryModel 缓存的 JoinGraph
        JoinGraph joinGraph = jdbcQueryModel.getMergedJoinGraph();
        jdbcQuery.from(jdbcQueryModel.getQueryObject(), joinGraph);

        // 0. 预处理 columns 中的内联表达式，转换为 calculatedFields
        // 如果 context 中已有预处理结果，则跳过
        preprocessInlineExpressions(queryRequest, context);

        // 0.05 将聚合后计算字段与同层 calculatedFields 分离。
        normalizePostAggregateCalculations(queryRequest);
        Set<String> postAggregateNames = postAggregateNames(queryRequest);

        // 0.1 处理动态计算字段
        groupAggregations = GroupAggregations.bind(queryRequest.getGroupBy());
        try {
            processCalculatedFields(systemBundlesContext, queryRequest, context);
        } catch (QueryCalculationException failure) {
            if ("WINDOW_DIALECT_UNSUPPORTED".equals(failure.getCode())) {
                // The dialect can reject a window before the compiled projections exist.
                // Publish the same stage diagnostics using the original field definitions.
                attachQueryStagePlan(context, queryRequest, jdbcQuery);
            }
            throw failure;
        }

        //1.加入需要查询的列
        List<DbColumn> selectColumns = null;
        if (queryRequest.getColumns() == null || queryRequest.getColumns().isEmpty()) {
            log.debug("查询请求中未定义列，我们直接从查询模型中取相关的列");

            selectColumns = jdbcQueryModel.getSelectColumns(true);

        } else {
            //前端传了查询的列名
            selectColumns = new ArrayList<>(queryRequest.getColumns().size());
            for (String columnName : queryRequest.getColumns()) {
                if (postAggregateNames.contains(columnName)) {
                    if (findCalculatedColumn(columnName) != null
                            || jdbcQueryModel.findJdbcColumnForSelectByName(columnName, false) != null) {
                        throw RX.throwAUserTip("COLUMN_OUTPUT_ALIAS_COLLISION: post-aggregate name '"
                                + columnName + "' hides a selected column.");
                    }
                    continue;
                }
                // 先查找计算字段
                DbColumn calcColumn = findCalculatedColumn(columnName);
                if (calcColumn != null) {
                    selectColumns.add(calcColumn);
                } else {
                    selectColumns.add(jdbcQueryModel.findJdbcColumnForSelectByName(columnName, true));
                }
            }
        }

        if (queryRequest.getExColumns() != null) {
            for (String columnName : queryRequest.getExColumns()) {
//                selectColumns.f
                DbQueryColumn qc = jdbcQueryModel.findJdbcColumnForSelectByName(columnName, false);
                if (qc != null) {
//                    JdbcColumn c = qc.getSelectColumn();
                    selectColumns.remove(qc);
                }
            }
        }

        Map<String, String> outputOwners = new java.util.TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (DbColumn column : selectColumns) {
            if (queryRequest.isWithSubtotals() && queryRequest.hasGroupBy()
                    && "_rowType".equalsIgnoreCase(column.getAlias())) {
                throw RX.throwAUserTip("COLUMN_OUTPUT_ALIAS_COLLISION: '_rowType' is reserved for subtotal rows.");
            }
            String previous = outputOwners.putIfAbsent(column.getAlias(), column.getName());
            if (previous != null && !previous.equals(column.getName())) {
                throw RX.throwAUserTip("COLUMN_OUTPUT_ALIAS_COLLISION: '" + previous + "' and '"
                        + column.getName() + "' both project to '" + column.getAlias() + "'.");
            }
        }
        for (String name : postAggregateNames) {
            if ((queryRequest.isWithSubtotals() && "_rowType".equalsIgnoreCase(name))
                    || outputOwners.putIfAbsent(name, name) != null) {
                throw RX.throwAUserTip("COLUMN_OUTPUT_ALIAS_COLLISION: post-aggregate name '"
                        + name + "' conflicts with another output.");
            }
        }
        jdbcQuery.select(selectColumns);
        captureOutputValueFormatters(selectColumns);

        // DISTINCT 支持：仅在非聚合查询时生效（聚合查询本身通过 GROUP BY 去重）
        if (queryRequest.isDistinct() && !queryRequest.hasGroupBy()) {
            jdbcQuery.getSelect().setDistinct(true);
        }

        rejectPrematureWindowFilters(queryRequest);
        AggregateMemberFilterPlanner.ensurePlanned(context, jdbcQueryModel);

        // 2. 加入切片条件。纯聚合 slice 视为聚合后过滤，自动写入 HAVING。
        Set<String> havingFields = new LinkedHashSet<>();
        jdbcQuery.beginRequestConditionCompilation();
        try {
            boolean hasLiftedAggregateSlice = false;
            List<SliceRequestDef> innerSlice = new ArrayList<>();
            this.postAggregateSlice = new ArrayList<>();
            if (queryRequest.getSlice() != null) {
                splitPostAggregateSlice(
                        queryRequest.getSlice(), postAggregateNames, innerSlice, this.postAggregateSlice);
            }
            if (!innerSlice.isEmpty()) {
                for (SliceRequestDef sliceDef : innerSlice) {
                    if (autoLiftAggregateSliceToHaving) {
                        SliceConditionPhase phase = classifySliceConditionPhase(sliceDef);
                        if (phase == SliceConditionPhase.AGGREGATE) {
                            hasLiftedAggregateSlice = true;
                            buildHaving(context, jdbcQueryModel, jdbcQuery, sliceDef);
                            collectSliceFields(sliceDef, havingFields);
                        } else {
                            buildSlice(context, jdbcQueryModel, jdbcQuery, sliceDef);
                        }
                    } else {
                        rejectAggregateConditionInSlice(sliceDef);
                        buildSlice(context, jdbcQueryModel, jdbcQuery, sliceDef);
                    }
                }
            }
            if (hasLiftedAggregateSlice && !queryRequest.hasGroupBy()) {
                throw RX.throwAUserTip("HAVING_REQUIRES_GROUP_BY: aggregate slice filters are only supported "
                        + "for grouped aggregate queries. Add groupBy/aggregate columns or move row-level "
                        + "filters to slice.");
            }
            List<SliceRequestDef> innerHaving = new ArrayList<>();
            if (queryRequest.getHaving() != null && !queryRequest.getHaving().isEmpty()) {
                splitPostAggregateSlice(
                        queryRequest.getHaving(), postAggregateNames, innerHaving, this.postAggregateSlice);
            }
            if (!innerHaving.isEmpty()) {
                if (!queryRequest.hasGroupBy()) {
                    throw RX.throwAUserTip("HAVING_REQUIRES_GROUP_BY: request.having is only supported for "
                            + "grouped aggregate queries. Add groupBy/aggregate columns or move row-level "
                            + "filters to slice.");
                }
                for (SliceRequestDef havingDef : innerHaving) {
                    buildHaving(context, jdbcQueryModel, jdbcQuery, havingDef);
                    collectSliceFields(havingDef, havingFields);
                }
            }
        } finally {
            jdbcQuery.endRequestConditionCompilation();
        }


        // 3.加权限语句
        // 将 queryModel 和 jdbcQuery 存入 context，供脚本访问
        context.setQueryModel(jdbcQueryModel);
        context.setQuery(jdbcQuery);

        for (FsscriptFunction accessBuilder : jdbcQueryModel.getAccessBuilders()) {
            ExpEvaluator ee = DefaultExpEvaluator.newInstance(systemBundlesContext.getApplicationContext());
            ee.setVar("context", context);
            accessBuilder.autoApply(ee);
        }



        // Bind by SELECT occurrence before GROUP BY replaces sources with aggregate expressions.
        List<ProjectionBinding> projections = groupAggregations.select(
                jdbcQuery.getSelect().getColumns(), queryRequest.hasGroupBy());
        if (queryRequest.hasGroupBy()) {
            GroupedProjectionValidator.validate(projections, groupAggregations,
                    groupedConsumers(queryRequest, havingFields));
            // Omitting the last constant key must not turn empty input into a single global row.
            if (projections.stream().anyMatch(p -> p.stage() == ProjectionBinding.Stage.CONSTANT)
                    && projections.stream().noneMatch(p -> p.stage() == ProjectionBinding.Stage.GROUP_KEY)) {
                if (projections.stream().anyMatch(p -> p.stage() == ProjectionBinding.Stage.AGGREGATE)) {
                    jdbcQuery.getHaving().addRawSql("AND", "COUNT(*) > 0");
                } else {
                    jdbcQuery.getSelect().setDistinct(true);
                }
            }
            for (int idx = 0; idx < projections.size(); idx++) {
                ProjectionBinding projection = projections.get(idx);
                DbColumn column = projection.column();
                boolean calculated = column instanceof CalculatedDbColumn;
                if (projection.alreadyAggregated() && !projection.window()) continue;
                String declare = calculated ? column.getDeclare()
                        : column.getDeclare(systemBundlesContext.getApplicationContext(),
                                jdbcQueryModel.getAlias(column.getQueryObject()), jdbcQueryModel.getDialect());
                DbAggregation op = projection.window() ? DbAggregation.WINDOW : projection.operation();
                AggregationDbColumn output = buildAggColumn1(column.getQueryObject(), declare, column, op);
                // JdbcGroupBy also keeps projections for optimized totals. A constant still
                // needs its public NULL slot, but must never render as a GROUP BY ordinal.
                if (projection.stage() == ProjectionBinding.Stage.CONSTANT) output.setGroupByName(null);
                if (!calculated || projection.stage() == ProjectionBinding.Stage.GROUP_KEY
                        || projection.stage() == ProjectionBinding.Stage.CONSTANT) {
                    jdbcQuery.addGroupBy(output, column);
                }
                jdbcQuery.getSelect().getColumns().set(idx, output);
            }
        }
        planOrderBy(jdbcQuery, queryRequest, projections);


        // 4.生成明细查询语句
        this.jdbcQuery = jdbcQuery;

        DomainTransportSqlInjection domainTransportInjection = applyDomainTransportPlans(context, jdbcQuery);

        // ── CTE Wrapping: detect window CFs and split into two stages ──
        // Window calculated fields (e.g., RANK() OVER(...), ROW_NUMBER() OVER(...))
        // cannot safely reference aliases defined at the same SELECT level in standard SQL.
        // When detected, we generate a two-stage SQL:
        //   Stage 1 (CTE): base aggregations + dimensions (no window CFs, no ORDER BY)
        //   Stage 2 (outer): explicitly project surviving base columns and window CFs from stage1.
        QueryStagePlan stagePlan = attachQueryStagePlan(context, queryRequest, jdbcQuery);
        validateStagePlan(stagePlan, queryRequest);
        this.resultStagePreparation = null;

        AggregateJoinTableModel.setRuntimeFilterContext(context);
        try {
            prepareAggregateRelationProjection(jdbcQuery);
            boolean countToSum = queryRequest.hasGroupBy();
            this.totalDataAggregatePlan = totalDataAggregatePlanFactory.build(
                    queryRequest, jdbcQuery, countToSum,
                    calculatedColumns, aggregateSourceDeclares);
            if (queryRequest.isReturnTotal()
                    && totalDataAggregatePlan.getStatus()
                    == TotalDataAggregatePlan.LoweringStatus.REFUSED) {
                throw RX.throwAUserTip(
                        "TOTAL_DATA_AGGREGATE_NOT_MERGEABLE: "
                                + totalDataAggregatePlan.getRefusalReason());
            }
            FDialect resultDialect = jdbcQueryModel != null
                    ? jdbcQueryModel.getDialect() : FDialect.MYSQL_DIALECT;
            this.resultStagePreparation = resultStagePreparationFactory.build(
                    queryRequest, jdbcQuery, stagePlan, totalDataAggregatePlan,
                    postAggregateSlice, aggregateSourceColumns, resultDialect,
                    reference -> queryRequest.hasGroupBy()
                            ? windowDependencyProjection(systemBundlesContext, reference) : reference, calculatedColumns,
                    needsSubtotalWeights(queryRequest, jdbcQuery) ? subtotalAverages : null,
                    postAggregatePartitions(queryRequest, context, projections));
            if (stagePlan.requiresPostAggregateRenderer()) {
                generateWithPostAggregateWrapping(systemBundlesContext, queryRequest, jdbcQuery, domainTransportInjection, stagePlan);
            } else if (stagePlan.requiresWindowResultRenderer()) {
                generateWithCteWrapping(systemBundlesContext, queryRequest, jdbcQuery, domainTransportInjection, stagePlan);
            } else {
                generateSinglePass(systemBundlesContext, queryRequest, jdbcQuery, domainTransportInjection, stagePlan);
            }

            if (log.isDebugEnabled()) {
                log.debug("生成查询SQL");
                log.debug(this.sql);
                log.debug("聚合SQL");
                log.debug(this.aggSql);
                log.debug("参数");
                log.debug(values == null ? "无" : values.toString());
            }
        } finally {
            AggregateJoinTableModel.clearRuntimeFilterContext();
            clearAggregateRelationPushdowns(jdbcQueryModel);
        }

    }

    private List<CalculatedDbColumn> groupedConsumers(DbQueryRequestDef request, Set<String> havingFields) {
        if (calculatedColumns == null || calculatedColumns.isEmpty()) return List.of();
        Set<String> results = QueryStagePlanner.resultConsumerFields(request);
        // HAVING resolves aggregate names, while result filters and orders can read output aliases.
        return calculatedColumns.stream().filter(column ->
                (column.hasAggregate() && havingFields.contains(column.getName()))
                || (column.isResultStage() && (results.contains(column.getName()) || results.contains(column.getAlias()))))
                .toList();
    }

    private QueryStagePlan attachQueryStagePlan(ModelResultContext context,
                                                DbQueryRequestDef queryRequest,
                                                JdbcQuery jdbcQuery) {
        QueryStagePlan plan = queryStagePlanner.plan(
                queryRequest,
                jdbcQuery,
                jdbcQueryModel.getDialect(),
                calculatedColumns,
                postAggregateSlice
        );
        if (context != null) {
            if (context.getExtData() == null) {
                context.setExtData(new java.util.HashMap<>());
            }
            context.getExtData().put(QueryStagePlan.EXT_DATA_KEY, plan.toDiagnosticsMap());
        }
        return plan;
    }

    private void validateStagePlan(QueryStagePlan stagePlan, DbQueryRequestDef request) {
        if (stagePlan == null || !stagePlan.hasUnsupported()) {
            return;
        }
        if (stagePlan.hasUnsupported("post-aggregate-window-mix-unsupported")) {
            throw new com.foggyframework.dataset.model.engine.expression.QueryCalculationException(
                    "POST_AGGREGATE_WINDOW_MIX_UNSUPPORTED", null, "postAggregateCalculations",
                    "postAggregateCalculations and window calculatedFields cannot be planned together.",
                    "Run the post-aggregate calculation and ordinary window query separately.",
                    Map.of("unsupported", stagePlan.getUnsupported()));
        }
        if (stagePlan.hasUnsupported("post-slice-result-stage-required")) {
            throw RX.throwAUserTip("POST_SLICE_REQUIRES_RESULT_STAGE: postSlice requires a result-stage query such as window calculatedFields or postAggregateCalculations.");
        }
        if (stagePlan.hasUnsupported("window-functions-unsupported")) {
            throw RX.throwAUserTip("WINDOW_RESULT_STAGE_WINDOW_FUNCTION_UNSUPPORTED: dialect "
                    + stagePlan.getDialect() + " does not support window functions.");
        }
        if (stagePlan.hasUnsupported("window-derived-rendering-unsupported")) {
            throw RX.throwAUserTip("WINDOW_RESULT_STAGE_DERIVED_RENDERING_UNSUPPORTED: dialect "
                    + stagePlan.getDialect()
                    + " cannot render window result stages without CTE support in the current planner.");
        }
        throw RX.throwAUserTip("QUERY_STAGE_PLAN_UNSUPPORTED: " + String.join(", ", stagePlan.getUnsupported()));
    }

    private boolean hasAggregateSelect(JdbcQuery jdbcQuery) {
        if (jdbcQuery == null || jdbcQuery.getSelect() == null || jdbcQuery.getSelect().getColumns() == null) {
            return false;
        }
        for (DbColumn column : jdbcQuery.getSelect().getColumns()) {
            if (column instanceof AggregationDbColumn) {
                return true;
            }
            if (column instanceof CalculatedDbColumn calcColumn && calcColumn.hasAggregate()) {
                return true;
            }
        }
        return false;
    }

    private void clearAggregateRelationPushdowns(JdbcQueryModel jdbcQueryModel) {
        for (AggregateRelationQueryObject queryObject : collectAggregateRelationQueryObjects(jdbcQueryModel)) {
            queryObject.clearAggregateRelationPushdowns();
        }
    }

    private void prepareAggregateRelationProjection(JdbcQuery jdbcQuery) {
        List<AggregateRelationQueryObject> queryObjects = collectAggregateRelationQueryObjects(jdbcQueryModel);
        if (queryObjects.isEmpty()) {
            return;
        }
        boolean pruningEnabled = jdbcQuery != null && !jdbcQuery.isRawSqlConditionAdded();
        for (AggregateRelationQueryObject queryObject : queryObjects) {
            queryObject.setAggregateRelationProjectionPruningEnabled(pruningEnabled);
        }
        if (!pruningEnabled || jdbcQuery == null) {
            return;
        }

        if (jdbcQuery.getSelect() != null && jdbcQuery.getSelect().getColumns() != null) {
            for (DbColumn column : jdbcQuery.getSelect().getColumns()) {
                markAggregateRelationOutput(column);
            }
        }
        if (jdbcQuery.getOrder() != null && jdbcQuery.getOrder().getOrders() != null) {
            for (DbQueryOrderColumnImpl order : jdbcQuery.getOrder().getOrders()) {
                markAggregateRelationOutput(order == null ? null : order.getSelectColumn());
            }
        }
        if (jdbcQuery.getGroup() != null && jdbcQuery.getGroup().getGroups() != null) {
            for (DbQueryGroupColumnImpl group : jdbcQuery.getGroup().getGroups()) {
                markAggregateRelationOutput(group == null ? null : group.getAggColumn());
            }
        }
    }

    private void markAggregateRelationOutput(DbColumn column) {
        if (column == null) {
            return;
        }
        DbColumn source = aggregateSourceColumns.get(column);
        if (source != null) {
            markAggregateRelationOutput(source);
            return;
        }
        AggregateRelationOutputColumn aggregateRelationColumn = column.getDecorate(AggregateRelationOutputColumn.class);
        if (aggregateRelationColumn != null) {
            AggregateRelationQueryObject queryObject = resolveAggregateRelationQueryObject(column.getQueryObject());
            if (queryObject != null) {
                queryObject.markAggregateRelationOutput(aggregateRelationColumn);
            }
            return;
        }
        AggregateRelationQueryObject queryObject = resolveAggregateRelationQueryObject(column.getQueryObject());
        if (queryObject != null) {
            queryObject.markAggregateRelationOutputAlias(column.getAlias());
        }
        if (column instanceof CalculatedDbColumn calculatedColumn
                && calculatedColumn.getReferencedColumns() != null) {
            for (DbQueryColumn referencedColumn : calculatedColumn.getReferencedColumns()) {
                markAggregateRelationOutput(referencedColumn);
            }
        }
    }

    private AggregateRelationQueryObject resolveAggregateRelationQueryObject(QueryObject queryObject) {
        if (queryObject instanceof AggregateRelationQueryObject aggregateRelationQueryObject) {
            return aggregateRelationQueryObject;
        }
        return queryObject == null ? null : queryObject.getDecorate(AggregateRelationQueryObject.class);
    }

    private List<AggregateRelationQueryObject> collectAggregateRelationQueryObjects(JdbcQueryModel jdbcQueryModel) {
        List<AggregateRelationQueryObject> queryObjects = new ArrayList<>();
        // Generated relations inherit ViewSqlQueryObject value equality. Their
        // initial viewSql is identical even when aliases, sources and request-
        // local pushdown states differ. Visit each physical relation instance
        // once, in model encounter order, rather than dropping equal siblings.
        Map<AggregateRelationQueryObject, Boolean> seen = new IdentityHashMap<>();
        if (jdbcQueryModel == null || jdbcQueryModel.getJdbcModelList() == null) {
            return queryObjects;
        }
        for (TableModel tableModel : jdbcQueryModel.getJdbcModelList()) {
            collectAggregateRelationQueryObject(tableModel == null ? null : tableModel.getQueryObject(), queryObjects, seen);
            if (tableModel == null || tableModel.getVisibleSelectColumns() == null) {
                continue;
            }
            for (DbColumn column : tableModel.getVisibleSelectColumns()) {
                collectAggregateRelationQueryObject(column == null ? null : column.getQueryObject(), queryObjects, seen);
            }
        }
        return queryObjects;
    }

    private void collectAggregateRelationQueryObject(QueryObject queryObject,
                                                     List<AggregateRelationQueryObject> queryObjects,
                                                     Map<AggregateRelationQueryObject, Boolean> seen) {
        AggregateRelationQueryObject aggregateRelationQueryObject = resolveAggregateRelationQueryObject(queryObject);
        if (aggregateRelationQueryObject != null && seen.put(aggregateRelationQueryObject, Boolean.TRUE) == null) {
            queryObjects.add(aggregateRelationQueryObject);
        }
    }

    // ------------------------------------------------------------------
    // CTE Wrapping: Two-Stage SQL generation for Window Calculated Fields
    // ------------------------------------------------------------------

    private Map<String, List<String>> postAggregatePartitions(DbQueryRequestDef request, ModelResultContext context,
                                                               List<ProjectionBinding> projections) {
        Map<String, List<String>> partitions = new LinkedHashMap<>();
        if (request.getPostAggregateCalculations() != null) {
            for (var post : request.getPostAggregateCalculations()) {
                if (post.getRemovedGroupKeys().isEmpty()) continue;
                partitions.put(post.getName(), buildCalculateQueryContext(request, context)
                        .partitionAliases(projections, post.getRemovedGroupKeys(), groupAggregations));
            }
        }
        return partitions;
    }

    private void normalizePostAggregateCalculations(DbQueryRequestDef queryRequest) {
        List<PostAggregateCalculationDef> normalized = queryRequest.getPostAggregateCalculations() == null
                ? new ArrayList<>()
                : new ArrayList<>(queryRequest.getPostAggregateCalculations());
        Set<String> seen = normalized.stream()
                .map(PostAggregateCalculationDef::getName)
                .filter(StringUtils::isNotEmpty)
                .collect(Collectors.toCollection(LinkedHashSet::new));

        if (queryRequest.getCalculatedFields() != null && !queryRequest.getCalculatedFields().isEmpty()) {
            List<CalculatedFieldDef> remaining = new ArrayList<>();
            Set<String> aggregateAliases = PostAggregateRatioToTotalSupport.selectedAggregateAliases(queryRequest);
            for (CalculatedFieldDef cf : queryRequest.getCalculatedFields()) {
                PostAggregateCalculationDef postAggregateCalculation =
                        PostAggregateRatioToTotalSupport.toCalculation(cf, aggregateAliases);
                if (postAggregateCalculation == null) {
                    remaining.add(cf);
                    continue;
                }
                String alias = cf.getName();
                if (!seen.add(alias)) {
                    throw RX.throwAUserTip("POST_AGGREGATE_CALCULATION_DUPLICATE: duplicate postAggregateCalculations name '" + alias + "'.");
                }
                normalized.add(postAggregateCalculation);
            }
            queryRequest.setCalculatedFields(remaining);
        }

        validatePostAggregateCalculations(queryRequest, normalized);
        queryRequest.setPostAggregateCalculations(normalized);
    }

    private void validatePostAggregateCalculations(
            DbQueryRequestDef queryRequest,
            List<PostAggregateCalculationDef> items) {
        if (items == null || items.isEmpty()) {
            return;
        }
        Set<String> aggregateAliases = PostAggregateRatioToTotalSupport.selectedAggregateAliases(queryRequest);
        for (PostAggregateCalculationDef item : items) {
            if (StringUtils.isEmpty(item.getName())) {
                throw RX.throwAUserTip("POST_AGGREGATE_CALCULATION_INVALID: postAggregateCalculations entries require a non-empty name.");
            }
            String kind = StringUtils.isEmpty(item.getKind()) ? "" : item.getKind();
            if (!SUPPORTED_POST_AGGREGATE_KINDS.contains(kind)) {
                throw RX.throwAUserTip("POST_AGGREGATE_CALCULATION_UNSUPPORTED: supported kinds are "
                        + SUPPORTED_POST_AGGREGATE_KINDS + "; got '" + item.getKind()
                        + "' for '" + item.getName() + "'.");
            }
            String scope = StringUtils.isEmpty(item.getScope()) ? "grandTotal" : item.getScope();
            if (!"grandTotal".equals(scope)) {
                throw RX.throwAUserTip("POST_AGGREGATE_CALCULATION_UNSUPPORTED: only scope='grandTotal' is supported in v1.6; got '" + scope + "' for '" + item.getName() + "'.");
            }
            String format = StringUtils.isEmpty(item.getFormat()) ? "ratio" : item.getFormat();
            if (RATIO_POST_AGGREGATE_KINDS.contains(kind) && !"ratio".equals(format) && !"percent".equals(format)) {
                throw RX.throwAUserTip("POST_AGGREGATE_CALCULATION_UNSUPPORTED: format must be 'ratio' or 'percent'; got '" + format + "' for '" + item.getName() + "'.");
            }
            if (!aggregateAliases.contains(item.getMeasure())) {
                throw RX.throwAUserTip("POST_AGGREGATE_MEASURE_NOT_FOUND: postAggregateCalculations '" + item.getName()
                        + "' measure '" + item.getMeasure() + "' must reference a selected aggregate alias from columns[].");
            }
        }
    }

    private Set<String> postAggregateNames(DbQueryRequestDef queryRequest) {
        if (queryRequest == null
                || queryRequest.getPostAggregateCalculations() == null
                || queryRequest.getPostAggregateCalculations().isEmpty()) {
            return Set.of();
        }
        return queryRequest.getPostAggregateCalculations().stream()
                .map(PostAggregateCalculationDef::getName)
                .filter(StringUtils::isNotEmpty)
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    private void rejectPrematureWindowFilters(DbQueryRequestDef queryRequest) {
        if (calculatedColumns == null || calculatedColumns.isEmpty()) {
            return;
        }

        Set<String> windowAliases = calculatedColumns.stream()
                .filter(CalculatedDbColumn::hasWindow)
                .flatMap(col -> java.util.stream.Stream.of(col.getName(), col.getAlias()))
                .filter(StringUtils::isNotEmpty)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        if (windowAliases.isEmpty()) {
            return;
        }

        if (queryRequest.getHaving() != null) {
            Set<String> fields = new LinkedHashSet<>();
            queryRequest.getHaving().forEach(filter -> collectSliceFields(filter, fields));
            fields.retainAll(windowAliases);
            if (!fields.isEmpty()) {
                throw RX.throwAUserTip("WINDOW_CALCULATED_FIELD_HAVING_NOT_SUPPORTED: HAVING cannot reference "
                        + "window results " + fields + ". Filter these results in postSlice.");
            }
        }
        if (queryRequest.getSlice() == null) return;
        Set<String> sliceFields = new LinkedHashSet<>();
        for (SliceRequestDef slice : queryRequest.getSlice()) {
            collectSliceFields(slice, sliceFields);
        }

        List<String> matched = sliceFields.stream()
                .filter(windowAliases::contains)
                .toList();
        if (matched.isEmpty()) {
            return;
        }

        throw RX.throwAUserTip(
                "WINDOW_CALCULATED_FIELD_SLICE_NOT_SUPPORTED: query_model slice cannot reference window calculated field alias "
                        + matched
                        + " from the same request. Return the window field and filter result rows, or use compose_script with a base dsl(...) window calculatedFields query followed by a derived .query({slice:[...]}) stage.");
    }

    /**
     * Legacy single-pass SQL generation (original path, no CTE wrapping).
     * <p>
     * Used when no window calculated fields are present in the query.
     * </p>
     */
    @SuppressWarnings("unchecked")
    private void generateSinglePass(SystemBundlesContext systemBundlesContext,
                                     DbQueryRequestDef queryRequest,
                                     JdbcQuery jdbcQuery,
                                     DomainTransportSqlInjection domainTransportInjection,
                                     QueryStagePlan stagePlan) {
        SimpleSqlJdbcQueryVisitor v = new SimpleSqlJdbcQueryVisitor(
                systemBundlesContext.getApplicationContext(), jdbcQueryModel, queryRequest);
        if (needsSubtotalWeights(queryRequest, jdbcQuery)) {
            subtotalAverages.render(jdbcQuery, totalDataAggregatePlan, v);
        } else {
            jdbcQuery.accept(v);
        }
        List visitorValues = v.getValues();
        if (domainTransportInjection.hasCte()) {
            String ctePrefix = "with " + String.join(",\n", domainTransportInjection.cteFragments()) + "\n";
            this.innerSql = ctePrefix + v.getSql();
            this.innerSqlWithoutOrder = ctePrefix + v.getSqlWithoutOrder();
            List<Object> mergedValues = new ArrayList<>();
            mergedValues.addAll(domainTransportInjection.cteParams());
            mergedValues.addAll(visitorValues);
            values = mergedValues;
        } else {
            values = visitorValues;
            this.innerSql = v.getSql();
            this.innerSqlWithoutOrder = v.getSqlWithoutOrder();
        }
        this.sql = this.innerSql;

        boolean countToSum = queryRequest.hasGroupBy();
        buildAggSqlForStagePlan(systemBundlesContext, queryRequest, jdbcQuery,
                domainTransportInjection, stagePlan, countToSum);
    }

    private boolean needsSubtotalWeights(DbQueryRequestDef request, JdbcQuery query) {
        return subtotalAverages != null && totalDataAggregatePlan.requiresIndependentAggregateStates()
                && (!request.isReturnTotal() || hasMultipleGroupDimensions(query));
    }

    private boolean hasMultipleGroupDimensions(JdbcQuery query) {
        // A one-dimensional result can reuse totalData for its only synthetic row.
        return query.getGroup() != null && query.getGroup().getGroups().stream()
                .filter(group -> group.getAggColumn().getGroupByName() != null)
                .limit(2).count() == 2;
    }

    /**
     * Two-stage CTE wrapping SQL generation for queries with Window Calculated Fields.
     * <p>
     * Architecture (per OPT-compose-cte-wrapping-design.md):
     * <pre>
     * WITH stage1 AS (
     *   SELECT dimension_cols, agg_cols, base_calc_cols
     *   FROM table t
     *   WHERE ...
     *   GROUP BY ...
     *   HAVING ...
     * )
     * SELECT surviving_base_cols, window_cf_1 AS alias1, window_cf_2 AS alias2
     * FROM stage1
     * ORDER BY ...
     * LIMIT ... OFFSET ...
     * </pre>
     * </p>
     * <p>
     * Stage 1 contains all non-window columns (dimensions, measures, base CFs) plus
     * WHERE/GROUP BY/HAVING. Stage 2 references Stage 1 columns by alias and appends
     * window CF expressions (whose OVER clauses reference aliases, not raw expressions)
     * plus the global ORDER BY and LIMIT/OFFSET.
     * </p>
     */
    public static String getCteProjectionAlias(DbColumn col) {
        return CteProjectionNames.outputOf(col);
    }

    private static class CteProjectedColumn extends DbColumnDelegate {
        public CteProjectedColumn(DbColumn delegate) {
            super(delegate);
        }
        @Override
        public String getAlias() {
            return getCteProjectionAlias(delegate);
        }
        @Override
        public AiObject getAi() {
            return delegate.getAi();
        }
        @Override
        public Object getExtData() {
            return delegate.getExtData();
        }
    }

    @SuppressWarnings("unchecked")
    private void generateWithCteWrapping(SystemBundlesContext systemBundlesContext,
                                          DbQueryRequestDef queryRequest,
                                          JdbcQuery jdbcQuery,
                                          DomainTransportSqlInjection domainTransportInjection,
                                          QueryStagePlan stagePlan) {
        FDialect dialect = jdbcQueryModel != null ? jdbcQueryModel.getDialect() : FDialect.MYSQL_DIALECT;

        // ── Identify window CF columns in the SELECT list ──
        // Snapshot columns and indices before mutation
        List<DbColumn> originalSelectCols = new ArrayList<>(jdbcQuery.getSelect().getColumns());
        List<WindowColumnInfo> windowColumns = new ArrayList<>();
        ResultStagePreparation preparation = requireResultStagePreparation();
        Set<String> preparedWindowAliases = preparation.graph().stages().stream()
                .filter(stage -> stage.type() == QueryStageType.WINDOW_RESULT_STAGE || stage.type() == QueryStageType.RESULT_CALC_STAGE)
                .flatMap(stage -> stage.computedColumns().stream())
                .map(ResultStagePlan.Column::alias)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        for (int i = 0; i < originalSelectCols.size(); i++) {
            DbColumn col = originalSelectCols.get(i);
            if (preparedWindowAliases.contains(col.getAlias())) {
                windowColumns.add(new WindowColumnInfo(i, col));
            }
        }

        if (log.isDebugEnabled()) {
            log.debug("CTE Wrapping: {} window CFs detected, generating two-stage SQL", windowColumns.size());
            for (WindowColumnInfo wci : windowColumns) {
                log.debug("  Window CF: alias={}, declare={}", wci.column.getAlias(), wci.column.getDeclare());
            }
        }

        // ── Stage 1: Generate inner SQL WITHOUT window CFs and WITHOUT ORDER BY ──
        // Temporarily replace SELECT columns with stage1-only columns wrapped to ensure correct alias
        List<DbColumn> stage1WrappedCols = new ArrayList<>();
        for (DbColumn col : preparation.sourceColumns(ResultStagePlan.Mode.MAIN)) {
            stage1WrappedCols.add(new CteProjectedColumn(col));
        }
        jdbcQuery.getSelect().setColumns(stage1WrappedCols);

        // Temporarily clear ORDER BY for Stage 1 (will be elevated to Stage 2)
        JdbcQuery.JdbcOrder savedOrder = jdbcQuery.getOrder();
        jdbcQuery.setOrder(null);

        SimpleSqlJdbcQueryVisitor v1 = new SimpleSqlJdbcQueryVisitor(
                systemBundlesContext.getApplicationContext(), jdbcQueryModel, queryRequest);
        v1.getValues().addAll(preparation.expressionValues(ResultStagePlan.Mode.MAIN));
        // Hidden window inputs must retain their multiplicity. Only the public projection
        // participates in DISTINCT, including when the final SQL is used for totalData.
        boolean distinct = jdbcQuery.getSelect().isDistinct();
        try {
            if (stagePlan.isFinalDistinct()) jdbcQuery.getSelect().setDistinct(false);
            jdbcQuery.accept(v1);
        } finally {
            jdbcQuery.getSelect().setDistinct(distinct);
            jdbcQuery.getSelect().setColumns(originalSelectCols);
            jdbcQuery.setOrder(savedOrder);
        }
        String stage1Sql = v1.getSql();
        List<Object> stage1Params = new ArrayList<>(v1.getValues());

        String boundThroughStageId = lastBaseStageId(preparation.graph());
        ResultStagePlan.Executable executable = preparation.bind(
                ResultStagePlan.Mode.MAIN,
                domainTransportInjection.structuredCtes(),
                boundThroughStageId,
                new BoundSqlExpression(stage1Sql, stage1Params),
                buildMainFinalProjection(originalSelectCols, windowColumns, dialect));
        ResultStagePlan.RenderResult rendered = resultStageRenderer.render(executable, dialect);

        // Note: LIMIT/OFFSET remains owned by the upper-layer pagination framework.
        applySharedResultStageRender(rendered);

        boolean countToSum = queryRequest.hasGroupBy();
        buildAggSqlForStagePlan(systemBundlesContext, queryRequest, jdbcQuery,
                domainTransportInjection, stagePlan, countToSum);
    }

    private List<ResultStagePlan.FinalProjection> buildMainFinalProjection(
            List<DbColumn> originalSelectCols,
            List<WindowColumnInfo> windowColumns,
            FDialect dialect) {
        List<ResultStagePlan.FinalProjection> projections = new ArrayList<>();
        for (DbColumn column : originalSelectCols) {
            boolean window = isWindowResultColumn(column, windowColumns);
            // Window expressions use the internal CTE name. Consumers of this query
            // (including composed queries) reference the model's public alias.
            String sourceAlias = window ? column.getAlias() : getCteProjectionAlias(column);
            String outputAlias = StringUtils.isNotEmpty(column.getAlias()) ? column.getAlias() : sourceAlias;
            projections.add(new ResultStagePlan.FinalProjection(
                    outputAlias,
                    window
                            ? ResultStagePlan.ColumnRole.RESULT_STAGE_ONLY
                            : ResultStagePlan.ColumnRole.PUBLIC_RESULT,
                    column.getType(),
                    BoundSqlExpression.of(dialect.quoteIdentifier(sourceAlias))));
        }
        appendSubtotalWeightProjections(projections);
        return projections;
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

    private ResultStagePreparation requireResultStagePreparation() {
        if (resultStagePreparation == null) {
            throw new IllegalStateException(
                    "Result-stage SQL visitor started before request preparation");
        }
        return resultStagePreparation;
    }

    private boolean isWindowResultColumn(
            DbColumn column,
            List<WindowColumnInfo> windowColumns) {
        for (WindowColumnInfo window : windowColumns) {
            if (window.column == column) {
                return true;
            }
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private void generateWithPostAggregateWrapping(SystemBundlesContext systemBundlesContext,
                                                   DbQueryRequestDef queryRequest,
                                                   JdbcQuery jdbcQuery,
                                                   DomainTransportSqlInjection domainTransportInjection,
                                                   QueryStagePlan stagePlan) {
        FDialect dialect = jdbcQueryModel != null ? jdbcQueryModel.getDialect() : FDialect.MYSQL_DIALECT;
        if (stagePlan.usesDerivedTableRendering() && domainTransportInjection.hasCte()) {
            throw RX.throwAUserTip("DERIVED_STAGE_CTE_TRANSPORT_UNSUPPORTED: the current dialect cannot combine derived-table stage fallback with CTE-based domain transport.");
        }

        List<DbColumn> originalSelectCols = new ArrayList<>(jdbcQuery.getSelect().getColumns());
        ResultStagePreparation preparation = requireResultStagePreparation();
        JdbcQuery.JdbcOrder savedOrder = jdbcQuery.getOrder();
        jdbcQuery.getSelect().setColumns(
                new ArrayList<>(preparation.sourceColumns(ResultStagePlan.Mode.MAIN)));
        jdbcQuery.setOrder(null);

        SimpleSqlJdbcQueryVisitor v1 = new SimpleSqlJdbcQueryVisitor(
                systemBundlesContext.getApplicationContext(), jdbcQueryModel, queryRequest);
        v1.getValues().addAll(preparation.expressionValues(ResultStagePlan.Mode.MAIN));
        jdbcQuery.accept(v1);
        String stage1Sql = v1.getSql();
        List<Object> stage1Params = new ArrayList<>(v1.getValues());

        jdbcQuery.getSelect().setColumns(new ArrayList<>(originalSelectCols));
        jdbcQuery.setOrder(savedOrder);

        ResultStagePlan.Executable executable = preparation.bind(
                ResultStagePlan.Mode.MAIN,
                domainTransportInjection.structuredCtes(),
                lastBaseStageId(preparation.graph()),
                new BoundSqlExpression(stage1Sql, stage1Params),
                buildPostAggregateMainFinalProjection(queryRequest, originalSelectCols, dialect));
        ResultStagePlan.RenderResult rendered = resultStageRenderer.render(executable, dialect);
        applySharedResultStageRender(rendered);

        boolean countToSum = queryRequest.hasGroupBy();
        buildAggSqlForStagePlan(systemBundlesContext, queryRequest, jdbcQuery,
                domainTransportInjection, stagePlan, countToSum);
    }

    private List<ResultStagePlan.FinalProjection> buildPostAggregateMainFinalProjection(
            DbQueryRequestDef queryRequest,
            List<DbColumn> originalSelectCols,
            FDialect dialect) {
        List<ResultStagePlan.FinalProjection> projections = new ArrayList<>();
        for (DbColumn column : originalSelectCols) {
            projections.add(new ResultStagePlan.FinalProjection(
                    column.getAlias(),
                    ResultStagePlan.ColumnRole.PUBLIC_RESULT,
                    column.getType(),
                    BoundSqlExpression.of(dialect.quoteIdentifier(column.getAlias()))));
        }
        for (PostAggregateCalculationDef calc : queryRequest.getPostAggregateCalculations()) {
            projections.add(new ResultStagePlan.FinalProjection(
                    calc.getName(),
                    ResultStagePlan.ColumnRole.RESULT_STAGE_ONLY,
                    DbColumnType.NUMBER,
                    BoundSqlExpression.of(dialect.quoteIdentifier(calc.getName()))));
        }
        appendSubtotalWeightProjections(projections);
        return projections;
    }

    private void appendSubtotalWeightProjections(List<ResultStagePlan.FinalProjection> projections) {
        if (!hasSubtotalStates()) return;
        for (var column : requireResultStagePreparation().baseProjectionPlan().main().columns()) {
            if (subtotalAverages.isWeightAlias(column.alias())) {
                projections.add(new ResultStagePlan.FinalProjection(
                        column.alias(), column.role(), column.type(), column.expression()));
            }
        }
    }

    private void applySharedResultStageRender(ResultStagePlan.RenderResult rendered) {
        this.resultStageRenderResult = rendered;
        this.innerSql = rendered.assembledSql();
        this.innerSqlWithoutOrder = rendered.assembledSqlWithoutOrder();
        this.sql = this.innerSql;
        this.values = rendered.assembledValues();
    }

    /**
     * Returns whether SQL generation produced structured CTE stages.
     */
    public boolean isCteWrapped() {
        return resultStageRenderResult != null
                && !resultStageRenderResult.cteStages().isEmpty();
    }

    /**
     * Returns the canonical, immutable CTE stage list.
     */
    public List<SqlGenerationResult.CteStage> getCteStages() {
        return resultStageRenderResult == null
                ? List.of() : resultStageRenderResult.cteStages();
    }

    /**
     * Creates the structured SQL snapshot consumed by Compose and semantic planners.
     * Result-stage runtime objects remain internal to the engine.
     */
    public SqlGenerationResult toSqlGenerationResult(Map<String, Object> diagnostics) {
        if (isCteWrapped()) {
            return new SqlGenerationResult(
                    resultStageRenderResult.outerSql(),
                    resultStageRenderResult.outerValues(),
                    this,
                    resultStageRenderResult.cteStages(),
                    diagnostics);
        }
        return new SqlGenerationResult(sql, values, this, List.of(), diagnostics);
    }

    /** @deprecated use {@link #getCteStages()} as the canonical representation. */
    @Deprecated(since = "9.3.0", forRemoval = true)
    public String getCteStage1Sql() {
        SqlGenerationResult.CteStage stage = stage1Cte();
        return stage == null ? null : stage.sql();
    }

    /** @deprecated use {@link #getCteStages()} as the canonical representation. */
    @Deprecated(since = "9.3.0", forRemoval = true)
    public List<Object> getCteStage1Params() {
        SqlGenerationResult.CteStage stage = stage1Cte();
        return stage == null ? null : stage.params();
    }

    /** @deprecated use {@link #getCteStages()} as the canonical representation. */
    @Deprecated(since = "9.3.0", forRemoval = true)
    public String getCteStage1Alias() {
        SqlGenerationResult.CteStage stage = stage1Cte();
        return stage == null ? null : stage.alias();
    }

    /** @deprecated use {@link #toSqlGenerationResult(Map)}. */
    @Deprecated(since = "9.3.0", forRemoval = true)
    public String getCteOuterSelectSql() {
        return isCteWrapped() ? resultStageRenderResult.outerSql() : null;
    }

    /** @deprecated use {@link #toSqlGenerationResult(Map)}. */
    @Deprecated(since = "9.3.0", forRemoval = true)
    public List<Object> getCteOuterSelectParams() {
        return isCteWrapped() ? resultStageRenderResult.outerValues() : List.of();
    }

    private SqlGenerationResult.CteStage stage1Cte() {
        return getCteStages().stream()
                .filter(stage -> "stage1".equals(stage.alias()))
                .findFirst()
                .orElse(null);
    }

    private void buildAggSqlForStagePlan(SystemBundlesContext systemBundlesContext,
                                         DbQueryRequestDef queryRequest,
                                         JdbcQuery jdbcQuery,
                                         DomainTransportSqlInjection domainTransportInjection,
                                         QueryStagePlan stagePlan,
                                         boolean countToSum) {
        TotalDataAggregatePlan plan = this.totalDataAggregatePlan;
        if (plan.getStatus() == TotalDataAggregatePlan.LoweringStatus.LOWERED) {
            AlgebraicTotalRenderer.DomainTransport domainTransport =
                    domainTransportInjection == null ? null
                            : new AlgebraicTotalRenderer.DomainTransport(
                            domainTransportInjection.structuredCtes(),
                            domainTransportInjection.cteFragments(),
                            domainTransportInjection.cteParams());
            BoundSqlExpression rendered = algebraicTotalRenderer.render(
                    systemBundlesContext, jdbcQueryModel, queryRequest, jdbcQuery,
                    domainTransport, plan, resultStagePreparation, resultStageRenderer);
            this.aggSql = rendered.sql();
            this.aggValues = rendered.values();
            this.algebraicAggSql = true;
            this.aggSqlOptimizationResult = null;
            return;
        }
        this.algebraicAggSql = false;
        this.aggValues = this.values == null ? List.of() : new ArrayList<>(this.values);
        boolean optimizeAggSql = queryRequest.isOptimizeAggSqlEnabled()
                && (stagePlan == null || !stagePlan.requiresFinalStageAggSql());
        if (optimizeAggSql) {
            AggSqlOptimizer optimizer = new AggSqlOptimizer(jdbcQueryModel, jdbcQuery, systemBundlesContext, queryRequest);
            this.aggSqlOptimizationResult = optimizer.buildOptimizedAggSql(this.innerSqlWithoutOrder, countToSum);
            this.aggSql = this.aggSqlOptimizationResult.getOptimizedSql();
            if (log.isDebugEnabled() && this.aggSqlOptimizationResult.isOptimizationApplied()) {
                log.debug("聚合SQL优化: {}", this.aggSqlOptimizationResult.getSummary());
            }
            return;
        }
        this.aggSql = buildAggSql(systemBundlesContext, null, null, false, countToSum);
        this.aggSqlOptimizationResult = null;
        if (log.isDebugEnabled() && queryRequest.isOptimizeAggSqlEnabled()
                && stagePlan != null && stagePlan.requiresFinalStageAggSql()) {
            log.debug("聚合SQL优化跳过: {}", stagePlan.aggSqlOptimizationPolicy());
        }
    }

    /**
     * Holds a window CF column and its original index in the SELECT list.
     * Used during CTE wrapping to preserve column ordering.
     */
    private record WindowColumnInfo(int originalIndex, DbColumn column) {}

    @SuppressWarnings("unchecked")
    private DomainTransportSqlInjection applyDomainTransportPlans(ModelResultContext context, JdbcQuery jdbcQuery) {
        if (context == null || context.getExtData() == null) {
            return DomainTransportSqlInjection.empty();
        }
        Object rawPlans = context.getExtData().get(DomainTransportPlan.EXT_DATA_KEY);
        if (!(rawPlans instanceof List<?> rawList) || rawList.isEmpty()) {
            return DomainTransportSqlInjection.empty();
        }

        List<DomainTransportPlan> plans = rawList.stream()
                .filter(DomainTransportPlan.class::isInstance)
                .map(DomainTransportPlan.class::cast)
                .collect(Collectors.toList());
        if (plans.isEmpty()) {
            return DomainTransportSqlInjection.empty();
        }

        FDialect dialect = jdbcQueryModel.getDialect();
        String databaseVersion = null;
        if (jdbcQueryModel.getDataSource() != null) {
            databaseVersion = getDatabaseProductVersion();
        }
            DomainRelationRenderer renderer = selectDomainRelationRenderer(dialect, databaseVersion);
        String modelName = jdbcQueryModel != null ? jdbcQueryModel.getName() : null;

        List<String> cteFragments = new ArrayList<>();
        List<Object> cteParams = new ArrayList<>();
        List<ResultStagePlan.StructuredCte> structuredCtes = new ArrayList<>();
        for (DomainTransportPlan plan : plans) {
            try {
                validateInternalRelationName(plan.getRelationName());
                DomainRelationRenderResult rendered = renderer.render(dialect, databaseVersion, plan);
                String predicate = buildDomainTransportPredicate(jdbcQuery, plan, dialect);
                if (rendered.getPlacement() == DomainTransportPlacement.CTE) {
                    if (StringUtils.isEmpty(rendered.getCteAlias())
                            || rendered.getCteColumnAliases() == null
                            || StringUtils.isEmpty(rendered.getCteBody())) {
                        throw new DomainTransportRefusalException(
                                "CTE domain renderer did not provide structured alias/columns/body");
                    }
                    cteFragments.add(rendered.getSqlFragment());
                    List<Object> convertedParams = new ArrayList<>();
                    for (Object param : rendered.getParams()) {
                        Object converted = dialect.convertParameterValue(param);
                        cteParams.add(converted);
                        convertedParams.add(converted);
                    }
                    structuredCtes.add(new ResultStagePlan.StructuredCte(
                            rendered.getCteAlias(),
                            rendered.getCteColumnAliases(),
                            new BoundSqlExpression(rendered.getCteBody(), convertedParams)));
                    jdbcQuery.getWhere().addRawSql("AND",
                            "exists (select 1 from " + plan.getRelationName() + " _d where " + predicate + ")");
                    jdbcQuery.setNonSliceWhereConditionAdded(true);
                } else if (rendered.getPlacement() == DomainTransportPlacement.DERIVED_TABLE) {
                    jdbcQuery.getWhere().andList(
                            "exists (select 1 from " + rendered.getSqlFragment() + " _d where " + predicate + ")",
                            rendered.getParams());
                    jdbcQuery.setNonSliceWhereConditionAdded(true);
                } else {
                    throw new DomainTransportRefusalException("Unsupported domain transport placement: " + rendered.getPlacement());
                }
                PivotTelemetry.domainTransportApplied(log, modelName, plan.getRelationName(),
                        dialect.getProductName(), rendered.getPlacement().name(), plan.getFields().size(),
                        plan.getTuples().size(), plan.parameterCount());
            } catch (DomainTransportRefusalException e) {
                PivotTelemetry.domainTransportRefused(log, modelName, plan.getRelationName(),
                        dialect.getProductName(), e);
                throw e;
            }
        }

        return new DomainTransportSqlInjection(cteFragments, cteParams, structuredCtes);
    }

    private DomainRelationRenderer selectDomainRelationRenderer(FDialect dialect, String databaseVersion) {
        if (dialect == null) {
            return new UnsupportedDomainRenderer();
        }
        if (dialect == FDialect.POSTGRES_DIALECT || "PostgreSQL".equalsIgnoreCase(dialect.getProductName())) {
            return new PostgresCteDomainRenderer();
        }
        if (dialect == FDialect.SQLITE_DIALECT || "SQLite".equalsIgnoreCase(dialect.getProductName())) {
            return new SqliteCteDomainRenderer();
        }
        if (dialect == FDialect.SQLSERVER_DIALECT || dialect.getDbType() == DbType.SQLSERVER
                || "SQLSERVER".equalsIgnoreCase(dialect.getProductName())) {
            return new SqlServerCteDomainRenderer();
        }
        if (dialect.getClass().getSimpleName().contains("Mysql8")
                || ("MySQL".equalsIgnoreCase(dialect.getProductName()) && supportsMysqlValuesRow(databaseVersion))) {
            return new Mysql8ValuesDomainRenderer();
        }
        if (dialect == FDialect.MYSQL_DIALECT || "MySQL".equalsIgnoreCase(dialect.getProductName())) {
            return new Mysql57DerivedTableDomainRenderer();
        }
        return new UnsupportedDomainRenderer();
    }

    private boolean supportsMysqlValuesRow(String databaseVersion) {
        if (databaseVersion == null || databaseVersion.isEmpty()) {
            return false;
        }
        String[] parts = databaseVersion.split("\\.");
        if (parts.length < 3) {
            return false;
        }
        try {
            int major = parseLeadingInt(parts[0]);
            int minor = parseLeadingInt(parts[1]);
            int patch = parseLeadingInt(parts[2]);
            return major > 8 || (major == 8 && (minor > 0 || (minor == 0 && patch >= 19)));
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private int parseLeadingInt(String value) {
        int end = 0;
        while (end < value.length() && Character.isDigit(value.charAt(end))) {
            end++;
        }
        if (end == 0) {
            throw new NumberFormatException(value);
        }
        return Integer.parseInt(value.substring(0, end));
    }

    private String buildDomainTransportPredicate(JdbcQuery jdbcQuery, DomainTransportPlan plan, FDialect dialect) {
        List<String> predicates = new ArrayList<>();
        for (DomainTransportField field : plan.getFields()) {
            DbColumn jdbcColumn = resolveDomainTransportColumn(field.getName());
            if (jdbcColumn.isCalculatedField()) {
                if (jdbcColumn instanceof CalculatedDbColumn calcColumn && calcColumn.hasAggregate()) {
                    throw new DomainTransportRefusalException(
                            "Domain transport does not support aggregate calculated field: " + field.getName());
                }
                joinReferencedColumns(jdbcQuery, jdbcColumn);
            } else if (jdbcColumn.getQueryObject() != null
                    && !jdbcQuery.getFrom().getFromObject().isRootEqual(jdbcColumn.getQueryObject())) {
                jdbcQuery.join(jdbcColumn.getQueryObject());
            }

            String alias = jdbcColumn.getQueryObject() != null ? jdbcQueryModel.getAlias(jdbcColumn.getQueryObject()) : null;
            String baseSql = buildColumnSql(jdbcColumn, alias);
            String domainSql = "_d." + dialect.quoteIdentifier(field.getName());
            predicates.add(buildNullSafeEquality(baseSql, domainSql, dialect));
        }
        return String.join(" AND ", predicates);
    }

    private DbColumn resolveDomainTransportColumn(String fieldName) {
        DbColumn jdbcColumn = jdbcQueryModel.findJdbcColumnForCond(fieldName, false, true);
        if (jdbcColumn == null) {
            jdbcColumn = findCalculatedColumn(fieldName);
        }
        if (jdbcColumn == null) {
            throw new DomainTransportRefusalException("Domain transport field not found: " + fieldName);
        }
        return jdbcColumn;
    }

    private String buildNullSafeEquality(String leftSql, String rightSql, FDialect dialect) {
        String productName = dialect != null ? dialect.getProductName() : "";
        if ("PostgreSQL".equalsIgnoreCase(productName)) {
            return leftSql + " IS NOT DISTINCT FROM " + rightSql;
        }
        if ("SQLite".equalsIgnoreCase(productName)) {
            return leftSql + " IS " + rightSql;
        }
        if ("MySQL".equalsIgnoreCase(productName) || dialect == FDialect.MYSQL_DIALECT
                || dialect.getClass().getSimpleName().contains("Mysql8")) {
            return leftSql + " <=> " + rightSql;
        }
        if ("SQLSERVER".equalsIgnoreCase(productName) || dialect == FDialect.SQLSERVER_DIALECT
                || dialect.getDbType() == DbType.SQLSERVER) {
            return "(" + leftSql + " = " + rightSql + " OR (" + leftSql + " IS NULL AND " + rightSql + " IS NULL))";
        }
        throw new DomainTransportRefusalException("Null-safe domain transport predicate unsupported for dialect: " + productName);
    }

    private String getDatabaseProductVersion() {
        try (Connection connection = jdbcQueryModel.getDataSource().getConnection()) {
            return connection.getMetaData().getDatabaseProductVersion();
        } catch (Exception e) {
            throw new DomainTransportRefusalException("Failed to detect database version for domain transport", e);
        }
    }

    private void validateInternalRelationName(String relationName) {
        if (relationName == null || !SAFE_INTERNAL_IDENTIFIER.matcher(relationName).matches()) {
            throw new DomainTransportRefusalException("Unsafe domain transport relation name");
        }
    }

    private record DomainTransportSqlInjection(
            List<String> cteFragments,
            List<Object> cteParams,
            List<ResultStagePlan.StructuredCte> structuredCtes) {
        private static DomainTransportSqlInjection empty() {
            return new DomainTransportSqlInjection(List.of(), List.of(), List.of());
        }

        private boolean hasCte() {
            return cteFragments != null && !cteFragments.isEmpty();
        }
    }

    private String buildGroupBy(SystemBundlesContext systemBundlesContext, DbQueryRequestDef queryRequest) {
        String groupBySql = buildAggSql(systemBundlesContext, queryRequest.getGroupBy().stream().collect(Collectors.toMap(GroupRequestDef::getField, e -> e)), queryRequest, true, false);
        return groupBySql;
    }

    private AggregationDbColumn buildAggColumn(QueryObject sqlQueryObject, DbColumn column, DbAggregation agg) {
        String declare = sqlQueryObject.getAlias() + "." + column.getAlias();
        return buildAggColumn1(sqlQueryObject, declare, column, agg);
    }

    private AggregationDbColumn buildAggColumn1(QueryObject sqlQueryObject, String declare, DbColumn column, DbAggregation agg) {

        if (agg == null) {
            agg = DbAggregation.NONE;
        }

        AggregationDbColumn aggColumn = new AggregationDbColumn(sqlQueryObject, column.getAlias(), declare, column.getType(), agg);
        aggregateSourceDeclares.put(aggColumn, declare);
        aggregateSourceColumns.put(aggColumn, column);
        FDialect dialect = jdbcQueryModel != null ? jdbcQueryModel.getDialect() : FDialect.MYSQL_DIALECT;

        switch (agg) {
            case GROUP_CONCAT:
                aggColumn.setDeclare(dialect.buildStringAggFunction(declare, ","));
                break;
            case MAX:
                aggColumn.setDeclare("MAX(" + declare + ")");
                break;
            case MIN:
                aggColumn.setDeclare("MIN(" + declare + ")");
                break;
            case PK:
                aggColumn.setDeclare("MAX(" + declare + ")");
                aggColumn.setAggregation(DbAggregation.MAX); // PK 实际使用 MAX 聚合
                break;
            case COUNT:
                aggColumn.setDeclare("COUNT(*)");
                break;
            case SUM:
                aggColumn.setDeclare("SUM(" + declare + ")");
                break;
            case AVG:
                String input = TotalDataSqlDialect.averageInput(dialect, declare, column.getType());
                aggregateSourceDeclares.put(aggColumn, input);
                aggColumn.setDeclare("AVG(" + input + ")");
                break;
            case COUNT_DISTINCT:
                aggColumn.setDeclare("COUNT(DISTINCT " + declare + ")");
                break;
            case STDDEV_POP:
                aggColumn.setDeclare(dialect.buildStatFunction("STDDEV_POP", declare));
                break;
            case STDDEV_SAMP:
                aggColumn.setDeclare(dialect.buildStatFunction("STDDEV_SAMP", declare));
                break;
            case VAR_POP:
                aggColumn.setDeclare(dialect.buildStatFunction("VAR_POP", declare));
                break;
            case VAR_SAMP:
                aggColumn.setDeclare(dialect.buildStatFunction("VAR_SAMP", declare));
                break;
            case WINDOW:
                // 窗口函数：直接透传 declare，不包装聚合、不加入 GROUP BY
                aggColumn.setDeclare(declare);
                break;
            case CUSTOM:
                String aggregationFormula = column.getAggregationFormula();
                RX.hasText(aggregationFormula, "传了groupBy为CUSTOM , 但没有定义aggregationFormula，列:" + column.getName());
                aggColumn.setDeclare(aggregationFormula);
                break;
            case NONE:
            default:
                if (column.getType() == DbColumnType.DATETIME) {
                    // 使用方言提供的日期格式化函数，支持多数据库
                    aggColumn.setDeclare(jdbcQueryModel.getDialect().buildDateFormatFunction(declare));
                }
                break;
        }

        return aggColumn;
    }

    private DbColumn windowDependencyProjection(SystemBundlesContext systemBundlesContext,
                                                DbQueryColumn reference) {
        ProjectionBinding input = groupAggregations.projection(reference);
        // A hidden input is emitted at the same stage as its visible equivalent.
        // Its expression already contains the aggregate. Only group a row input here.
        if (input.alreadyAggregated() || input.window()) return reference;
        DbAggregation aggregation = input.operation();
        if (aggregation == null
                || aggregation == DbAggregation.NONE
                || aggregation == DbAggregation.WINDOW) {
            return reference;
        }
        String tableAlias = jdbcQueryModel.getAlias(reference.getQueryObject());
        String declare = reference.getDeclare(
                systemBundlesContext.getApplicationContext(), tableAlias, jdbcQueryModel.getDialect());
        return buildAggColumn1(
                reference.getQueryObject(), declare, reference, aggregation);
    }


    private String buildAggSql(SystemBundlesContext systemBundlesContext, Map<String, GroupRequestDef> groupByMap, DbQueryRequestDef queryRequest, boolean addOrder, boolean countToSum) {
        FDialect dialect = jdbcQueryModel != null ? jdbcQueryModel.getDialect() : FDialect.MYSQL_DIALECT;
        JdbcQuery aggJdbcQuery = new JdbcQuery();
        // 使用不含 ORDER BY 的SQL作为子查询，避免生成无意义的排序语句
        boolean structuredResult = resultStageRenderResult != null && !resultStageRenderResult.cteStages().isEmpty();
        SqlQueryObject sqlQueryObject = new SqlQueryObject(structuredResult
                ? resultStageRenderResult.outerSqlWithoutOrder() : this.innerSqlWithoutOrder, "tx");
        List<DbColumn> aggColumns = new ArrayList<>();
        for (DbColumn column : jdbcQuery.getSelect().getColumns()) {
//            jdbcQueryModel.get
            AggregationDbColumn aggColumn = null;
            DbAggregation c = TotalDataAggregatePlanFactory.projectionAggregation(column);
            String qAlias = dialect.quoteIdentifier(column.getAlias());
            String colRef = jdbcQueryModel.getAlias(sqlQueryObject) + "." + qAlias;

            if (groupByMap != null) {
                GroupRequestDef def = groupByMap.get(column.getName());
                if (def != null && StringUtils.isNotEmpty(def.getAgg())) {
                    //调用者传了自定义的聚合 方式，我们使用它来处理
                    c = DbAggregation.valueOf(def.getAgg());
                }
            }
            if (c == null) {
                c = DbAggregation.NONE;
            }
            switch (c) {
                case AVG:
//                    aggJdbcQuery.getSelect().select()
                    aggColumn = new AggregationDbColumn(sqlQueryObject, column.getAlias(),
                            "avg(" + TotalDataSqlDialect.averageInput(dialect, colRef, column.getType()) + ")",
                            column.getType(), DbAggregation.AVG);
                    break;
                case SUM:
                    String declare = "";
                    // 注意: AggregationDbColumn.getSqlColumn() 返回 null，需要检查
                    if (column.getSqlColumn() != null) {
                        switch (column.getSqlColumn().getJdbcType()) {
                            case Types.DOUBLE:
                            case Types.FLOAT:
                                //需要格式化,不再格式化,会引起外部聚合时的问题,这个格式化交给前端处理好了
//                                declare = "format(sum(" + colRef + "),2)";
//                                break;
                            default:
                                declare = "sum(" + colRef + ")";
                        }
                    } else {
                        // 没有 SqlColumn 时（如 AggregationDbColumn），使用默认逻辑
                        declare = "sum(" + colRef + ")";
                    }
                    aggColumn = new AggregationDbColumn(sqlQueryObject, column.getAlias(), declare, column.getType(), DbAggregation.SUM);
                    break;
                case COUNT:
                    if (countToSum) {
                        //解决前端聚合维度或属性时的BUG
                        declare = "sum(" + colRef + ")";
                        aggColumn = new AggregationDbColumn(sqlQueryObject, column.getAlias(), declare, column.getType(), DbAggregation.SUM);
                    } else {
                        aggColumn = new AggregationDbColumn(sqlQueryObject, column.getAlias(), "count(*)", null, DbAggregation.COUNT);
                    }

                    break;
                case MAX:
                    declare = "max(" + colRef + ")";
                    aggColumn = new AggregationDbColumn(sqlQueryObject, column.getAlias(), declare, column.getType(), DbAggregation.MAX);
                    break;
                case MIN:
                    declare = "min(" + colRef + ")";
                    aggColumn = new AggregationDbColumn(sqlQueryObject, column.getAlias(), declare, column.getType(), DbAggregation.MIN);
                    break;
                case COUNT_DISTINCT:
                    if (countToSum) {
                        declare = "sum(" + colRef + ")";
                        aggColumn = new AggregationDbColumn(sqlQueryObject, column.getAlias(), declare, column.getType(), DbAggregation.SUM);
                    } else {
                        declare = "count(distinct " + colRef + ")";
                        aggColumn = new AggregationDbColumn(sqlQueryObject, column.getAlias(), declare, column.getType(), DbAggregation.COUNT_DISTINCT);
                    }
                    break;
                case STDDEV_POP:
                case STDDEV_SAMP:
                case VAR_POP:
                case VAR_SAMP:
                case WINDOW:
                    // 统计/窗口函数不可在外层再聚合，返回 null
                    declare = "null";
                    aggColumn = new AggregationDbColumn(sqlQueryObject, column.getAlias(), declare, column.getType(), DbAggregation.NONE);
                    break;
                case NONE:
                    //意思是不做聚合
                    declare = "null";
                    aggColumn = new AggregationDbColumn(sqlQueryObject, column.getAlias(), declare, column.getType(), DbAggregation.NONE);
                    break;
                default:
                    throw new UnsupportedOperationException();
            }
            aggColumns.add(aggColumn);

        }
        aggColumns.add(new AggregationDbColumn(sqlQueryObject, totalCountAlias(), "count(*)", null, DbAggregation.COUNT));
        sqlQueryObject.setColumns(aggColumns);

        aggJdbcQuery.from(sqlQueryObject);
        aggJdbcQuery.select(aggColumns);

        if (addOrder && this.jdbcQuery.getOrder() != null) {
            //group by之后，需要重新搞下排序
            for (DbQueryOrderColumnImpl orderRequestDef : jdbcQuery.getOrder().getOrders()) {

                for (DbColumn aggColumn : aggColumns) {
                    //需要检查传入的列是否在聚合查询中
                    if (StringUtils.equals(aggColumn.getAlias(), orderRequestDef.getSelectColumn().getAlias())) {
                        aggJdbcQuery.addOrder(new DbQueryOrderColumnImpl(aggColumn, orderRequestDef.getOrder(), false, false));
                        break;
                    }
                }

            }
        }

        SimpleSqlJdbcQueryVisitor v = new SimpleSqlJdbcQueryVisitor(systemBundlesContext.getApplicationContext(), jdbcQueryModel, queryRequest);
        aggJdbcQuery.accept(v);
//        this.aggSql = v.getSql();
        if (structuredResult) {
            return new ResultStagePlan.RenderResult(v.getSql(), v.getSql(),
                    resultStageRenderResult.outerValues(), resultStageRenderResult.cteStages()).assembledSql();
        }
        return v.getSql();
    }


    public String totalCountAlias() {
        return TotalDataAggregatePlan.rowCountAlias(jdbcQuery.getSelect().getColumns());
    }

    public boolean requiresPrivateCountAlias() {
        return !"total".equals(totalCountAlias());
    }

    private void buildSlice(ModelResultContext context, JdbcQueryModel jdbcQueryModel, JdbcQuery jdbcQuery, SliceRequestDef sliceDef) {
        buildSlice(context, jdbcQueryModel, jdbcQuery, jdbcQuery.getWhere(), sliceDef, 0, "AND", true);
    }

    private void buildHaving(ModelResultContext context, JdbcQueryModel jdbcQueryModel, JdbcQuery jdbcQuery, SliceRequestDef havingDef) {
        buildHaving(context, jdbcQueryModel, jdbcQuery, jdbcQuery.getHaving(), havingDef, 0, "AND", true);
    }

    private void buildSlice(ModelResultContext context, JdbcQueryModel jdbcQueryModel, JdbcQuery jdbcQuery,
                            JdbcQuery.JdbcListCond listCond, CondRequestDef sliceDef, int level) {
        buildSlice(context, jdbcQueryModel, jdbcQuery, listCond, sliceDef, level, "AND", true);
    }

    private void buildSlice(ModelResultContext context, JdbcQueryModel jdbcQueryModel, JdbcQuery jdbcQuery,
                            JdbcQuery.JdbcListCond listCond, CondRequestDef sliceDef, int level, String parentLink,
                            boolean aggregateRelationPushdownSafe) {
        // 处理 $expr 表达式条件
        if (sliceDef._isExpressionCondition()) {
            buildExpressionCondition(jdbcQueryModel, jdbcQuery, listCond, sliceDef, level, parentLink);
            return;
        }

        // 处理 $field 字段引用
        if (sliceDef._isFieldReference()) {
            buildFieldReferenceCondition(jdbcQueryModel, jdbcQuery, listCond, sliceDef, false, parentLink);
            return;
        }

        if (sliceDef._isLogicalGroup()) {
            // 这是一个逻辑组合条件（$or 或 $and）
            String groupLink = sliceDef._getGroupLink();
            List<CondRequestDef> children = sliceDef._getGroupChildren();

            // 校验：如果是OR连接，不能混合聚合字段和普通字段
            if ("OR".equalsIgnoreCase(groupLink)) {
                validateOrConditionGroup(sliceDef);
            }

            // 第一层不加连接符，全部用 AND 连接到父条件
            JdbcQuery.JdbcGroupCond gc = listCond.newGroupCond(level > 0 ? parentLink : "");
            boolean childAggregateRelationPushdownSafe =
                    aggregateRelationPushdownSafe && isConjunctiveCondition(groupLink);

            for (CondRequestDef child : children) {
                // 递归时传递当前组的连接类型
                buildSlice(context, jdbcQueryModel, jdbcQuery, gc, child, level + 1, groupLink,
                        childAggregateRelationPushdownSafe);
            }

            listCond.addCond(gc);
        } else {
            // 这是一个普通条件
            buildSingleCondition(context, jdbcQueryModel, jdbcQuery, listCond, sliceDef, level, parentLink, false,
                    aggregateRelationPushdownSafe);
        }
    }

    private void buildHaving(ModelResultContext context, JdbcQueryModel jdbcQueryModel, JdbcQuery jdbcQuery, JdbcQuery.JdbcListCond listCond,
                             CondRequestDef havingDef, int level, String parentLink,
                             boolean aggregateRelationPushdownSafe) {
        if (havingDef._isExpressionCondition()) {
            throw RX.throwAUserTip("UNSUPPORTED_HAVING_CONDITION: request.having supports field/op/value and $and/$or groups over aggregate fields; move row-level expressions to slice.");
        }

        // 处理 $field 字段引用
        if (havingDef._isFieldReference()) {
            if (!isAggregateCondition(havingDef.getField()) && !isModelMeasureCondition(havingDef.getField())) {
                throw RX.throwAUserTip("HAVING_REQUIRES_AGGREGATE_FIELD: request.having field '" + havingDef.getField()
                        + "' is not an aggregate measure. Use slice for row-level filters.");
            }
            if (!isAggregateCondition(havingDef._getReferencedField()) && !isModelMeasureCondition(havingDef._getReferencedField())) {
                throw RX.throwAUserTip("HAVING_REQUIRES_AGGREGATE_FIELD: request.having $field reference '" + havingDef._getReferencedField()
                        + "' is not an aggregate measure.");
            }
            buildFieldReferenceCondition(jdbcQueryModel, jdbcQuery, listCond, havingDef, true, parentLink);
            return;
        }

        if (havingDef._isLogicalGroup()) {
            String groupLink = havingDef._getGroupLink();
            List<CondRequestDef> children = havingDef._getGroupChildren();
            JdbcQuery.JdbcGroupCond gc = listCond.newGroupCond(level > 0 ? parentLink : "");
            boolean childAggregateRelationPushdownSafe =
                    aggregateRelationPushdownSafe && isConjunctiveCondition(groupLink);
            for (CondRequestDef child : children) {
                buildHaving(context, jdbcQueryModel, jdbcQuery, gc, child, level + 1, groupLink,
                        childAggregateRelationPushdownSafe);
            }
            listCond.addCond(gc);
            return;
        }

        boolean groupDimension = isRequestedGroupDimension(context, havingDef.getField());
        if (!isAggregateCondition(havingDef.getField()) && !isModelMeasureCondition(havingDef.getField()) && !groupDimension) {
            throw RX.throwAUserTip("HAVING_REQUIRES_GROUP_FIELD: request.having field '" + havingDef.getField()
                    + "' must be an aggregate measure or a dimension in request.groupBy.");
        }
        buildSingleCondition(context, jdbcQueryModel, jdbcQuery, listCond, havingDef, level, parentLink, true,
                groupDimension ? false : aggregateRelationPushdownSafe);
    }

    private boolean isRequestedGroupDimension(ModelResultContext context, String field) {
        if (field == null || context == null || context.getRequest() == null
                || context.getRequest().getParam() == null
                || context.getRequest().getParam().getGroupBy() == null) {
            return false;
        }
        return context.getRequest().getParam().getGroupBy().stream()
                .anyMatch(group -> field.equals(group.getField())
                        && (group.getAgg() == null || group.getAgg().isBlank()));
    }

    /**
     * 构建单个条件（非逻辑组合）
     */
    private void buildSingleCondition(JdbcQueryModel jdbcQueryModel, JdbcQuery jdbcQuery, JdbcQuery.JdbcListCond listCond, CondRequestDef sliceDef, int level, String parentLink) {
        buildSingleCondition(null, jdbcQueryModel, jdbcQuery, listCond, sliceDef, level, parentLink, false,
                isConjunctiveCondition(parentLink));
    }

    private void buildSingleCondition(ModelResultContext context, JdbcQueryModel jdbcQueryModel, JdbcQuery jdbcQuery, JdbcQuery.JdbcListCond listCond,
                                      CondRequestDef sliceDef, int level, String parentLink,
                                      boolean forceCurrentListCondForAggregate,
                                      boolean aggregateRelationPushdownSafe) {
        DbColumn jdbcColumn = conditionColumn(sliceDef.getField(), forceCurrentListCondForAggregate);

        if (jdbcColumn == null) {
            throw RX.throwAUserTip(DatasetMessages.queryColumnNotfound(sliceDef.getField(), jdbcQueryModel.findDimension(sliceDef.getField())));
        }
        validateDictionaryCaptionFilter(sliceDef.getField(), sliceDef.getOp(), jdbcColumn);

        // 判断是否为聚合条件
        boolean explicitModelMeasureHaving = forceCurrentListCondForAggregate
                && isModelMeasureColumn(jdbcColumn);
        boolean isAggregateCondition = isAggregateCondition(sliceDef.getField()) || explicitModelMeasureHaving;

        // 计算字段需要遍历其引用的列来触发 JOIN
        if (jdbcColumn.isCalculatedField()) {
            markAggregateRelationOutput(jdbcColumn);
            joinReferencedColumns(jdbcQuery, jdbcColumn);
            // 聚合条件需要添加到HAVING，否则添加到WHERE
            if (isAggregateCondition) {
                JdbcQuery.JdbcListCond target = forceCurrentListCondForAggregate ? listCond : jdbcQuery.getHaving();
                DbColumn conditionColumn = explicitModelMeasureHaving
                        ? buildModelMeasureHavingColumn(jdbcColumn, null) : jdbcColumn;
                sqlFormulaService.buildAndAddToJdbcCond(target, sliceDef.getOp(), conditionColumn, null,
                        sliceDef.getValue(), parentLink, jdbcQueryModel.getDialect());
            } else {
                DbColumn input = forceCurrentListCondForAggregate
                        ? havingGroupKey(jdbcQuery, jdbcColumn, jdbcQueryModel.getDialect()) : jdbcColumn;
                sqlFormulaService.buildAndAddToJdbcCond(listCond, sliceDef.getOp(), input, null,
                        sliceDef.getValue(), parentLink, jdbcQueryModel.getDialect());
            }
            return;
        }

        String alias = null;
        boolean hierarchyCondition = false;

        if (jdbcColumn.isDimension()) {
            DbModelParentChildDimensionImpl pp = jdbcColumn.getDecorate(DbDimensionColumn.class).getDimension().getDecorate(DbModelParentChildDimensionImpl.class);
            // 只有 hierarchy 视角的列（team$hierarchy$id）或层级操作符才使用闭包表
            // 默认视角（team$id）按普通维度处理，精确匹配
            boolean isHierarchyColumn = sliceDef.getField() != null && sliceDef.getField().contains("$hierarchy$");
            String op = sliceDef.getOp();
            HierarchyOperator hierarchyOp = hierarchyOperatorService.get(op);

            if (pp != null && (isHierarchyColumn || hierarchyOp != null)) {
                //这是一个parentChild维的层级查询，条件重写为使用closure表
                hierarchyCondition = true;
                if (hierarchyOp != null) {
                    // Membership is a predicate, not a join. Each fact can match several
                    // ancestors or another branch of an OR and must still appear only once.
                    buildHierarchyCondition(jdbcQueryModel, jdbcQuery, listCond, jdbcColumn, pp,
                            hierarchyOp, sliceDef, parentLink);
                    return;
                }

                // An explicit hierarchy view can also project the matched closure row.
                jdbcQuery.join(pp.getClosureQueryObject());
                alias = jdbcQueryModel.getAlias(pp.getClosureQueryObject());
                jdbcColumn = pp.getParentKeyJdbcColumn();
            }
        }
        if (!hierarchyCondition
                && jdbcColumn.getQueryObject() != null
                && !(jdbcQuery.getFrom().getFromObject().isRootEqual(jdbcColumn.getQueryObject()))) {
            //需要加入left join
            jdbcQuery.join(jdbcColumn.getQueryObject());
        }
        if (alias == null) {
            alias = jdbcQueryModel.getAlias(jdbcColumn.getQueryObject());
        }
        if (jdbcColumn.isProperty() && jdbcColumn.getDecorate(DbPropertyColumn.class).getProperty().isBit()) {
            //是位图列,重写为bitIn
            sliceDef.setOp(CondType.BIT_IN.getCode());
        }

        if (!forceCurrentListCondForAggregate
                && tryApplyAggregateMemberFilterRewrite(
                context, jdbcQueryModel, jdbcQuery, listCond, jdbcColumn, sliceDef, parentLink,
                aggregateRelationPushdownSafe)) {
            return;
        }

        // Retained OR and IS NULL predicates also need their RHS columns. Outer HAVING
        // filters regrouped values and must never filter individual join keys.
        markAggregateRelationOutput(jdbcColumn);
        if (!forceCurrentListCondForAggregate && !isAggregateCondition) {
            pushAggregateRelationFilterIfSafe(jdbcQueryModel, jdbcColumn, sliceDef, parentLink,
                    aggregateRelationPushdownSafe);
        }

        // 聚合条件需要添加到HAVING，否则添加到WHERE
        if (isAggregateCondition) {
            JdbcQuery.JdbcListCond target = forceCurrentListCondForAggregate ? listCond : jdbcQuery.getHaving();
            DbColumn conditionColumn = jdbcColumn;
            String conditionAlias = alias;
            if (explicitModelMeasureHaving) {
                conditionColumn = buildModelMeasureHavingColumn(jdbcColumn, alias);
                conditionAlias = null;
            }
            sqlFormulaService.buildAndAddToJdbcCond(target, sliceDef.getOp(), conditionColumn, conditionAlias,
                    sliceDef.getValue(), parentLink, jdbcQueryModel.getDialect());
        } else {
            sqlFormulaService.buildAndAddToJdbcCond(listCond, sliceDef.getOp(), jdbcColumn, alias,
                    sliceDef.getValue(), parentLink, jdbcQueryModel.getDialect());
        }
    }

    /** MySQL can resolve the projected key in HAVING even when the expression's inputs are no
     * longer available there. Keep the original expression for SELECT, GROUP BY and WHERE. */
    private DbColumn havingGroupKey(JdbcQuery query, DbColumn column, FDialect dialect) {
        if (dialect.getDbType() != DbType.MYSQL || !(column instanceof CalculatedDbColumn key)
                || groupAggregations.projection(key).stage() != ProjectionBinding.Stage.GROUP_KEY) {
            return column;
        }
        String output = key.getAlias();
        // Output ownership was checked before predicate binding. A declaration alone cannot
        // supply the alias, and repeated projections would make the name ambiguous.
        int matches = 0;
        for (DbColumn selected : query.getSelect().getColumns()) {
            if (selected == key) matches++;
        }
        if (matches != 1 || StringUtils.isEmpty(output)) {
            throw RX.throwAUserTip("HAVING_REQUIRES_GROUP_FIELD: expected one selected group key for '"
                    + key.getName() + "'.");
        }
        return new CalculatedDbColumn(key.getName(), key.getCaption(),
                SqlFragment.ofColumn(key, dialect.quoteIdentifier(output)));
    }

    /** HAVING binds aggregate outputs, including inline aliases that shadow a model column. */
    private DbColumn conditionColumn(String field, boolean having) {
        CalculatedDbColumn calculated = findCalculatedColumn(field);
        if (having && calculated != null && calculated.hasAggregate()) return calculated;
        DbColumn model = jdbcQueryModel.findJdbcColumnForCond(field, false, true);
        return model == null ? calculated : model;
    }

    /** Apply the same model aggregation to selected values and explicit HAVING predicates. @since 9.5.5 */
    private DbColumn buildModelMeasureHavingColumn(DbColumn measureColumn, String alias) {
        ProjectionBinding binding = groupAggregations.projection(measureColumn);
        String declare = measureColumn.getDeclare(null, alias, jdbcQueryModel.getDialect());
        AggregationDbColumn aggregateColumn = buildAggColumn1(
                measureColumn.getQueryObject(), declare, measureColumn, binding.operation());
        DbColumnType outputType = binding.outputType();
        return new AggregationDbColumn(
                aggregateColumn.getQueryObject(),
                aggregateColumn.getAlias(),
                aggregateColumn.getDeclare(null, alias, jdbcQueryModel.getDialect()),
                outputType,
                aggregateColumn.getAggregation()) {
            @Override
            public ObjectTransFormatter<?> getFormatter() {
                return outputType == DbColumnType.NUMBER || outputType == DbColumnType.BIGINT
                        ? ObjectTransFormatter.NUMBER_TRANSFORMATTERINSTANCE : measureColumn.getFormatter();
            }

            @Override
            public ObjectTransFormatter<?> getFormatter(boolean errorIfNull) {
                return outputType == DbColumnType.NUMBER || outputType == DbColumnType.BIGINT
                        ? getFormatter() : measureColumn.getFormatter(errorIfNull);
            }
        };
    }

    private boolean isSelfInclusiveHierarchyOperator(HierarchyOperator hierarchyOp) {
        if (hierarchyOp == null) {
            return false;
        }
        for (String name : hierarchyOp.getNameList()) {
            if ("selfAndDescendantsOf".equalsIgnoreCase(name)
                    || "self_and_descendants_of".equalsIgnoreCase(name)
                    || "selfAndAncestorsOf".equalsIgnoreCase(name)
                    || "self_and_ancestors_of".equalsIgnoreCase(name)) {
                return true;
            }
        }
        return false;
    }

    private void buildHierarchyCondition(JdbcQueryModel jdbcQueryModel, JdbcQuery jdbcQuery,
                                         JdbcQuery.JdbcListCond listCond, DbColumn jdbcColumn,
                                         DbModelParentChildDimensionImpl pp, HierarchyOperator hierarchyOp,
                                         CondRequestDef sliceDef, String parentLink) {
        boolean isAncestorDirection = hierarchyOp.isAncestorDirection();
        QueryObject closureObject = isAncestorDirection && pp.getAncestorClosureQueryObject() != null
                ? pp.getAncestorClosureQueryObject()
                : pp.getClosureQueryObject();
        RX.notNull(closureObject, "父子维度缺少 closureQueryObject，无法执行层级查询");

        DbColumn foreignKeyColumn = jdbcColumn instanceof SyntheticMemberRuntimeColumn ? jdbcColumn : pp.getForeignKeyDbColumn();
        QueryObject baseQueryObject = foreignKeyColumn == null ? jdbcQuery.getFrom().getFromObject() : foreignKeyColumn.getQueryObject();
        if (baseQueryObject != null && !(jdbcQuery.getFrom().getFromObject().isRootEqual(baseQueryObject))) {
            jdbcQuery.join(baseQueryObject);
        }
        String baseAlias = jdbcQueryModel.getAlias(baseQueryObject);
        String baseColumn = foreignKeyColumn == null
                ? baseAlias + "." + pp.getForeignKey()
                : baseAlias + "." + foreignKeyColumn.getSqlColumnName();

        DbColumn valueColumn = isAncestorDirection ? pp.getChildKeyJdbcColumn() : pp.getParentKeyJdbcColumn();
        List<Object> values = formatHierarchyValues(valueColumn, sliceDef.getOp(), sliceDef.getValue());
        if (values.isEmpty()) {
            listCond.addRawSql(parentLink, "1=0");
            return;
        }

        String closureAlias = jdbcQueryModel.getAlias(closureObject) + "_self";
        String closureValueKey = isAncestorDirection ? pp.getChildKey() : pp.getParentKey();
        String closureMatchKey = isAncestorDirection ? pp.getParentKey() : pp.getChildKey();
        String placeholders = buildPlaceholders(values.size());

        // Render the registered operator's distance rule inside the correlated subquery.
        var where = new JdbcQuery().getWhere();
        where.and(closureAlias + "." + closureMatchKey + " = " + baseColumn);
        where.andList(closureAlias + "." + closureValueKey + " in (" + placeholders + ")", values);
        hierarchyOp.buildDistanceCondition(where, closureAlias, sliceDef.getMaxDepth());
        var visitor = new SimpleSqlJdbcQueryVisitor(null, jdbcQueryModel, null);
        visitor.acceptWhere(where);
        String sql = "exists (select 1 from " + closureObject.getBody() + " " + closureAlias
                + visitor.getSql() + ")";
        List<Object> params = new ArrayList<>();
        if (isSelfInclusiveHierarchyOperator(hierarchyOp)) {
            // Strict closure tables omit the self link.
            sql = "(" + baseColumn + " in (" + placeholders + ") or " + sql + ")";
            params.addAll(values);
        }
        if (closureObject.getBodyParameters() != null) params.addAll(closureObject.getBodyParameters());
        params.addAll(visitor.getValues());
        listCond.listLink(sql, params, parentLink);
    }

    private List<Object> formatHierarchyValues(DbColumn valueColumn, String op, Object rawValue) {
        if (StringUtils.isEmpty(rawValue)) {
            return List.of();
        }
        if (rawValue instanceof List<?> rawValues) {
            List<Object> values = new ArrayList<>(rawValues.size());
            for (Object item : rawValues) {
                values.add(formatHierarchyValue(valueColumn, op, item));
            }
            return values;
        }
        return List.of(formatHierarchyValue(valueColumn, op, rawValue));
    }

    private Object formatHierarchyValue(DbColumn valueColumn, String op, Object rawValue) {
        try {
            return valueColumn.getFormatter(true).format(rawValue);
        } catch (NumberFormatException | ClassCastException e) {
            String actualType = rawValue == null ? "null" : rawValue.getClass().getSimpleName();
            throw RX.throwAUserTip(
                    DatasetMessages.validationSliceValueFormatInvalid(valueColumn.getName(), op, actualType),
                    DatasetMessages.systemException(),
                    null,
                    e);
        }
    }

    private String buildPlaceholders(int count) {
        return String.join(",", java.util.Collections.nCopies(count, "?"));
    }

    private boolean tryApplyAggregateMemberFilterRewrite(ModelResultContext context,
                                                         JdbcQueryModel jdbcQueryModel,
                                                         JdbcQuery jdbcQuery,
                                                         JdbcQuery.JdbcListCond listCond,
                                                         DbColumn jdbcColumn,
                                                         CondRequestDef sliceDef,
                                                         String parentLink,
                                                         boolean aggregateRelationPushdownSafe) {
        AggregateMemberFilterPlan plan = AggregateMemberFilterPlanner.getPlan(context, sliceDef);
        if (plan == null || !aggregateRelationPushdownSafe) {
            return false;
        }
        AggregateRelationOutputColumn aggregateRelationColumn =
                jdbcColumn == null ? null : jdbcColumn.getDecorate(AggregateRelationOutputColumn.class);
        if (aggregateRelationColumn == null) {
            return false;
        }
        AggregateRelationQueryObject queryObject =
                resolveAggregateRelationQueryObject(jdbcColumn.getQueryObject());
        if (queryObject == null) {
            return false;
        }
        queryObject.setAggregateRelationDialect(jdbcQueryModel.getDialect());
        try {
            Optional<AggregateRelationQueryObject.AggregateMemberFilterSql> memberFilter =
                    queryObject.buildAggregateRelationMemberFilter(
                            aggregateRelationColumn,
                            plan.op(),
                            plan.value(),
                            column -> buildOuterAggregateMemberFilterColumnSql(jdbcQueryModel, jdbcQuery, column));
            memberFilter.ifPresent(sql -> listCond.listLink(sql.sql(), sql.values(), parentLink));
            return memberFilter.isPresent();
        } finally {
            queryObject.clearAggregateRelationDialect();
        }
    }

    private String buildOuterAggregateMemberFilterColumnSql(JdbcQueryModel jdbcQueryModel,
                                                            JdbcQuery jdbcQuery,
                                                            DbColumn column) {
        if (column == null) {
            return null;
        }
        if (column.getQueryObject() != null
                && !(jdbcQuery.getFrom().getFromObject().isRootEqual(column.getQueryObject()))) {
            jdbcQuery.join(column.getQueryObject());
        }
        String alias = jdbcQueryModel.getAlias(column.getQueryObject());
        return column.getDeclare(null, alias, jdbcQueryModel.getDialect());
    }

    private void pushAggregateRelationFilterIfSafe(JdbcQueryModel jdbcQueryModel, DbColumn jdbcColumn,
                                                   CondRequestDef sliceDef, String parentLink,
                                                   boolean aggregateRelationPushdownSafe) {
        if (!aggregateRelationPushdownSafe || sliceDef == null || jdbcColumn == null) {
            recordAggregateRelationRetainedFilter(jdbcQueryModel, jdbcColumn, sliceDef, aggregateRelationPushdownSafe);
            return;
        }
        if (jdbcColumn instanceof AggregateRelationOutputColumn aggregateRelationColumn) {
            if (isNullCheckCondition(sliceDef.getOp(), sliceDef.getValue())) {
                recordAggregateRelationRetained(aggregateRelationColumn, sliceDef.getField(), sliceDef.getOp(),
                        AggregateRelationQueryObject.REASON_NULL_CHECK_OUTER_ONLY);
                return;
            }
            AggregateRelationQueryObject queryObject =
                    resolveAggregateRelationQueryObject(jdbcColumn.getQueryObject());
            if (queryObject != null) {
                queryObject.setAggregateRelationDialect(jdbcQueryModel.getDialect());
                try {
                    queryObject.pushAggregateRelationCondition(aggregateRelationColumn, sliceDef.getOp(), sliceDef.getValue());
                } finally {
                    queryObject.clearAggregateRelationDialect();
                }
            }
            return;
        }
        pushAggregateRelationJoinKeyFilters(jdbcQueryModel, sliceDef.getField(), sliceDef.getOp(), sliceDef.getValue());
    }

    private void pushAggregateRelationJoinKeyFilters(JdbcQueryModel jdbcQueryModel, String fieldName, String op, Object value) {
        if (fieldName == null || fieldName.isBlank()) {
            return;
        }
        for (AggregateRelationQueryObject queryObject : collectAggregateRelationQueryObjects(jdbcQueryModel)) {
            queryObject.setAggregateRelationDialect(jdbcQueryModel.getDialect());
            try {
                queryObject.pushAggregateRelationJoinKeyCondition(fieldName, op, value);
            } finally {
                queryObject.clearAggregateRelationDialect();
            }
        }
    }

    private void recordAggregateRelationRetainedFilter(JdbcQueryModel jdbcQueryModel, DbColumn jdbcColumn,
                                                       CondRequestDef sliceDef,
                                                       boolean aggregateRelationPushdownSafe) {
        if (sliceDef == null || jdbcColumn == null || aggregateRelationPushdownSafe) {
            return;
        }
        if (jdbcColumn instanceof AggregateRelationOutputColumn aggregateRelationColumn) {
            recordAggregateRelationRetained(aggregateRelationColumn, sliceDef.getField(), sliceDef.getOp(),
                    AggregateRelationQueryObject.REASON_OR_CONDITION_OUTER_ONLY);
            return;
        }
        if (sliceDef.getField() == null || sliceDef.getField().isBlank()) {
            return;
        }
        for (AggregateRelationQueryObject queryObject : collectAggregateRelationQueryObjects(jdbcQueryModel)) {
            queryObject.recordAggregateRelationRetainedCondition(sliceDef.getField(), sliceDef.getOp(),
                    AggregateRelationQueryObject.REASON_OR_CONDITION_OUTER_ONLY);
        }
    }

    private void recordAggregateRelationRetained(AggregateRelationOutputColumn column, String fieldName,
                                                 String op, String reasonCode) {
        QueryObject queryObject = column == null ? null : ((DbColumn) column).getQueryObject();
        AggregateRelationQueryObject aggregateRelationQueryObject = resolveAggregateRelationQueryObject(queryObject);
        if (aggregateRelationQueryObject != null) {
            aggregateRelationQueryObject.recordAggregateRelationRetainedCondition(fieldName, op, reasonCode);
        }
    }

    private boolean isConjunctiveCondition(String parentLink) {
        return parentLink == null || parentLink.isBlank() || "AND".equalsIgnoreCase(parentLink);
    }

    private boolean isNullCheckCondition(String op, Object value) {
        if (op == null || op.isBlank()) {
            return false;
        }
        String normalizedOp = op.trim().toLowerCase();
        return "is null".equals(normalizedOp)
                || "isnull".equals(normalizedOp)
                || "is not null".equals(normalizedOp)
                || "isnotnull".equals(normalizedOp)
                || value == null && ("=".equals(normalizedOp)
                || "<>".equals(normalizedOp)
                || "!=".equals(normalizedOp));
    }

    private void rejectAggregateConditionInSlice(CondRequestDef sliceDef) {
        if (sliceDef == null) {
            return;
        }
        if (sliceDef._isLogicalGroup()) {
            List<CondRequestDef> children = sliceDef._getGroupChildren();
            if (children != null) {
                for (CondRequestDef child : children) {
                    rejectAggregateConditionInSlice(child);
                }
            }
            return;
        }
        String field = sliceDef.getField();
        if (sliceDef._isFieldReference() && isAggregateCondition(sliceDef._getReferencedField())) {
            field = sliceDef._getReferencedField();
        }
        if (field != null && isAggregateCondition(field)) {
            throw RX.throwAUserTip("AGGREGATE_MEASURE_IN_SLICE: field '" + field
                    + "' is an aggregate measure. Move this condition from slice to request.having, for example having: [{field:'"
                    + field + "', op:'" + sliceDef.getOp() + "', value:" + sliceDef.getValue() + "}].");
        }
    }

    private enum SliceConditionPhase {
        ROW,
        AGGREGATE
    }

    private enum PostAggregateSlicePhase {
        INNER,
        POST
    }

    private void splitPostAggregateSlice(
            List<SliceRequestDef> sliceItems,
            Set<String> postAggregateNames,
            List<SliceRequestDef> inner,
            List<SliceRequestDef> post) {
        if (sliceItems == null || sliceItems.isEmpty()) {
            return;
        }
        for (SliceRequestDef item : sliceItems) {
            PostAggregateSlicePhase phase = classifyPostAggregateSlicePhase(item, postAggregateNames);
            if (phase == PostAggregateSlicePhase.POST) {
                post.add(item);
            } else {
                inner.add(item);
            }
        }
    }

    private PostAggregateSlicePhase classifyPostAggregateSlicePhase(
            CondRequestDef sliceDef,
            Set<String> postAggregateNames) {
        if (sliceDef == null || postAggregateNames == null || postAggregateNames.isEmpty()) {
            return PostAggregateSlicePhase.INNER;
        }
        if (!sliceDef._isLogicalGroup()) {
            return postAggregateNames.contains(sliceDef.getField())
                    ? PostAggregateSlicePhase.POST
                    : PostAggregateSlicePhase.INNER;
        }
        List<CondRequestDef> children = sliceDef._getGroupChildren();
        if (children == null || children.isEmpty()) {
            return PostAggregateSlicePhase.INNER;
        }
        PostAggregateSlicePhase phase = null;
        for (CondRequestDef child : children) {
            PostAggregateSlicePhase childPhase = classifyPostAggregateSlicePhase(child, postAggregateNames);
            if (phase == null) {
                phase = childPhase;
                continue;
            }
            if (phase != childPhase) {
                throw RX.throwAUserTip("MIXED_INNER_AND_POST_AGGREGATE_SLICE: a single logical slice group cannot mix base/aggregate fields and postAggregateCalculations aliases because it cannot be safely split across query stages.");
            }
        }
        return phase == null ? PostAggregateSlicePhase.INNER : phase;
    }

    private SliceConditionPhase classifySliceConditionPhase(CondRequestDef sliceDef) {
        if (sliceDef == null) {
            return SliceConditionPhase.ROW;
        }
        if (sliceDef._isExpressionCondition()) {
            return SliceConditionPhase.ROW;
        }
        if (sliceDef._isFieldReference()) {
            boolean leftAggregate = isAggregateCondition(sliceDef.getField());
            boolean rightAggregate = isAggregateCondition(sliceDef._getReferencedField());
            if (leftAggregate != rightAggregate) {
                throw RX.throwAUserTip("MIXED_ROW_AND_AGGREGATE_SLICE: cannot compare a row field and an "
                        + "aggregate alias in slice. Use having for comparisons between aggregate measures.");
            }
            return leftAggregate ? SliceConditionPhase.AGGREGATE : SliceConditionPhase.ROW;
        }
        if (!sliceDef._isLogicalGroup()) {
            String field = sliceDef.getField();
            return field != null && isAggregateCondition(field)
                    ? SliceConditionPhase.AGGREGATE
                    : SliceConditionPhase.ROW;
        }

        List<CondRequestDef> children = sliceDef._getGroupChildren();
        if (children == null || children.isEmpty()) {
            return SliceConditionPhase.ROW;
        }

        SliceConditionPhase phase = null;
        for (CondRequestDef child : children) {
            SliceConditionPhase childPhase = classifySliceConditionPhase(child);
            if (phase == null) {
                phase = childPhase;
                continue;
            }
            if (phase != childPhase) {
                List<String> aggregateFields = new ArrayList<>();
                List<String> normalFields = new ArrayList<>();
                collectFieldsByType(sliceDef, aggregateFields, normalFields);
                throw RX.throwAUserTip("MIXED_ROW_AND_AGGREGATE_SLICE: a single logical slice group cannot mix row-level fields ("
                        + String.join(", ", normalFields) + ") and aggregate measures ("
                        + String.join(", ", aggregateFields)
                        + ") because it cannot be safely split between WHERE and HAVING. Keep row-level filters in slice and aggregate filters in having or separate top-level slice entries.");
            }
        }
        return phase == null ? SliceConditionPhase.ROW : phase;
    }

    /**
     * 构建 $expr 表达式条件
     * <p>
     * 使用 {@link SliceExpressionProcessor} 将表达式编译为 SQL 条件。
     * </p>
     *
     * @param jdbcQueryModel 查询模型
     * @param jdbcQuery      JDBC 查询对象
     * @param listCond       条件列表
     * @param sliceDef       条件定义
     * @param level          嵌套层级
     * @param parentLink     父级连接类型（AND/OR）
     * @since 8.3.0
     */
    private void buildExpressionCondition(JdbcQueryModel jdbcQueryModel, JdbcQuery jdbcQuery,
                                          JdbcQuery.JdbcListCond listCond, CondRequestDef sliceDef,
                                          int level, String parentLink) {
        String expression = sliceDef.getExpr();

        // 使用表达式处理器
        SliceExpressionProcessor processor = new SliceExpressionProcessor(
                jdbcQueryModel,
                jdbcQueryModel.getDialect(),
                null  // ApplicationContext 可选
        );

        var fragment = processor.processFragment(expression);
        for (DbQueryColumn ref : fragment.getReferencedColumns()) {
            markAggregateRelationOutput(ref);
            if (ref.getQueryObject() != null && !jdbcQuery.getFrom().getFromObject().isRootEqual(ref.getQueryObject())) {
                jdbcQuery.join(ref.getQueryObject());
            }
        }
        String sql = fragment.getSql();

        // 添加到条件列表（使用 parentLink 与其他条件保持一致）
        listCond.addRawSql(parentLink, sql);

        if (log.isDebugEnabled()) {
            log.debug("Added $expr condition: {} -> SQL: {}", expression, sql);
        }
    }

    /**
     * 构建 $field 字段引用条件
     * <p>
     * 将 value 中的字段引用转换为字段间比较条件。
     * </p>
     *
     * @param jdbcQueryModel 查询模型
     * @param jdbcQuery      JDBC 查询对象
     * @param listCond       条件列表
     * @param sliceDef       条件定义
     * @param having         使用分组后的度量表达式
     * @param parentLink     父级连接类型（AND/OR）
     * @since 8.3.0
     */
    private void buildFieldReferenceCondition(JdbcQueryModel jdbcQueryModel, JdbcQuery jdbcQuery,
                                               JdbcQuery.JdbcListCond listCond, CondRequestDef sliceDef,
                                               boolean having, String parentLink) {
        String leftFieldName = sliceDef.getField();
        String rightFieldName = sliceDef._getReferencedField();
        String op = sliceDef.getOp();

        // 解析左侧字段
        DbColumn leftColumn = conditionColumn(leftFieldName, having);
        if (leftColumn == null) {
            throw RX.throwAUserTip(DatasetMessages.queryColumnNotfound(leftFieldName, jdbcQueryModel.findDimension(leftFieldName)));
        }

        // 解析右侧字段
        DbColumn rightColumn = conditionColumn(rightFieldName, having);
        if (rightColumn == null) {
            throw RX.throwAUserTip(DatasetMessages.queryColumnNotfound(rightFieldName, jdbcQueryModel.findDimension(rightFieldName)));
        }

        markAggregateRelationOutput(leftColumn);
        markAggregateRelationOutput(rightColumn);
        // 确保需要的表已 JOIN
        if (leftColumn.isCalculatedField()) {
            joinReferencedColumns(jdbcQuery, leftColumn);
        } else if (leftColumn.getQueryObject() != null && !jdbcQuery.getFrom().getFromObject().isRootEqual(leftColumn.getQueryObject())) {
            jdbcQuery.join(leftColumn.getQueryObject());
        }
        if (rightColumn.isCalculatedField()) {
            joinReferencedColumns(jdbcQuery, rightColumn);
        } else if (rightColumn.getQueryObject() != null && !jdbcQuery.getFrom().getFromObject().isRootEqual(rightColumn.getQueryObject())) {
            jdbcQuery.join(rightColumn.getQueryObject());
        }

        // 获取别名
        String leftAlias = jdbcQueryModel.getAlias(leftColumn.getQueryObject());
        String rightAlias = jdbcQueryModel.getAlias(rightColumn.getQueryObject());

        // 构建 SQL 表达式
        String leftSql = having && isModelMeasureColumn(leftColumn)
                ? buildModelMeasureHavingColumn(leftColumn, leftAlias).getDeclare(null, leftAlias, jdbcQueryModel.getDialect())
                : buildColumnSql(leftColumn, leftAlias);
        String rightSql = having && isModelMeasureColumn(rightColumn)
                ? buildModelMeasureHavingColumn(rightColumn, rightAlias).getDeclare(null, rightAlias, jdbcQueryModel.getDialect())
                : buildColumnSql(rightColumn, rightAlias);
        String normalizedOp = normalizeOperator(op);

        String sql = leftSql + " " + normalizedOp + " " + rightSql;

        // 添加到条件列表（使用 parentLink 与其他条件保持一致）
        listCond.addRawSql(parentLink, sql);

        if (log.isDebugEnabled()) {
            log.debug("Added $field condition: {} {} ${} -> SQL: {}",
                    leftFieldName, op, rightFieldName, sql);
        }
    }

    /**
     * 为计算字段引用的所有列触发 JOIN
     * <p>
     * 计算字段（如 count(student$caption)）本身没有 queryObject，
     * 但其引用的列（如 student$caption）可能需要 JOIN。
     * </p>
     *
     * @param jdbcQuery JDBC 查询对象
     * @param jdbcColumn 计算字段列
     */
    private void joinReferencedColumns(JdbcQuery jdbcQuery, DbColumn jdbcColumn) {
        if (jdbcColumn instanceof com.foggyframework.dataset.model.spi.support.CalculatedDbColumn calcColumn) {
            java.util.Set<com.foggyframework.dataset.model.spi.DbQueryColumn> refs = calcColumn.getReferencedColumns();
            if (refs != null) {
                for (com.foggyframework.dataset.model.spi.DbQueryColumn ref : refs) {
                    QueryObject refQueryObject = ref.getQueryObject();
                    if (refQueryObject != null && !jdbcQuery.getFrom().getFromObject().isRootEqual(refQueryObject)) {
                        jdbcQuery.join(refQueryObject);
                    }
                }
            }
        }
    }

    /**
     * 构建列的 SQL 表达式
     */
    private String buildColumnSql(DbColumn column, String alias) {
        if (column.isCalculatedField()) {
            // 计算字段直接返回其 declare
            return column.getDeclare();
        }

        // 普通列带别名
        String columnName = column.getSqlColumn() != null ? column.getSqlColumn().getName() : column.getAlias();
        if (alias != null && !alias.isEmpty()) {
            return alias + "." + columnName;
        }
        return columnName;
    }

    /**
     * 规范化操作符
     */
    private String normalizeOperator(String op) {
        if (op == null) {
            return "=";
        }
        switch (op.toLowerCase()) {
            case "eq":
                return "=";
            case "ne":
            case "<>":
                return "!=";
            case "gt":
                return ">";
            case "gte":
                return ">=";
            case "lt":
                return "<";
            case "lte":
                return "<=";
            default:
                return op;
        }
    }

    /**
     * 判断指定字段是否为聚合条件
     * <p>
     * 聚合条件指的是对聚合字段（如SUM、AVG等）的过滤，这类条件应该放在HAVING子句中。
     * 判断依据：检查字段名是否在 parsedInlineExpressions 的聚合列映射中，或对应计算字段公式是否包含聚合函数。
     * </p>
     *
     * @param fieldName 字段名
     * @return true 如果是聚合条件，需要放入HAVING；false 如果是普通条件，放入WHERE
     */
    private boolean isAggregateCondition(String fieldName) {
        // Deliberately excludes plain QueryModel measures. A measure in slice is still
        // a row-level predicate; only explicit having uses isModelMeasureCondition().
        if (parsedInlineExpressions != null
                && parsedInlineExpressions.getColumnAggregations() != null
                && parsedInlineExpressions.getColumnAggregations().containsKey(fieldName)) {
            return true;
        }
        CalculatedDbColumn calculatedColumn = findCalculatedColumn(fieldName);
        return calculatedColumn != null && calculatedColumn.hasAggregate();
    }

    /**
     * Model measures are aggregate values only when explicitly supplied in request.having.
     * A measure referenced from request.slice remains a row-level predicate by design.
     */
    private boolean isModelMeasureCondition(String fieldName) {
        if (fieldName == null) {
            return false;
        }
        return isModelMeasureColumn(conditionColumn(fieldName, true));
    }

    private boolean isModelMeasureColumn(DbColumn column) {
        return column != null && groupAggregations.projection(column).modelMeasureCondition();
    }


    /**
     * 校验 OR 连接的条件组
     * <p>
     * OR 连接的条件组中不能同时包含聚合字段和普通字段，因为：
     * <ul>
     *   <li>聚合字段的条件必须放在 HAVING 子句</li>
     *   <li>普通字段的条件必须放在 WHERE 子句</li>
     *   <li>WHERE 和 HAVING 子句不能用 OR 连接</li>
     * </ul>
     * 例如：{@code (customer_type='VIP' OR totalAmount>1000)} 在 SQL 中无法表达，
     * 因为无法写成 {@code WHERE customer_type='VIP' OR HAVING SUM(amount)>1000}
     * </p>
     *
     * @param condGroup OR 连接的条件组
     * @throws IllegalArgumentException 如果检测到混合使用聚合字段和普通字段
     */
    private void validateOrConditionGroup(CondRequestDef condGroup) {
        List<CondRequestDef> children = condGroup._getGroupChildren();
        if (children == null || children.isEmpty()) {
            return;
        }

        List<String> aggregateFields = new ArrayList<>();
        List<String> normalFields = new ArrayList<>();

        // 递归收集所有叶子字段
        collectFieldsByType(condGroup, aggregateFields, normalFields);

        // 如果同时存在聚合字段和普通字段，抛出错误
        if (!aggregateFields.isEmpty() && !normalFields.isEmpty()) {
            String link = condGroup._getGroupLink();
            throw RX.throwAUserTip(DatasetMessages.queryMixedConditionNotAllowed(
                    link,
                    String.join(", ", aggregateFields),
                    String.join(", ", normalFields)
            ));
        }
    }

    /**
     * 递归收集条件组中的字段，按类型分类
     *
     * @param cond            条件定义（可能是组合条件或叶子条件）
     * @param aggregateFields 聚合字段列表（输出参数）
     * @param normalFields    普通字段列表（输出参数）
     */
    private void collectFieldsByType(CondRequestDef cond, List<String> aggregateFields, List<String> normalFields) {
        if (cond._isLogicalGroup()) {
            // 递归处理子条件
            for (CondRequestDef child : cond._getGroupChildren()) {
                collectFieldsByType(child, aggregateFields, normalFields);
            }
        } else {
            // 叶子条件，检查字段类型
            String fieldName = cond.getField();
            if (fieldName != null && !fieldName.isEmpty()) {
                if (isAggregateCondition(fieldName)) {
                    aggregateFields.add(fieldName);
                } else {
                    normalFields.add(fieldName);
                }
            }
        }
    }

    /**
     * 预处理 columns 中的内联表达式
     * <p>
     * 检测 columns 中的内联表达式（如 "YEAR(orderdate) AS orderYear"），
     * 将其转换为 calculatedFields 定义，并将 columns 中的项替换为别名。
     * </p>
     * <p>
     * 如果 context 中已有预处理结果（parsedInlineExpressions），则跳过重复解析。
     * </p>
     *
     * @param queryRequest 查询请求
     * @param context      查询生命周期上下文（可选）
     */
    private void preprocessInlineExpressions(DbQueryRequestDef queryRequest, ModelResultContext context) {
        // 检查是否已在 InlineExpressionPreprocessStep 中预处理
        ModelResultContext.ParsedInlineExpressions parsed =
                context != null ? context.getParsedInlineExpressions() : null;

        if (parsed != null && parsed.isProcessed()) {
            // 已预处理，直接使用结果并保存到成员变量
            this.parsedInlineExpressions = parsed;
            if (log.isDebugEnabled()) {
                log.debug("Using preprocessed inline expressions from context, skipping redundant parsing");
            }
            // columns 和 calculatedFields 已经在 InlineExpressionPreprocessStep 中更新到 queryRequest
            return;
        }

        // 未预处理，执行原有逻辑

        // 注入 QM 预定义的 calculatedFields（与 InlineExpressionPreprocessStep 相同逻辑）
        injectPredefinedCalculatedFields(queryRequest, context);

        List<String> columns = queryRequest.getColumns();
        if (columns == null || columns.isEmpty()) {
            return;
        }

        // 确保 calculatedFields 列表存在
        List<CalculatedFieldDef> calculatedFields = queryRequest.getCalculatedFields();
        if (calculatedFields == null) {
            calculatedFields = new ArrayList<>();
            queryRequest.setCalculatedFields(calculatedFields);
        }

        // 用于生成自动别名的计数器
        int autoAliasCounter = 1;

        // 遍历 columns，检测内联表达式
        List<String> newColumns = new ArrayList<>(columns.size());
        for (String columnDef : columns) {
            InlineExpressionParser.InlineExpression inlineExp = InlineExpressionParser.parse(columnDef);

            if (inlineExp != null) {
                // 这是一个内联表达式
                String alias = inlineExp.getAlias();
                if (alias == null) {
                    // 自动生成别名
                    alias = "expr_" + autoAliasCounter++;
                }

                // 创建 CalculatedFieldDef
                CalculatedFieldDef calcFieldDef = new CalculatedFieldDef();
                calcFieldDef.setName(alias);
                calcFieldDef.setExpression(inlineExp.getExpression());
                calculatedFields.add(calcFieldDef);

                if (log.isDebugEnabled()) {
                    log.debug("Converted inline expression '{}' to calculated field: name='{}', expression='{}'",
                            columnDef, alias, inlineExp.getExpression());
                }

                // 将 columns 中的项替换为别名
                newColumns.add(alias);
            } else {
                // 保持原样
                newColumns.add(columnDef);
            }
        }

        // 更新 columns
        queryRequest.setColumns(newColumns);

        if (log.isDebugEnabled() && !calculatedFields.isEmpty()) {
            log.debug("After preprocessing: {} calculated fields", calculatedFields.size());
        }
    }

    /**
     * 注入 QM 预定义的 calculatedFields
     * <p>
     * 仅注入查询 columns 中引用到且未被 DSL 覆盖的预定义字段。
     * 当直接调用 analysisQueryRequest（跳过 Step 流水线）时由此方法注入。
     * </p>
     */
    private void injectPredefinedCalculatedFields(DbQueryRequestDef queryRequest, ModelResultContext context) {
        PredefinedCalculatedFieldInjector.inject(queryRequest, jdbcQueryModel, context, log);
    }

    /**
     * 处理动态计算字段
     * <p>
     * 编译 calculatedFields 中的表达式，生成 CalculatedJdbcColumn 对象。
     * 结果同时存储在 engine 实例和 ModelResultContext 中。
     * </p>
     *
     * @param systemBundlesContext 系统上下文
     * @param queryRequest         查询请求
     * @param context              查询生命周期上下文（可选）
     */
    private void processCalculatedFields(SystemBundlesContext systemBundlesContext, DbQueryRequestDef queryRequest, ModelResultContext context) {
        if (queryRequest.getCalculatedFields() == null || queryRequest.getCalculatedFields().isEmpty()) {
            this.calculatedColumns = new ArrayList<>();
            if (context != null) {
                context.setCalculatedColumns(this.calculatedColumns);
            }
            return;
        }

        // 使用 QueryModel 提供的计算字段处理器
        ApplicationContext appCtx = systemBundlesContext.getApplicationContext();
        CalculatedFieldProcessor processor = jdbcQueryModel.getCalculatedFieldProcessor();

        if (processor == null) {
            log.warn("QueryModel does not support calculated fields: {}", jdbcQueryModel.getName());
            this.calculatedColumns = new ArrayList<>();
            if (context != null) {
                context.setCalculatedColumns(this.calculatedColumns);
            }
            return;
        }

        if (processor instanceof SqlCalculatedFieldProcessor sqlProcessor) {
            sqlProcessor.setCalculateQueryContext(buildCalculateQueryContext(queryRequest, context));
            sqlProcessor.setGroupAggregations(groupAggregations);
            sqlProcessor.setGroupedQuery(queryRequest.hasGroupBy());
        }

        // 处理所有计算字段
        this.calculatedColumns = processor.processCalculatedFields(
                queryRequest.getCalculatedFields(),
                appCtx
        );

        // 获取 SQL 表达式上下文（用于后续列解析）
        if (processor instanceof SqlCalculatedFieldProcessor) {
            this.sqlExpContext = ((SqlCalculatedFieldProcessor) processor).getContext();
        }

        // 将结果存入 ModelResultContext
        if (context != null) {
            context.setCalculatedColumns(this.calculatedColumns);
        }

        if (log.isDebugEnabled()) {
            log.debug("Processed {} calculated fields", calculatedColumns.size());
            for (CalculatedDbColumn column : calculatedColumns) {
                log.debug("  {} = {}", column.getName(), column.getDeclare());
            }
        }
    }

    private CalculateQueryContext buildCalculateQueryContext(DbQueryRequestDef queryRequest, ModelResultContext context) {
        List<String> groupByFields = queryRequest.getGroupBy() == null
                ? List.of()
                : queryRequest.getGroupBy().stream()
                .map(GroupRequestDef::getField)
                .filter(StringUtils::isNotEmpty)
                .collect(Collectors.toList());

        Set<String> systemSliceFields = new LinkedHashSet<>();
        if (context != null && context.getSystemSlice() != null) {
            for (SliceRequestDef slice : context.getSystemSlice()) {
                collectSliceFields(slice, systemSliceFields);
            }
        }

        return new CalculateQueryContext(
                groupByFields,
                queryRequest.getColumns() == null ? List.of() : queryRequest.getColumns(),
                queryRequest.getExColumns(),
                systemSliceFields,
                supportsGroupedAggregateWindow(),
                isTimeWindowPostCalculatedFields(context)
        );
    }

    private void collectSliceFields(CondRequestDef cond, Set<String> fields) {
        if (cond == null) {
            return;
        }
        if (StringUtils.isNotEmpty(cond.getField())) {
            fields.add(cond.getField());
        }
        if (cond._isFieldReference()) fields.add(cond._getReferencedField());
        if (cond.getOr() != null) {
            for (CondRequestDef item : cond.getOr()) {
                collectSliceFields(item, fields);
            }
        }
        if (cond.getAnd() != null) {
            for (CondRequestDef item : cond.getAnd()) {
                collectSliceFields(item, fields);
            }
        }
    }

    private boolean supportsGroupedAggregateWindow() {
        FDialect dialect = jdbcQueryModel != null ? jdbcQueryModel.getDialect() : null;
        return CalculateDialectCapabilities.supportsGroupedAggregateWindow(
                dialect,
                jdbcQueryModel != null ? jdbcQueryModel.getDataSource() : null
        );
    }

    private boolean isTimeWindowPostCalculatedFields(ModelResultContext context) {
        if (context == null || context.getExtData() == null) {
            return false;
        }
        return Boolean.TRUE.equals(context.getExtData().get("timeWindowPostCalculatedFields"));
    }

    /**
     * 根据名称查找计算字段
     *
     * @param columnName 列名
     * @return 计算字段列，如果不存在返回 null
     */
    private CalculatedDbColumn findCalculatedColumn(String columnName) {
        if (calculatedColumns == null || calculatedColumns.isEmpty()) {
            return null;
        }
        for (CalculatedDbColumn column : calculatedColumns) {
            if (StringUtils.equals(column.getName(), columnName)) {
                return column;
            }
        }
        return null;
    }

    /**
     * 获取处理后的计算字段列表
     *
     * @return 计算字段列列表
     */
    public List<CalculatedDbColumn> getCalculatedColumns() {
        return calculatedColumns;
    }

    /** Resolve every order against one request-local projection binding and precedence policy. */
    private void planOrderBy(JdbcQuery query, DbQueryRequestDef request, List<ProjectionBinding> projections) {
        OrderByPlanner.Mode mode = request.hasGroupBy() ? OrderByPlanner.Mode.GROUPED
                : query.getSelect().isDistinct() ? OrderByPlanner.Mode.DISTINCT : OrderByPlanner.Mode.DETAIL;
        OrderByFieldBindings bindings = OrderByFieldBindings.forSelect(projections, query.getSelect().getColumns());
        OrderByPlanner planner = new OrderByPlanner(mode, bindings);
        List<DbQueryOrderColumnImpl> inherited = query.getOrder() == null
                ? List.of() : new ArrayList<>(query.getOrder().getOrders());
        // Preserve trusted access-script precedence over request and model orders.
        for (DbQueryOrderColumnImpl order : inherited) {
            rejectDictionaryCaptionOrder(order.getSelectColumn().getName(), order.getSelectColumn());
            planner.optional(order);
            if (mode == OrderByPlanner.Mode.DETAIL) {
                joinOrderDependencies(query, order.getSelectColumn());
            }
        }
        Set<String> deferredNames = postAggregateNames(request);
        if (request.getOrderBy() != null) {
            for (OrderRequestDef order : request.getOrderBy()) {
                validate(order.getDir());
                if (deferredNames.contains(order.getField())) {
                    // Keep final-stage outputs in the same ordered sequence as bound base projections.
                    String name = order.getField();
                    DbColumn output = new AggregationDbColumn(null, name, jdbcQueryModel.getDialect().quoteIdentifier(name),
                            DbColumnType.NUMBER, DbAggregation.WINDOW);
                    planner.explicit(name, output, order.getDir(), order.isNullLast(), order.isNullFirst(), true);
                    continue;
                }
                DbColumn source = findCalculatedColumn(order.getField());
                if (source == null) {
                    source = bindings.source(order.getField());
                }
                if (source == null) {
                    source = jdbcQueryModel.findJdbcColumnForSelectByName(order.getField(), false);
                }
                if (source == null && mode == OrderByPlanner.Mode.DETAIL) {
                    // Retain condition-only names supported by existing detail queries.
                    source = jdbcQueryModel.findJdbcColumnForCond(order.getField(), true);
                }
                rejectDictionaryCaptionOrder(order.getField(), source);
                boolean resultStage = source instanceof CalculatedDbColumn calculated
                        && calculated.isResultStage();
                planner.explicit(order.getField(), source, order.getDir(),
                        order.isNullLast(), order.isNullFirst(), resultStage);
                if (mode == OrderByPlanner.Mode.DETAIL) {
                    joinOrderDependencies(query, source);
                }
            }
        }
        if (jdbcQueryModel.getOrders() != null
                && (mode == OrderByPlanner.Mode.GROUPED || !hasAggregateSelect(query))) {
            for (DbQueryOrderColumnImpl order : jdbcQueryModel.getOrders()) {
                DbColumn source = order.getSelectColumn();
                // Preserve the old default-order JOIN even if the order is omitted
                // or deduplicated. Removing an INNER JOIN could change the row set.
                if (mode != OrderByPlanner.Mode.GROUPED && !query.containSelect(source)) {
                    joinOrderDependencies(query, source);
                }
                if (mode != OrderByPlanner.Mode.GROUPED || bindings.projection(source) != null) {
                    rejectDictionaryCaptionOrder(source.getName(), source);
                }
                planner.optional(order);
            }
        }
        query.setOrder(null);
        for (DbQueryOrderColumnImpl order : planner.orders()) {
            query.addOrder(order);
        }
    }

    private void joinOrderDependencies(JdbcQuery query, DbColumn column) {
        if (column.isCalculatedField()) {
            joinReferencedColumns(query, column);
        } else {
            query.join(column.getQueryObject());
        }
    }

    private void captureOutputValueFormatters(List<DbColumn> selectColumns) {
        outputValueFormatters = new java.util.LinkedHashMap<>();
        if (selectColumns == null) {
            return;
        }
        for (DbColumn column : selectColumns) {
            DbQueryColumn queryColumn = column == null ? null : column.getDecorate(DbQueryColumn.class);
            if (queryColumn == null || queryColumn.getValueFormatter() == null) {
                continue;
            }
            String name = queryColumn.getName();
            if (StringUtils.isNotEmpty(name)) {
                outputValueFormatters.put(name, queryColumn.getValueFormatter());
            }
            String alias = queryColumn.getAlias();
            if (StringUtils.isNotEmpty(alias)) {
                outputValueFormatters.put(alias, queryColumn.getValueFormatter());
            }
        }
    }

    private void rejectDictionaryCaptionOrder(String fieldName, DbColumn column) {
        if (column != null && column.getDecorate(DictionaryCaptionDbColumn.class) != null) {
            throw RX.throwAUserTip("DICT_CAPTION_ORDER_UNSUPPORTED: 字典标题字段不支持排序: "
                    + fieldName + "；请按原始字典值字段排序，或将该字段建模为维度");
        }
    }

    private void validateDictionaryCaptionFilter(String fieldName, String operator, DbColumn column) {
        if (column == null || column.getDecorate(DictionaryCaptionDbColumn.class) == null) {
            return;
        }
        String normalizedOperator = operator == null
                ? ""
                : operator.trim().toLowerCase(java.util.Locale.ROOT);
        if (!DICTIONARY_CAPTION_FILTER_OPERATORS.contains(normalizedOperator)) {
            throw RX.throwAUserTip("DICT_CAPTION_FILTER_UNSUPPORTED: 字典标题字段不支持操作符 "
                    + operator + ": " + fieldName
                    + "；仅支持等值、非等值、集合及空值判断");
        }
    }
}
