package com.foggyframework.dataset.model.semantic.service.impl;

import com.foggyframework.core.ex.RX;
import com.foggyframework.core.utils.JsonUtils;
import com.foggyframework.core.utils.StringUtils;
import com.foggyframework.dataset.client.domain.PagingRequest;
import com.foggyframework.dataset.model.PagingResultImpl;
import com.foggyframework.dataset.model.config.DatasetProperties;
import com.foggyframework.dataset.model.def.query.request.CalculatedFieldDef;
import com.foggyframework.dataset.model.def.query.request.CondRequestDef;
import com.foggyframework.dataset.model.def.query.request.DbQueryRequestDef;
import com.foggyframework.dataset.model.def.query.request.GroupRequestDef;
import com.foggyframework.dataset.model.def.query.request.OrderRequestDef;
import com.foggyframework.dataset.model.def.query.request.SliceRequestDef;
import com.foggyframework.dataset.model.engine.JdbcModelQueryEngine;
import com.foggyframework.dataset.model.engine.compose.SqlGenerationResult;
import com.foggyframework.dataset.model.engine.compose.runtime.ComposeRuntimeBundle;
import com.foggyframework.dataset.model.engine.compose.runtime.ComposeRuntimeHolder;
import com.foggyframework.dataset.model.engine.compose.schema.AliasExtractor;
import com.foggyframework.dataset.model.engine.compose.schema.ColumnAliasParts;
import com.foggyframework.dataset.model.engine.expression.InlineExpressionParser;
import com.foggyframework.dataset.model.engine.pivot.PivotOuterCacheModelIdentityProvider;
import com.foggyframework.dataset.model.engine.pivot.PivotOuterCacheProvider;
import com.foggyframework.dataset.model.engine.pivot.PivotOuterCacheSafeProvider;
import com.foggyframework.dataset.model.engine.query.DbQueryResult;
import com.foggyframework.dataset.model.impl.model.AggregateRelationDiagnostic;
import com.foggyframework.dataset.model.impl.model.AggregateRelationQueryObject;
import com.foggyframework.dataset.model.lifecycle.catalog.CatalogResolution;
import com.foggyframework.dataset.model.lifecycle.identity.CatalogIdentity;
import com.foggyframework.dataset.model.plugins.query_execution.ManagedRelationOptions;
import com.foggyframework.dataset.model.plugins.query_execution.ManagedSqlRelation;
import com.foggyframework.dataset.model.plugins.query_execution.QueryExecutionContext;
import com.foggyframework.dataset.model.plugins.result_set_filter.ModelResultContext;
import com.foggyframework.dataset.model.plugins.result_set_filter.SubtotalStep;
import com.foggyframework.dataset.model.port.AdvancedQueryExecutionPort;
import com.foggyframework.dataset.model.semantic.domain.DomainTransportPlanSpec;
import com.foggyframework.dataset.model.semantic.domain.SemanticQueryRequest;
import com.foggyframework.dataset.model.semantic.domain.SemanticQueryResponse;
import com.foggyframework.dataset.model.semantic.domain.SemanticRequestContext;
import com.foggyframework.dataset.model.semantic.explain.ExplainTraceCollector;
import com.foggyframework.dataset.model.semantic.explain.SemanticExplainCompilation;
import com.foggyframework.dataset.model.semantic.explain.SemanticExplainResponse;
import com.foggyframework.dataset.model.semantic.memorygrid.GridSqlContractValidator;
import com.foggyframework.dataset.model.semantic.memorygrid.MemoryGridDialectDescriptor;
import com.foggyframework.dataset.model.semantic.memorygrid.MemoryGridEngine;
import com.foggyframework.dataset.model.semantic.memorygrid.MemoryGridExecutionResult;
import com.foggyframework.dataset.model.semantic.memorygrid.MemoryGridRequest;
import com.foggyframework.dataset.model.semantic.memorygrid.MemoryGridValidation;
import com.foggyframework.dataset.model.semantic.permission.AuthorizationSignatureService;
import com.foggyframework.dataset.model.semantic.permission.ModelPermissionService;
import com.foggyframework.dataset.model.semantic.service.DimensionMemberLoader;
import com.foggyframework.dataset.model.semantic.service.SemanticQueryServiceV3;
import com.foggyframework.dataset.model.semantic.support.DslCteDslRequestMapper;
import com.foggyframework.dataset.model.semantic.support.DslCtePlanningService;
import com.foggyframework.dataset.model.semantic.support.QueryInputWarnings;
import com.foggyframework.dataset.model.semantic.support.SemanticRequestNormalizer;
import com.foggyframework.dataset.model.semantic.support.SemanticSqlDslRequestMapper;
import com.foggyframework.dataset.model.semantic.support.SemanticSqlToDslMapper;
import com.foggyframework.dataset.model.semantic.support.SemanticSqlWhitelistValidator;
import com.foggyframework.dataset.model.semantic.util.CaseInsensitiveFieldResolver;
import com.foggyframework.dataset.model.spi.DbAggregation;
import com.foggyframework.dataset.model.spi.DbColumn;
import com.foggyframework.dataset.model.spi.DbQueryColumn;
import com.foggyframework.dataset.model.spi.DbQueryCondition;
import com.foggyframework.dataset.model.spi.JdbcQueryModel;
import com.foggyframework.dataset.model.spi.QueryModel;
import com.foggyframework.dataset.model.spi.QueryModelLoader;
import com.foggyframework.dataset.model.spi.QueryObject;
import com.foggyframework.dataset.model.spi.TableModel;
import com.foggyframework.dataset.utils.DataSourceQueryUtils;

import jakarta.annotation.Resource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.stream.Collectors;

import javax.sql.DataSource;

/**
 * V3版本语义查询服务实现
 *
 * <p>核心简化：字段名直接使用，无需判断和拼接后缀</p>
 *
 * <p>与V2的区别：</p>
 * <ul>
 *   <li>不再需要将 $caption 归一化为 $id（因为 $caption 已经是独立字段）</li>
 *   <li>不再需要自动补全 $id/$caption 后缀</li>
 *   <li>所有字段直接透传给底层服务</li>
 * </ul>
 *
 * <p>V3 仍然保留的功能：</p>
 * <ul>
 *   <li>slice 中 $caption 字段的值转换（caption值 -> id值）</li>
 *   <li>columns 和 groupBy 的对齐校验</li>
 * </ul>
 */
@Service
public class SemanticQueryServiceV3Impl implements SemanticQueryServiceV3 {

    @Autowired(required = false)
    private com.foggyframework.dataset.model.plugins.result_set_filter.DataSetResultFilterManager
            pivotResultFilterManager;

    @Override
    public boolean supportsProcessedRollupBatch() {
        return pivotResultFilterManager != null
                && pivotResultFilterManager.pivotResultProcessingIsIdentity(null);
    }

    private static final Logger logger = LoggerFactory.getLogger(SemanticQueryServiceV3Impl.class);
    private static final String RAW_MEASURE_SELECTION_WARNING_CODE = "RAW_MEASURE_SELECTION";
    private static final Set<String> AGGREGATE_FUNCTIONS = Set.of(
            "sum", "avg", "count", "countd", "max", "min", "count_distinct", "group_concat",
            "stddev_pop", "stddev_samp", "var_pop", "var_samp");

    @Resource
    private AdvancedQueryExecutionPort queryFacade;

    @Resource
    private com.foggyframework.bundle.SystemBundlesContext systemBundlesContext;

    @Resource
    private QueryModelLoader queryModelLoader;

    @Resource
    private DatasetProperties datasetProperties;

    @Resource
    private DimensionMemberLoader dimensionMemberLoader;

    @Resource
    private ModelPermissionService modelPermissionService;

    @Resource
    private AuthorizationSignatureService authorizationSignatureService;

    private MemoryGridEngine memoryGridEngine;

    private PivotOuterCacheModelIdentityProvider pivotOuterCacheModelIdentityProvider =
            PivotOuterCacheModelIdentityProvider.empty();

    private PivotOuterCacheProvider pivotOuterCacheProvider;

    @Resource
    private DataSource dataSource;

    @Autowired(required = false)
    public void setMemoryGridEngine(MemoryGridEngine memoryGridEngine) {
        this.memoryGridEngine = memoryGridEngine;
    }

    @Autowired(required = false)
    public void setPivotOuterCacheModelIdentityProvider(
            PivotOuterCacheModelIdentityProvider pivotOuterCacheModelIdentityProvider) {
        if (pivotOuterCacheModelIdentityProvider != null) {
            this.pivotOuterCacheModelIdentityProvider = pivotOuterCacheModelIdentityProvider;
        }
    }

    @Autowired(required = false)
    public void setPivotOuterCacheProvider(PivotOuterCacheProvider pivotOuterCacheProvider) {
        this.pivotOuterCacheProvider = pivotOuterCacheProvider;
    }

    /** Pivot 流水线（延迟初始化，避免循环依赖） */
    private volatile com.foggyframework.dataset.model.engine.pivot.PivotPipeline pivotPipeline;

    private com.foggyframework.dataset.model.engine.pivot.PivotPipeline getPivotPipeline() {
        if (pivotPipeline == null) {
            synchronized (this) {
                if (pivotPipeline == null) {
                    com.foggyframework.dataset.model.engine.pivot.PivotPipeline.OuterCacheOptions outerCacheOptions =
                            pivotOuterCacheOptions();
                    pivotPipeline = new com.foggyframework.dataset.model.engine.pivot.PivotPipeline(
                            this, new com.foggyframework.dataset.model.engine.pivot.CardinalityBreaker(),
                            queryModelLoader, queryFacade, outerCacheOptions,
                            pivotOuterCacheModelIdentityProvider, safePivotOuterCacheProvider(),
                            modelPermissionService, authorizationSignatureService);
                }
            }
        }
        return pivotPipeline;
    }

    private com.foggyframework.dataset.model.engine.pivot.PivotPipeline.OuterCacheOptions pivotOuterCacheOptions() {
        DatasetProperties.OuterCacheConfig config = pivotOuterCacheConfig();
        if (config == null) {
            return com.foggyframework.dataset.model.engine.pivot.PivotPipeline.OuterCacheOptions.disabled();
        }
        return new com.foggyframework.dataset.model.engine.pivot.PivotPipeline.OuterCacheOptions(
                config.isEnabled(), config.getTtlMillis(), config.getMaximumSize(),
                config.getBundleFingerprint(), config.getModelFreshnessToken());
    }

    private PivotOuterCacheProvider safePivotOuterCacheProvider() {
        if (pivotOuterCacheProvider == null) {
            return null;
        }
        DatasetProperties.OuterCacheConfig config = pivotOuterCacheConfig();
        boolean failOnProviderUnavailable = config != null && config.isFailOnProviderUnavailable();
        return PivotOuterCacheSafeProvider.wrap(pivotOuterCacheProvider, failOnProviderUnavailable);
    }

    private DatasetProperties.OuterCacheConfig pivotOuterCacheConfig() {
        DatasetProperties.OuterCacheConfig config = datasetProperties != null
                && datasetProperties.getPivot() != null
                ? datasetProperties.getPivot().getOuterCache()
                : null;
        return config;
    }

    @Override
    public int evictPivotOuterCache(String namespace, String model) {
        return getPivotPipeline().evictOuterCache(namespace, model);
    }

    @Override
    public SemanticQueryResponse queryModel(String model, SemanticQueryRequest request, String mode,
                                            SemanticRequestContext context) {
        SemanticQueryResponse terminal = terminalResponseIfAny(request);
        if (terminal != null) {
            return QueryInputWarnings.attach(terminal, request);
        }
        SemanticQueryResponse semanticSqlPlan = semanticSqlPlanResponseIfAny(model, request, context);
        if (semanticSqlPlan != null) {
            return QueryInputWarnings.attach(semanticSqlPlan, request);
        }
        SemanticQueryResponse memoryGridExecution = memoryGridExecutionResponseIfAny(request, context);
        if (memoryGridExecution != null) {
            return QueryInputWarnings.attach(memoryGridExecution, request);
        }
        SemanticQueryResponse memoryGridPlan = memoryGridPlanResponseIfAny(request, context);
        if (memoryGridPlan != null) {
            return QueryInputWarnings.attach(memoryGridPlan, request);
        }
        SemanticQueryResponse dslCtePlan = dslCtePlanResponseIfAny(request);
        if (dslCtePlan != null && !dslCteCompileToDslEnabled(request)) {
            return QueryInputWarnings.attach(dslCtePlan, request);
        }
        if (dslCtePlan != null && isExecuteMode(mode)) {
            return QueryInputWarnings.attach(executeCompiledDslCte(model, request, context), request);
        }
        return QueryInputWarnings.attach(queryModelInternal(model, request, mode, context), request);
    }

    /**
     * 执行查询（内部方法，直接接收 SemanticRequestContext 避免参数膨胀）
     */
    private SemanticQueryResponse queryModelInternal(String model, SemanticQueryRequest request, String mode,
                                                      SemanticRequestContext reqContext) {
        ModelResultContext.SecurityContext securityContext = reqContext.getSecurityContext();
        String namespace = reqContext.getNamespace();
        if ("validate".equals(mode)) {
            return validateQueryInternal(model, request, reqContext);
        }

        // === 9.0.0 Pivot Pipeline 路由 ===
        if (request.isPivotMode()) {
            return getPivotPipeline().execute(model, request, reqContext);
        }

        if (request.getColumns() == null || request.getColumns().isEmpty()) {
            throw RX.throwB("请指定查询字段");
        }
        validateTimeWindowResultStageBoundary(request);

        long startTime = System.currentTimeMillis();

        // 1. 创建上下文
        QueryContextV3 context = new QueryContextV3();
        context.model = model;
        context.originalRequest = request;

        // 2. 构建初始JDBC请求
        PagingRequest<DbQueryRequestDef> jdbcRequest = buildJdbcRequest(
                model, request, context, namespace, reqContext);

        // 3. 创建ModelResultContext，标记为语义查询，设置SecurityContext、Namespace和列权限
        ModelResultContext resultContext = buildSemanticResultContext(jdbcRequest, request, reqContext);
        resultContext.setDeferredQuery(() -> executeTimeWindow(resultContext, reqContext, request, model));

        // 4. 使用 QueryFacade 执行完整查询生命周期（beforeQuery -> query -> process）
        DbQueryResult dbQueryResult = queryFacade.queryModelResult(resultContext);
        PagingResultImpl queryResult = resultContext.getPagingResult();
        context.extData = resultContext.getExtData();
        if (dbQueryResult != null && dbQueryResult.getQueryEngine() != null) {
            var bound = dbQueryResult.getQueryEngine().getJdbcQuery();
            if (bound != null && bound.getSelect() != null) {
                context.boundAggregate = bound.getSelect().getColumns().stream().anyMatch(column -> {
                    var calculated = column instanceof com.foggyframework.dataset.model.spi.support.CalculatedDbColumn c
                            ? c : column.getDecorate(com.foggyframework.dataset.model.spi.support.CalculatedDbColumn.class);
                    if (calculated != null && (calculated.hasWindow() || calculated.getResultStageDepth() > 0)) return false;
                    return (calculated != null && calculated.hasAggregate())
                            || (column instanceof com.foggyframework.dataset.model.spi.support.AggregationDbColumn
                                && column.getAggregation() != null && column.getAggregation() != com.foggyframework.dataset.model.spi.DbAggregation.NONE
                                && column.getAggregation() != com.foggyframework.dataset.model.spi.DbAggregation.WINDOW);
                });
            }
            if (bound != null) context.boundGroups = bound.getGroup() == null ? List.of() : bound.getGroup().getGroups();
        }

        // 6. 构建响应
        SemanticQueryResponse response = buildResponse(
                jdbcRequest.getParam(),
                queryResult,
                context,
                dbQueryResult != null && dbQueryResult.getQueryEngine() != null
                        ? dbQueryResult.getQueryEngine().getJdbcQueryModel()
                        : resolveQueryModel(model, reqContext.getNamespace(), reqContext)
        );

        // 7. 添加调试信息
        addDebugInfo(response, context, startTime, jdbcRequest.getParam(), dbQueryResult);

        return response;
    }

    @Override
    public SemanticQueryResponse validateQuery(String model, SemanticQueryRequest request,
                                               SemanticRequestContext context) {
        SemanticQueryResponse terminal = terminalResponseIfAny(request);
        if (terminal != null) {
            return QueryInputWarnings.attach(terminal, request);
        }
        SemanticQueryResponse semanticSqlPlan = semanticSqlPlanResponseIfAny(model, request, context);
        if (semanticSqlPlan != null) {
            return QueryInputWarnings.attach(semanticSqlPlan, request);
        }
        SemanticQueryResponse memoryGridPlan = memoryGridPlanResponseIfAny(request, context);
        if (memoryGridPlan != null) {
            return QueryInputWarnings.attach(memoryGridPlan, request);
        }
        SemanticQueryResponse dslCtePlan = dslCtePlanResponseIfAny(request);
        if (dslCtePlan != null) {
            return QueryInputWarnings.attach(dslCtePlan, request);
        }
        return QueryInputWarnings.attach(validateQueryInternal(model, request, context), request);
    }

    @Override
    public SqlGenerationResult generateSql(String model, SemanticQueryRequest request,
                                           SemanticRequestContext context) {
        if (isTerminalPlan(request)) {
            throw RX.throwB(
                    "TERMINAL_PLAN_NOT_EXECUTABLE: CLARIFY/REJECT terminal plans must not enter SQL"
                            + " generation.");
        }
        if (isSemanticSqlPlan(request)) {
            QueryModel queryModel = resolveQueryModel(
                    model, context.getNamespace(), context);
            semanticSqlAstValidation(model, request, queryModel, context);
            Map<String, Object> dslPlan = SemanticSqlToDslMapper.map(model, request.getSemanticSql(), queryModel, context);
            if (semanticSqlCompileToDslEnabled(request)) {
                SemanticSqlDslRequestMapper.BridgeResult bridge =
                        SemanticSqlDslRequestMapper.toDslRequest(model, dslPlan);
                bridge.requireReady();
                SemanticQueryRequest dslRequest = bridge.request();
                dslRequest.setHints(request.getHints() == null ? null : new HashMap<>(request.getHints()));
                return generateSql(model, dslRequest, context);
            }
            throw RX.throwB(
                    "SEMANTIC_SQL_EXECUTION_NOT_IMPLEMENTED: Semantic SQL AST whitelist passed, but"
                            + " SQL-to-DSL compilation is not part of P0.");
        }
        if (isMemoryGridRequest(request)) {
            memoryGridValidation(request, context);
            throw RX.throwB(
                    "MEMORY_GRID_EXECUTION_NOT_IMPLEMENTED: Memory Grid guardrail passed, but"
                            + " in-memory execution is not part of P0.");
        }
        if (isDslCtePlan(request)) {
            DslCtePlanningService.DslCtePlan dslCtePlan = DslCtePlanningService.plan(model, request);
            if (dslCteCompileToDslEnabled(request)) {
                return generateDslCteSqlFromPlan(dslCtePlan, request, context);
            }
            throw RX.throwB(
                    "DSL_CTE_EXECUTION_NOT_IMPLEMENTED: DSL_CTE stage contract passed, but staged"
                            + " SQL execution is not part of P0.");
        }
        if (request.getColumns() == null || request.getColumns().isEmpty()) {
            throw RX.throwB("请指定查询字段");
        }
        validateTimeWindowResultStageBoundary(request);

        String namespace = context.getNamespace();
        // 1. 构建上下文（复用现有逻辑）
        QueryContextV3 qctx = new QueryContextV3();
        qctx.model = model;
        qctx.originalRequest = request;

        // 2. 构建初始JDBC请求
        PagingRequest<DbQueryRequestDef> jdbcRequest = buildJdbcRequest(
                model, request, qctx, namespace, context);

        // 3. 创建ModelResultContext（含列权限）
        ModelResultContext resultContext = buildSemanticResultContext(jdbcRequest, request, context);

        // 5. 走 beforeQuery pipeline 然后截取 SQL（不执行）
        SqlGenerationResult result = context.isComposeResultIdentityRequired()
                ? queryFacade.buildComposeSqlOnly(resultContext) : queryFacade.buildSqlOnly(resultContext);
        if (resultContext.getExtData() != null
                && (resultContext.getExtData().containsKey("timeWindowPlan")
                || resultContext.getExtData().containsKey("comparativePlan"))) {
            com.foggyframework.dataset.model.engine.compose.plan.QueryPlan timeWindowPlan =
                    (com.foggyframework.dataset.model.engine.compose.plan.QueryPlan) resultContext.getExtData().getOrDefault(
                            "timeWindowPlan", resultContext.getExtData().get("comparativePlan"));
            com.foggyframework.dataset.model.engine.compose.ComposedSql composedSql =
                    compileTimeWindowPlan(timeWindowPlan, pinnedTimeWindowContext(context, resultContext), resultContext);
            return new SqlGenerationResult(composedSql.getSql(), composedSql.getParams(), null);
        }
        return result;
    }

    @Override
    public SemanticExplainCompilation compileForExplain(
            String model,
            SemanticQueryRequest request,
            SemanticRequestContext context
    ) {
        if (request == null) {
            throw RX.throwB("Explain recompilation requires a semantic query payload");
        }
        if (request.getColumns() == null || request.getColumns().isEmpty()) {
            throw RX.throwB("请指定查询字段");
        }
        if (request.isPivotMode()) {
            throw RX.throwB("EXPLAIN_PIVOT_RECOMPILE_NOT_SUPPORTED");
        }
        validateTimeWindowResultStageBoundary(request);

        SemanticRequestContext safeContext = context != null
                ? context
                : SemanticRequestContext.empty();
        ExplainTraceCollector collector = safeContext.getExplainTraceCollector();

        QueryContextV3 queryContext = new QueryContextV3();
        queryContext.model = model;
        queryContext.originalRequest = request;

        PagingRequest<DbQueryRequestDef> jdbcRequest = buildJdbcRequest(
                model, request, queryContext, safeContext.getNamespace(), safeContext);
        if (collector != null) {
            registerConditionOrigins(
                    collector,
                    jdbcRequest.getParam().getSlice(),
                    SemanticExplainResponse.ConditionOrigin.USER_SLICE);
            registerConditionOrigins(
                    collector,
                    jdbcRequest.getParam().getHaving(),
                    SemanticExplainResponse.ConditionOrigin.USER_SLICE);
            registerConditionOrigins(
                    collector,
                    jdbcRequest.getParam().getPostSlice(),
                    SemanticExplainResponse.ConditionOrigin.USER_SLICE);
            registerConditionOrigins(
                    collector,
                    safeContext.getSystemSlice(),
                    SemanticExplainResponse.ConditionOrigin.SYSTEM_SLICE);
            collector.record(
                    "NORMALIZATION",
                    "SEMANTIC_DSL_NORMALIZED",
                    SemanticExplainResponse.StageStatus.EVALUATED,
                    "NORMALIZED",
                    "DSL_NORMALIZED",
                    SemanticExplainResponse.Confidence.EXACT,
                    Map.of("requestedFieldCount", request.getColumns().size())
            );
        }

        ModelResultContext resultContext = buildSemanticResultContext(
                jdbcRequest, request, safeContext);
        resultContext.setPermissionAction(
                com.foggyframework.dataset.model.semantic.permission.PermissionAction.EXECUTE);
        // Explain must plan the real governed relation, but must not consult L1/L2
        // or execute JDBC. Pre-aggregation remains enabled so routing is observable.
        resultContext.setCacheConfig(ModelResultContext.QueryCacheConfig.disabled());

        if (request.getTimeWindow() != null && !request.getTimeWindow().isEmpty()) {
            SqlGenerationResult baseSql = queryFacade.buildSqlOnly(resultContext);
            String finalSql = baseSql.getSql();
            List<Object> finalParams = baseSql.getParams();
            String sourceOfTruth = "JdbcQueryModelImpl.generateSql";
            if (resultContext.getExtData() != null
                    && (resultContext.getExtData().containsKey("timeWindowPlan")
                    || resultContext.getExtData().containsKey("comparativePlan"))) {
                com.foggyframework.dataset.model.engine.compose.plan.QueryPlan timeWindowPlan =
                        (com.foggyframework.dataset.model.engine.compose.plan.QueryPlan)
                                resultContext.getExtData().getOrDefault(
                                        "timeWindowPlan",
                                        resultContext.getExtData().get("comparativePlan"));
                com.foggyframework.dataset.model.engine.compose.ComposedSql composedSql =
                        compileTimeWindowPlan(timeWindowPlan, pinnedTimeWindowContext(safeContext, resultContext), resultContext);
                finalSql = composedSql.getSql();
                finalParams = composedSql.getParams();
                sourceOfTruth = "ComposeSqlCompiler.output";
            }
            if (collector != null) {
                collector.record(
                        "TIME_WINDOW",
                        "TIME_WINDOW_PLAN_COMPILED",
                        SemanticExplainResponse.StageStatus.EVALUATED,
                        "COMPOSED_SQL",
                        "TIME_WINDOW_COMPOSE_PLAN_COMPILED",
                        SemanticExplainResponse.Confidence.OBSERVED,
                        Map.of("parameterCount", finalParams == null ? 0 : finalParams.size()));
            }
            return new SemanticExplainCompilation(
                    jdbcRequest.getParam(),
                    null,
                    resultContext,
                    new SemanticExplainCompilation.SqlEvidence(
                            baseSql.getSql(),
                            finalSql,
                            finalParams,
                            sourceOfTruth,
                            SemanticExplainResponse.Confidence.OBSERVED),
                    new SemanticExplainCompilation.RoutingEvidence(
                            SemanticExplainResponse.StageStatus.NOT_EVALUATED,
                            "NOT_EVALUATED",
                            null,
                            "NOT_EVALUATED",
                            "PREAGG_NOT_EVALUATED_FOR_TIME_WINDOW_COMPOSE"));
        }

        ManagedSqlRelation relation = queryFacade.prepareManagedRelation(
                resultContext,
                ManagedRelationOptions.builder()
                        .purpose("semantic-query-explain")
                        .disableInnerCacheShortCircuit(true)
                        .requireStableAliases(true)
                        .build()
        );

        QueryExecutionContext executionContext = relation.getExecutionContext();
        String logicalSql = relation.getQueryEngine() == null
                ? null
                : relation.getQueryEngine().getSql();
        String preAggRoute = String.valueOf(executionContext.getExtData().getOrDefault(
                "preAggRoute", relation.isPreAggApplied() ? "PREAGG_DIRECT" : "RAW"));
        String preAggReasonCode = String.valueOf(executionContext.getExtData().getOrDefault(
                "preAggReasonCode",
                relation.isPreAggApplied() ? preAggRoute : "PREAGG_NOT_APPLIED"));
        Object preAggName = executionContext.getExtData("preAggUsed");
        if (collector != null) {
            collector.record(
                    "SQL",
                    "FINAL_QUERY_EXECUTION_CONTEXT_CAPTURED",
                    SemanticExplainResponse.StageStatus.EVALUATED,
                    preAggRoute,
                    preAggReasonCode,
                    SemanticExplainResponse.Confidence.OBSERVED,
                    Map.of(
                            "parameterCount",
                            executionContext.getParams() == null
                                    ? 0
                                    : executionContext.getParams().size(),
                            "preAggApplied",
                            relation.isPreAggApplied(),
                            "sqlChanged",
                            !java.util.Objects.equals(logicalSql, executionContext.getSql()),
                            "sourceOfTruth",
                            "QueryExecutionContext.sql"));
        }
        return new SemanticExplainCompilation(
                jdbcRequest.getParam(),
                relation,
                resultContext,
                new SemanticExplainCompilation.SqlEvidence(
                        logicalSql,
                        executionContext.getSql(),
                        executionContext.getParams(),
                        "QueryExecutionContext.sql",
                        SemanticExplainResponse.Confidence.OBSERVED),
                new SemanticExplainCompilation.RoutingEvidence(
                        SemanticExplainResponse.StageStatus.EVALUATED,
                        preAggRoute,
                        preAggName == null ? null : String.valueOf(preAggName),
                        relation.isPreAggApplied() ? "SELECTED" : "SOURCE_QUERY_RETAINED",
                        preAggReasonCode));
    }

    private void registerConditionOrigins(
            ExplainTraceCollector collector,
            List<? extends CondRequestDef> conditions,
            SemanticExplainResponse.ConditionOrigin origin
    ) {
        if (conditions == null) {
            return;
        }
        for (CondRequestDef condition : conditions) {
            if (condition == null) {
                continue;
            }
            if (condition._isLogicalGroup()) {
                registerConditionOrigins(collector, condition._getGroupChildren(), origin);
            } else {
                collector.registerConditionOrigin(condition, origin);
            }
        }
    }

    @Override
    public Optional<String> resolveFieldSqlExpression(String model, String field, String namespace) {
        if (StringUtils.isEmpty(model) || StringUtils.isEmpty(field)) {
            return Optional.empty();
        }
        QueryModel queryModel = queryModelLoader.getJdbcQueryModel(model, namespace);
        if (queryModel == null) {
            return Optional.empty();
        }

        DbColumn column = null;
        DbQueryCondition condition = queryModel.findJdbcQueryCondByField(field);
        if (condition != null) {
            column = condition.getColumn();
        }
        if (column == null) {
            DbQueryColumn queryColumn = queryModel.findJdbcQueryColumnByName(field, false);
            if (queryColumn != null) {
                column = queryColumn.getSelectColumn() != null
                        ? queryColumn.getSelectColumn()
                        : queryColumn;
            }
        }
        if (column == null) {
            return Optional.empty();
        }

        String alias = queryModel.getAlias(column.getQueryObject());
        return Optional.of(column.getDeclare(null, alias));
    }

    private void putDomainTransportPlans(Map<String, Object> extData, SemanticRequestContext context) {
        if (context != null
                && context.getDomainTransportPlanSpecs() != null
                && !context.getDomainTransportPlanSpecs().isEmpty()) {
            extData.put(DomainTransportPlanSpec.EXT_DATA_KEY,
                    new ArrayList<>(context.getDomainTransportPlanSpecs()));
        }
    }

    private ModelResultContext buildSemanticResultContext(PagingRequest<DbQueryRequestDef> jdbcRequest,
                                                          SemanticQueryRequest request,
                                                          SemanticRequestContext context) {
        ModelResultContext resultContext = new ModelResultContext();
        resultContext.setRequest(jdbcRequest);
        resultContext.setQueryType(ModelResultContext.QueryType.SEMANTIC);
        if (context != null) {
            resultContext.setSecurityContext(context.getSecurityContext());
            resultContext.setRequestIdentity(context.getRequestIdentity());
            resultContext.setPermissionSession(context.getPermissionSession());
            resultContext.setPivotCacheProofSession(context.getPivotCacheProofSession());
            if (context.getPermissionAction() != null) {
                resultContext.setPermissionAction(context.getPermissionAction());
            }
            resultContext.setNamespace(context.getNamespace());
            resultContext.setFieldAccess(context.getFieldAccess());
            resultContext.setDeniedColumns(context.getDeniedColumns());
            resultContext.setSystemSlice(context.getSystemSlice());
            resultContext.setExplainTraceCollector(context.getExplainTraceCollector());
            if (context.getCatalogResolution() != null) {
                resultContext.pinCatalogResolution(
                        context.getCatalogResolution(), context.getNamespace());
            }
            if (context.getExecutionBundlesContext() != null) {
                resultContext.setExecutionBundlesContext(
                        context.getExecutionBundlesContext());
                resultContext.setCacheConfig(
                        ModelResultContext.QueryCacheConfig.noOptimization());
            }
        }

        Map<String, Object> extData = buildSemanticExtData(request, context);
        if (!extData.isEmpty()) {
            resultContext.setExtData(extData);
        }
        return resultContext;
    }

    private Map<String, Object> buildSemanticExtData(SemanticQueryRequest request,
                                                     SemanticRequestContext context) {
        Map<String, Object> extData = new HashMap<>();
        if (request.getHints() != null && !request.getHints().isEmpty()) {
            extData.putAll(request.getHints());
        }
        if (request.getExtData() != null && !request.getExtData().isEmpty()) {
            extData.putAll(request.getExtData());
        }
        if (request.getTimeWindow() != null && !request.getTimeWindow().isEmpty()) {
            extData.put("timeWindow", request.getTimeWindow());
            if (request.getLimit() != null) {
                extData.put("timeWindowLimit", request.getLimit());
            }
            if (request.getStart() != null && request.getStart() > 0) {
                extData.put("timeWindowStart", request.getStart());
            }
        }
        if (request.getCalculatedFields() != null && !request.getCalculatedFields().isEmpty()) {
            extData.put("calculatedFields", new ArrayList<>(request.getCalculatedFields()));
        }
        putDomainTransportPlans(extData, context);
        return extData;
    }

    private SemanticQueryResponse terminalResponseIfAny(SemanticQueryRequest request) {
        if (!isTerminalPlan(request)) {
            return null;
        }
        if (request.getExecutablePlan() != null) {
            throw RX.throwB(
                    "TERMINAL_PLAN_MUST_NOT_HAVE_EXECUTABLE_PLAN: CLARIFY/REJECT terminal plans"
                            + " must not carry executable_plan.");
        }
        String terminal = normalizeTerminal(request.getStatus());
        if (terminal == null) {
            terminal = normalizeTerminal(request.getRoute());
        }
        SemanticQueryResponse response = new SemanticQueryResponse();
        response.setItems(List.of());
        response.setWarnings(List.of());

        SemanticQueryResponse.ExecutionInfo execution = new SemanticQueryResponse.ExecutionInfo();
        execution.setRoute(firstNonBlank(request.getRoute(), terminal));
        execution.setStatus(terminal);
        execution.setRiskFlags(request.getRiskFlags() != null ? List.copyOf(request.getRiskFlags()) : List.of());
        execution.setWhy(request.getWhy() != null ? List.copyOf(request.getWhy()) : List.of());
        execution.setClarifyingQuestions(request.getClarifyingQuestions() != null
                ? List.copyOf(request.getClarifyingQuestions())
                : List.of());
        execution.setExecutablePlan(null);
        execution.setErrorCode(terminal + "_TERMINAL");
        response.setExecution(execution);

        SemanticQueryResponse.SemanticInfo semantic = new SemanticQueryResponse.SemanticInfo();
        semantic.setEmptyResult(true);
        semantic.setEmptyReason(terminal + "_TERMINAL");
        semantic.setShouldAnswerDirectly(true);
        response.setSemantic(semantic);
        return response;
    }

    private boolean isTerminalPlan(SemanticQueryRequest request) {
        if (request == null) {
            return false;
        }
        return normalizeTerminal(request.getStatus()) != null || normalizeTerminal(request.getRoute()) != null;
    }

    private SemanticQueryResponse semanticSqlPlanResponseIfAny(String model, SemanticQueryRequest request,
                                                               SemanticRequestContext context) {
        if (!isSemanticSqlPlan(request)) {
            return null;
        }
        QueryModel queryModel = queryModelLoader.getJdbcQueryModel(model, context.getNamespace());
        Map<String, Object> astValidation = semanticSqlAstValidation(model, request, queryModel, context);
        Map<String, Object> dslPlan = SemanticSqlToDslMapper.map(model, request.getSemanticSql(), queryModel, context);
        SemanticSqlDslRequestMapper.BridgeResult bridge = SemanticSqlDslRequestMapper.toDslRequest(model, dslPlan);
        dslPlan.put("dsl_bridge_status", bridge.status());
        if (bridge.ready()) {
            dslPlan.put("dsl_request", bridge.request());
        } else {
            dslPlan.put("dsl_bridge_unsupported", bridge.unsupported());
        }
        SemanticQueryResponse response = new SemanticQueryResponse();
        response.setItems(List.of());
        response.setWarnings(List.of());

        SemanticQueryResponse.ExecutionInfo execution = new SemanticQueryResponse.ExecutionInfo();
        execution.setRoute(firstNonBlank(request.getRoute(), "SEMANTIC_SQL"));
        execution.setStatus(firstNonBlank(request.getStatus(), "PLAN_READY"));
        execution.setRiskFlags(request.getRiskFlags() != null ? List.copyOf(request.getRiskFlags()) : List.of());
        execution.setWhy(request.getWhy() != null ? List.copyOf(request.getWhy()) : List.of());
        execution.setClarifyingQuestions(List.of());
        execution.setExecutablePlan(request.getExecutablePlan());
        execution.setSemanticSql(request.getSemanticSql());
        execution.setAstValidation(astValidation);
        execution.setSemanticSqlDslPlan(dslPlan);
        execution.setErrorCode(null);
        response.setExecution(execution);
        return response;
    }

    private Map<String, Object> semanticSqlAstValidation(String model, SemanticQueryRequest request,
                                                          SemanticRequestContext context) {
        if (request == null || StringUtils.isEmpty(request.getSemanticSql())) {
            throw RX.throwB(
                    "SEMANTIC_SQL_FIELD_NOT_DECLARED: semantic_sql must be provided for"
                            + " SEMANTIC_SQL route.");
        }
        QueryModel queryModel = queryModelLoader.getJdbcQueryModel(model, context.getNamespace());
        return SemanticSqlWhitelistValidator.validate(model, request.getSemanticSql(), queryModel, context);
    }

    private boolean semanticSqlCompileToDslEnabled(SemanticQueryRequest request) {
        if (request == null || request.getHints() == null) {
            return false;
        }
        Object value = request.getHints().get("semanticSqlCompileToDsl");
        return Boolean.TRUE.equals(value) || (value instanceof String text && "true".equalsIgnoreCase(text));
    }

    private Map<String, Object> semanticSqlAstValidation(String model, SemanticQueryRequest request,
                                                          QueryModel queryModel,
                                                          SemanticRequestContext context) {
        if (request == null || StringUtils.isEmpty(request.getSemanticSql())) {
            throw RX.throwB(
                    "SEMANTIC_SQL_FIELD_NOT_DECLARED: semantic_sql must be provided for"
                            + " SEMANTIC_SQL route.");
        }
        return SemanticSqlWhitelistValidator.validate(model, request.getSemanticSql(), queryModel, context);
    }

    private boolean isSemanticSqlPlan(SemanticQueryRequest request) {
        if (request == null) {
            return false;
        }
        if (!StringUtils.isEmpty(request.getSemanticSql())) {
            return true;
        }
        String route = request.getRoute();
        return route != null && "SEMANTIC_SQL".equals(route.trim().toUpperCase(Locale.ROOT));
    }

    private SemanticQueryResponse memoryGridPlanResponseIfAny(SemanticQueryRequest request,
                                                              SemanticRequestContext context) {
        if (!isMemoryGridRequest(request)) {
            return null;
        }
        Map<String, Object> validation = memoryGridValidation(request, context);
        SemanticQueryResponse response = new SemanticQueryResponse();
        response.setItems(List.of());
        response.setWarnings(List.of());

        SemanticQueryResponse.ExecutionInfo execution = new SemanticQueryResponse.ExecutionInfo();
        execution.setRoute(firstNonBlank(request.getRoute(), "MEMORY_GRID"));
        execution.setStatus(firstNonBlank(request.getStatus(), "PLAN_READY"));
        execution.setRiskFlags(request.getRiskFlags() != null ? List.copyOf(request.getRiskFlags()) : List.of());
        execution.setWhy(request.getWhy() != null ? List.copyOf(request.getWhy()) : List.of());
        execution.setClarifyingQuestions(List.of());
        execution.setExecutablePlan(request.getExecutablePlan());
        execution.setMemoryGridPlan(request.getMemoryGridPlan());
        execution.setGridSql(request.getGridSql());
        execution.setMemoryGridValidation(validation);
        execution.setErrorCode(null);
        response.setExecution(execution);
        return response;
    }

    private SemanticQueryResponse memoryGridExecutionResponseIfAny(SemanticQueryRequest request,
                                                                   SemanticRequestContext context) {
        if (!isMemoryGridRequest(request) || !memoryGridExecuteEnabled(request)) {
            return null;
        }
        MemoryGridRequest memoryGridRequest = memoryGridRequest(request);
        Map<String, Object> validation = memoryGridValidation(request, context);
        MemoryGridExecutionResult result = memoryGridEngine().execute(memoryGridRequest, context);
        validation.putAll(result.validation());

        SemanticQueryResponse response = new SemanticQueryResponse();
        response.setItems(result.rows());
        response.setTotal((long) result.rows().size());
        response.setWarnings(List.of());

        SemanticQueryResponse.ExecutionInfo execution = new SemanticQueryResponse.ExecutionInfo();
        execution.setRoute(firstNonBlank(request.getRoute(), "MEMORY_GRID"));
        execution.setStatus("EXECUTED");
        execution.setRiskFlags(request.getRiskFlags() != null ? List.copyOf(request.getRiskFlags()) : List.of());
        execution.setWhy(request.getWhy() != null ? List.copyOf(request.getWhy()) : List.of());
        execution.setClarifyingQuestions(List.of());
        execution.setMemoryGridPlan(request.getMemoryGridPlan());
        execution.setGridSql(request.getGridSql());
        execution.setMemoryGridValidation(validation);
        execution.setMemoryGridExecutionSummary(result.summary());
        execution.setErrorCode(null);
        response.setExecution(execution);
        return response;
    }

    private Map<String, Object> memoryGridValidation(SemanticQueryRequest request,
                                                     SemanticRequestContext context) {
        MemoryGridRequest memoryGridRequest = memoryGridRequest(request);
        MemoryGridEngine engine = memoryGridEngine();
        MemoryGridDialectDescriptor dialect = engine.dialect();
        Map<String, Object> validationEvidence = new LinkedHashMap<>();
        appendMemoryGridDialectEvidence(validationEvidence, dialect);

        if (hasGridSql(request)) {
            if (dialect == null || !dialect.gridSqlSupported()) {
                throw RX.throwB(
                        "MEMORY_GRID_GRID_SQL_NOT_SUPPORTED: "
                                + firstNonBlank(
                                        dialect == null ? null : dialect.engineId(),
                                        "configured MemoryGridEngine")
                                + " does not support grid_sql.");
            }
            validationEvidence.putAll(GridSqlContractValidator.validate(memoryGridRequest));
        } else if (!hasMemoryGridPlan(request)) {
            throw RX.throwB(
                    "MEMORY_GRID_UNBOUNDED_INPUT: memory_grid_plan or grid_sql must be provided for"
                            + " MEMORY_GRID route.");
        }

        MemoryGridValidation validation = engine.validate(memoryGridRequest, context);
        validationEvidence.putAll(validation.evidence());
        appendMemoryGridDialectEvidence(validationEvidence, dialect);
        return validationEvidence;
    }

    private MemoryGridEngine memoryGridEngine() {
        if (memoryGridEngine == null) {
            throw RX.throwB(
                    "MEMORY_GRID_ENGINE_NOT_CONFIGURED: no MemoryGridEngine is configured.");
        }
        return memoryGridEngine;
    }

    private MemoryGridRequest memoryGridRequest(SemanticQueryRequest request) {
        if (request == null) {
            return new MemoryGridRequest(Map.of(), null, List.of(), Map.of(), null);
        }
        return new MemoryGridRequest(
                request.getMemoryGridPlan(),
                request.getGridSql(),
                request.getMemoryGridBindings(),
                request.getHints(),
                request.getExecutablePlan());
    }

    private boolean memoryGridExecuteEnabled(SemanticQueryRequest request) {
        if (request == null || request.getHints() == null) {
            return false;
        }
        Object value = request.getHints().get("memoryGridExecute");
        return Boolean.TRUE.equals(value) || (value instanceof String text && "true".equalsIgnoreCase(text));
    }

    private boolean isMemoryGridRequest(SemanticQueryRequest request) {
        if (request == null) {
            return false;
        }
        if (hasMemoryGridPlan(request) || hasGridSql(request)) {
            return true;
        }
        String route = request.getRoute();
        return route != null && "MEMORY_GRID".equals(route.trim().toUpperCase(Locale.ROOT));
    }

    private boolean hasMemoryGridPlan(SemanticQueryRequest request) {
        return request != null
                && request.getMemoryGridPlan() != null
                && !request.getMemoryGridPlan().isEmpty();
    }

    private boolean hasGridSql(SemanticQueryRequest request) {
        return request != null && !StringUtils.isTrimEmpty(request.getGridSql());
    }

    private void appendMemoryGridDialectEvidence(Map<String, Object> validationEvidence,
                                                 MemoryGridDialectDescriptor dialect) {
        if (dialect == null) {
            return;
        }
        validationEvidence.put("memory_grid_engine", dialect.engineId());
        validationEvidence.put("memory_grid_dialect", dialect.dialectId());
        validationEvidence.put("memory_grid_plan_supported", dialect.planSupported());
        validationEvidence.put("memory_grid_grid_sql_supported", dialect.gridSqlSupported());
        if (dialect.productionGuard() != null && !dialect.productionGuard().isEmpty()) {
            validationEvidence.put("memory_grid_guard", dialect.productionGuard());
        }
    }

    private SemanticQueryResponse dslCtePlanResponseIfAny(SemanticQueryRequest request) {
        if (!isDslCtePlan(request)) {
            return null;
        }
        DslCtePlanningService.DslCtePlan dslCtePlan = DslCtePlanningService.plan(null, request);
        Map<String, Object> validation = dslCtePlan.validationEvidence();
        SemanticQueryResponse response = new SemanticQueryResponse();
        response.setItems(List.of());
        response.setWarnings(List.of());

        SemanticQueryResponse.ExecutionInfo execution = new SemanticQueryResponse.ExecutionInfo();
        execution.setRoute(firstNonBlank(request.getRoute(), "DSL_CTE"));
        execution.setStatus(firstNonBlank(request.getStatus(), "PLAN_READY"));
        execution.setRiskFlags(request.getRiskFlags() != null ? List.copyOf(request.getRiskFlags()) : List.of());
        execution.setWhy(request.getWhy() != null ? List.copyOf(request.getWhy()) : List.of());
        execution.setClarifyingQuestions(List.of());
        execution.setExecutablePlan(request.getExecutablePlan());
        execution.setDslCteValidation(validation);
        execution.setErrorCode(null);
        response.setExecution(execution);
        return response;
    }

    private SemanticQueryResponse executeCompiledDslCte(String model, SemanticQueryRequest request,
                                                       SemanticRequestContext context) {
        DslCtePlanningService.DslCtePlan dslCtePlan = DslCtePlanningService.plan(model, request);
        SqlGenerationResult compiled = generateDslCteSqlFromPlan(dslCtePlan, request, context);
        String executableSql = compiled.getAssembledSql();
        List<Object> executableParams = compiled.getAssembledParams();
        List<Map<String, Object>> rows = executeSql(executableSql, executableParams, model, context.getNamespace());

        SemanticQueryResponse response = new SemanticQueryResponse();
        response.setItems(rows);
        response.setTotal((long) rows.size());
        response.setHasNext(false);
        response.setWarnings(List.of());

        SemanticQueryResponse.PaginationInfo pagination = new SemanticQueryResponse.PaginationInfo();
        pagination.setStart(0);
        pagination.setLimit(rows.size());
        pagination.setReturned(rows.size());
        pagination.setTotalCount((long) rows.size());
        pagination.setHasMore(false);
        pagination.setRangeDescription(buildRangeDescription(0, rows.size(), rows.size(), (long) rows.size(), false));
        response.setPagination(pagination);

        SemanticQueryResponse.ExecutionInfo execution = new SemanticQueryResponse.ExecutionInfo();
        execution.setRoute(firstNonBlank(request.getRoute(), "DSL_CTE"));
        execution.setStatus("EXECUTED");
        execution.setRiskFlags(request.getRiskFlags() != null ? List.copyOf(request.getRiskFlags()) : List.of());
        execution.setWhy(request.getWhy() != null ? List.copyOf(request.getWhy()) : List.of());
        execution.setClarifyingQuestions(List.of());
        execution.setExecutablePlan(request.getExecutablePlan());
        execution.setDslCteValidation(dslCtePlan.validationEvidence());
        execution.setErrorCode(null);
        response.setExecution(execution);

        SemanticQueryResponse.DebugInfo debug = new SemanticQueryResponse.DebugInfo();
        debug.setDurationMs(null);
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("sql", normalizeDebugSql(executableSql));
        extra.put("params", executableParams);
        extra.put("dsl_cte_compile_to_dsl", true);
        debug.setExtra(extra);
        response.setDebug(debug);
        return response;
    }

    private SqlGenerationResult generateDslCteSqlFromPlan(DslCtePlanningService.DslCtePlan plan,
                                                          SemanticQueryRequest request,
                                                          SemanticRequestContext context) {
        return switch (plan.kind()) {
            case SIMPLE_DSL -> generateSimpleDslCteSql(plan.simpleBridge(), request, context);
            case RESULT_STAGE_WINDOW ->
                    generateResultStageWindowDslCteSql(plan.resultStageBridge(), request, context);
            case RESULT_STAGE_METRIC_RATIO ->
                    generateResultStageMetricRatioDslCteSql(
                            plan.metricRatioBridge(), request, context);
            case CROSS_MODEL_FUNNEL_MONEY_ATTRIBUTION ->
                    generateMoneyAttributionDslCteSql(
                            plan.moneyAttributionBridge(), request, context);
            case CROSS_MODEL_FUNNEL_TIME_ATTRIBUTION ->
                    generateTimeAttributionDslCteSql(
                            plan.timeAttributionBridge(), request, context);
            case CROSS_MODEL_FUNNEL_SOURCE_RATE ->
                    generateSourceRateDslCteSql(plan.funnelSourceRateBridge(), request, context);
            case CROSS_MODEL_JOIN_ALIGN ->
                    generateJoinAlignDslCteSql(plan.joinAlignBridge(), request, context);
            case UNSUPPORTED ->
                    throw RX.throwB("DSL_CTE_DSL_BRIDGE_NOT_SUPPORTED: " + plan.unsupported());
        };
    }

    private SqlGenerationResult generateSimpleDslCteSql(DslCteDslRequestMapper.BridgeResult bridge,
                                                        SemanticQueryRequest request,
                                                        SemanticRequestContext context) {
        SemanticQueryRequest dslRequest = bridge.request();
        copyHints(dslRequest, request);
        SqlGenerationResult baseSql = generateSql(bridge.model(), dslRequest, context);
        return DslCteDslRequestMapper.applyTopLevelLimitIfDeclared(baseSql, request.getExecutablePlan());
    }

    private SqlGenerationResult generateResultStageWindowDslCteSql(
            DslCteDslRequestMapper.ResultStageWindowBridgeResult bridge,
            SemanticQueryRequest request,
            SemanticRequestContext context) {
        SemanticQueryRequest baseRequest = bridge.baseRequest();
        copyHints(baseRequest, request);
        SqlGenerationResult baseSql = generateSql(bridge.model(), baseRequest, context);
        return bridge.wrap(baseSql);
    }

    private SqlGenerationResult generateResultStageMetricRatioDslCteSql(
            DslCteDslRequestMapper.ResultStageMetricRatioBridgeResult bridge,
            SemanticQueryRequest request,
            SemanticRequestContext context) {
        SemanticQueryRequest baseRequest = bridge.baseRequest();
        copyHints(baseRequest, request);
        SqlGenerationResult baseSql = generateSql(bridge.model(), baseRequest, context);
        return bridge.wrap(baseSql);
    }

    private SqlGenerationResult generateMoneyAttributionDslCteSql(
            DslCteDslRequestMapper.CrossModelFunnelMoneyAttributionBridgeResult bridge,
            SemanticQueryRequest request,
            SemanticRequestContext context) {
        SqlGenerationResult denominatorSql = null;
        if (bridge.denominatorRequest() != null) {
            SemanticQueryRequest denominatorRequest = bridge.denominatorRequest();
            copyHints(denominatorRequest, request);
            denominatorSql = generateSql(bridge.denominatorModel(), denominatorRequest, context);
        }
        SemanticQueryRequest leftRequest = bridge.leftRequest();
        copyHints(leftRequest, request);
        SemanticQueryRequest rightRequest = bridge.rightRequest();
        copyHints(rightRequest, request);
        SqlGenerationResult leftSql = generateSql(bridge.leftModel(), leftRequest, context);
        SqlGenerationResult rightSql = generateSql(bridge.rightModel(), rightRequest, context);
        if (denominatorSql != null) {
            return bridge.wrap(denominatorSql, leftSql, rightSql);
        }
        return bridge.wrap(leftSql, rightSql);
    }

    private SqlGenerationResult generateTimeAttributionDslCteSql(
            DslCteDslRequestMapper.CrossModelFunnelTimeAttributionBridgeResult bridge,
            SemanticQueryRequest request,
            SemanticRequestContext context) {
        SemanticQueryRequest denominatorRequest = bridge.denominatorRequest();
        copyHints(denominatorRequest, request);
        SemanticQueryRequest leftRequest = bridge.leftRequest();
        copyHints(leftRequest, request);
        SemanticQueryRequest rightRequest = bridge.rightRequest();
        copyHints(rightRequest, request);
        SqlGenerationResult denominatorSql = generateSql(bridge.denominatorModel(), denominatorRequest, context);
        SqlGenerationResult leftSql = generateSql(bridge.leftModel(), leftRequest, context);
        SqlGenerationResult rightSql = generateSql(bridge.rightModel(), rightRequest, context);
        return bridge.wrap(denominatorSql, leftSql, rightSql);
    }

    private SqlGenerationResult generateSourceRateDslCteSql(
            DslCteDslRequestMapper.CrossModelFunnelSourceRateBridgeResult bridge,
            SemanticQueryRequest request,
            SemanticRequestContext context) {
        SemanticQueryRequest denominatorRequest = bridge.denominatorRequest();
        copyHints(denominatorRequest, request);
        SemanticQueryRequest leftRequest = bridge.leftRequest();
        copyHints(leftRequest, request);
        SemanticQueryRequest rightRequest = bridge.rightRequest();
        copyHints(rightRequest, request);
        SqlGenerationResult denominatorSql = generateSql(bridge.denominatorModel(), denominatorRequest, context);
        SqlGenerationResult leftSql = generateSql(bridge.leftModel(), leftRequest, context);
        SqlGenerationResult rightSql = generateSql(bridge.rightModel(), rightRequest, context);
        return bridge.wrap(denominatorSql, leftSql, rightSql);
    }

    private SqlGenerationResult generateJoinAlignDslCteSql(
            DslCteDslRequestMapper.CrossModelJoinAlignBridgeResult bridge,
            SemanticQueryRequest request,
            SemanticRequestContext context) {
        SemanticQueryRequest leftRequest = bridge.leftRequest();
        copyHints(leftRequest, request);
        SemanticQueryRequest rightRequest = bridge.rightRequest();
        copyHints(rightRequest, request);
        SqlGenerationResult leftSql = generateSql(bridge.leftModel(), leftRequest, context);
        SqlGenerationResult rightSql = generateSql(bridge.rightModel(), rightRequest, context);
        return bridge.wrap(leftSql, rightSql);
    }

    private void copyHints(SemanticQueryRequest target, SemanticQueryRequest source) {
        if (target == null) {
            return;
        }
        target.setHints(source == null || source.getHints() == null ? null : new HashMap<>(source.getHints()));
    }

    private boolean dslCteCompileToDslEnabled(SemanticQueryRequest request) {
        if (request == null || request.getHints() == null) {
            return false;
        }
        Object value = request.getHints().get("dslCteCompileToDsl");
        return Boolean.TRUE.equals(value) || (value instanceof String text && "true".equalsIgnoreCase(text));
    }

    private boolean isExecuteMode(String mode) {
        return mode == null || "execute".equalsIgnoreCase(mode.trim());
    }

    private boolean isDslCtePlan(SemanticQueryRequest request) {
        if (request == null) {
            return false;
        }
        String route = request.getRoute();
        return route != null && "DSL_CTE".equals(route.trim().toUpperCase(Locale.ROOT));
    }

    private String normalizeTerminal(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String normalized = value.trim().toUpperCase(Locale.ROOT);
        return "CLARIFY".equals(normalized) || "REJECT".equals(normalized) ? normalized : null;
    }

    private String firstNonBlank(String... values) {
        if (values == null) {
            return null;
        }
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return null;
    }

    private SemanticRequestContext pinnedTimeWindowContext(SemanticRequestContext request, ModelResultContext result) {
        SemanticRequestContext pinned = request.withGovernance(result.getFieldAccess(), result.getDeniedColumns(), result.getSystemSlice())
                .withPermissionAction(result.getPermissionAction());
        if (result.getCatalogResolution() != null) {
            pinned = result.getExecutionBundlesContext() != null
                    ? pinned.withCandidateExecution(result.getCatalogResolution(), result.getExecutionBundlesContext())
                    : pinned.withCatalogResolution(result.getCatalogResolution());
        }
        return pinned;
    }

    private DbQueryResult executeTimeWindow(ModelResultContext result, SemanticRequestContext requestContext,
                                           SemanticQueryRequest request, String model) {
        if (Boolean.TRUE.equals(request.getWithSubtotals())) {
            throw new IllegalArgumentException(
                    "TIMEWINDOW_SUBTOTAL_UNSUPPORTED: comparison-derived values have no additive"
                            + " subtotal contract");
        }
        var plan =
                (com.foggyframework.dataset.model.engine.compose.plan.QueryPlan)
                        result.getExtData().get("timeWindowPlan");
        if (plan == null) throw new IllegalStateException("Deferred timeWindow has no plan");
        var pinned = pinnedTimeWindowContext(requestContext, result);
        var sql = compileTimeWindowPlan(plan, pinned, result);
        // Compile the count before any business query; a bad final plan never partially executes.
        com.foggyframework.dataset.model.engine.compose.ComposedSql countSql = null;
        if (Boolean.TRUE.equals(request.getReturnTotal())) {
            if (!(plan instanceof com.foggyframework.dataset.model.engine.compose.plan.DerivedQueryPlan finalPlan)) {
                throw new IllegalStateException(
                        "timeWindow final controls must be a derived relation");
            }
            var unpaged = com.foggyframework.dataset.model.engine.compose.plan.DerivedQueryPlan.builder()
                    .source(finalPlan.source()).columns(finalPlan.columns()).slice(finalPlan.slice())
                    .groupBy(finalPlan.groupBy()).groupByReferences(finalPlan.groupByReferences())
                    .distinct(finalPlan.distinct()).build();
            var count = com.foggyframework.dataset.model.engine.compose.plan.DerivedQueryPlan.builder()
                    .source(unpaged).columns(List.of("COUNT(*) AS tw_count")).build();
            countSql = compileTimeWindowPlan(count, pinned, result);
        }
        if (!(result.getQueryModel() instanceof JdbcQueryModel pinnedModel)
                || pinnedModel.getDataSource() == null) {
            throw new IllegalStateException(
                    "timeWindow execution requires the request-pinned JDBC datasource");
        }
        DataSource executionDataSource = pinnedModel.getDataSource();
        var rows = executeSqlOnDataSource(sql.getSql(), sql.getParams(), executionDataSource);
        PagingResultImpl paging = new PagingResultImpl();
        paging.setItems(new ArrayList<>(rows));
        paging.setStart(request.getStart() == null ? 0 : request.getStart());
        paging.setLimit(request.getLimit() == null ? rows.size() : request.getLimit());
        paging.setTotal(-1);
        if (countSql != null) {
            var counts = executeSqlOnDataSource(countSql.getSql(), countSql.getParams(), executionDataSource);
            Number total = (Number) counts.get(0).values().iterator().next();
            paging.setTotal(total.longValue());
            result.getExtData().put("timeWindowTotalKnown", true);
        }
        return DbQueryResult.of(paging, null);
    }

    private com.foggyframework.dataset.model.engine.compose.ComposedSql compileTimeWindowPlan(
            com.foggyframework.dataset.model.engine.compose.plan.QueryPlan plan,
            SemanticRequestContext requestContext,
            ModelResultContext terminalContext) {
        Map<String, Object> extData = terminalContext.getExtData();
        ModelResultContext.SecurityContext securityContext = requestContext.getSecurityContext();
        com.foggyframework.dataset.model.engine.compose.context.Principal principal =
                com.foggyframework.dataset.model.engine.compose.context.Principal.builder()
                        .userId(
                                securityContext != null && securityContext.getUserId() != null
                                        ? securityContext.getUserId()
                                        : "system")
                        .deptId(securityContext != null ? securityContext.getDeptId() : null)
                        .tenantId(securityContext != null ? securityContext.getTenantId() : null)
                        .roles(securityContext != null ? securityContext.getRoles() : null)
                        .authorizationHint(requestContext.getAuthorization())
                        .build();
        com.foggyframework.dataset.model.engine.compose.context.ComposeQueryContext composeContext =
                com.foggyframework.dataset.model.engine.compose.context.ComposeQueryContext.builder()
                        .principal(principal)
                        .requestContext(requestContext)
                        .namespace(requestContext.getNamespace())
                        .authorityResolver(req -> {
                            Map<String, com.foggyframework.dataset.model.engine.compose.security.ModelBinding> bindings = new HashMap<>();
                            for (String m : req.modelNames()) {
                                bindings.put(m, com.foggyframework.dataset.model.engine.compose.security.ModelBinding.builder().build());
                            }
                            return com.foggyframework.dataset.model.engine.compose.security.AuthorityResolution.builder()
                                    .bindings(bindings)
                                    .build();
                        })
                        .build();
        String dialect = extData != null && extData.containsKey("timeWindowDialect")
                ? (String) extData.get("timeWindowDialect")
                : "mysql";
        List<JdbcModelQueryEngine> leafEngines = new ArrayList<>();
        var composed = com.foggyframework.dataset.model.engine.compose.compilation.ComposeSqlCompiler.compilePlanToSql(
                plan,
                composeContext,
                com.foggyframework.dataset.model.engine.compose.compilation.ComposeSqlCompiler.CompileOptions.builder()
                        .planningPort(new com.foggyframework.dataset.model.semantic.port.ComposeSemanticPlanningPort() {
                            @Override
                            public com.foggyframework.dataset.model.semantic.port.ComposeSqlGeneration generateComposeSql(
                                    String model, SemanticQueryRequest request, SemanticRequestContext context) {
                                return prepareTimeWindowLeaf(model, request, context, leafEngines);
                            }
                            @Override
                            public java.util.Optional<String> resolveFieldSqlExpression(String model, String field, String namespace) {
                                return SemanticQueryServiceV3Impl.this.resolveFieldSqlExpression(model, field, namespace);
                            }
                        })
                        .dialect(dialect)
                        .build());
        if (!(terminalContext.getQueryModel()
                instanceof com.foggyframework.dataset.model.engine.query_model.JdbcQueryModelImpl jdbc)
                || leafEngines.isEmpty()) {
            throw new IllegalArgumentException(
                    "COMPOSE_EXECUTION_GOVERNANCE_UNPROVEN: timeWindow requires its pinned JDBC model");
        }
        jdbc.prepareComposedSql(requestContext.getExecutionBundlesContext() != null
                        ? requestContext.getExecutionBundlesContext() : systemBundlesContext, terminalContext,
                leafEngines.get(0), composed.getSql(), composed.getParams());
        return composed;
    }

    private com.foggyframework.dataset.model.semantic.port.ComposeSqlGeneration prepareTimeWindowLeaf(
            String model, SemanticQueryRequest request, SemanticRequestContext context,
            List<JdbcModelQueryEngine> leafEngines) {
        QueryContextV3 queryContext = new QueryContextV3();
        queryContext.model = model;
        queryContext.originalRequest = request;
        var jdbcRequest = buildJdbcRequest(model, request, queryContext, context.getNamespace(), context);
        var result = buildSemanticResultContext(jdbcRequest, request, context);
        result.setCacheConfig(ModelResultContext.QueryCacheConfig.disabled());
        // Time-window leaves are Compose relations, including when entered through
        // an ordinary semantic query. Use the same pure admission boundary as a
        // script base: managed-relation beforeExecute hooks can rewrite SQL or
        // omit NORMAL_QUERY-only authorization/result processing.
        var generated = queryFacade.buildComposeSqlOnly(result);
        if (generated == null || generated.getQueryEngine() == null) {
            throw new IllegalArgumentException(
                    "TIMEWINDOW_BASE_PREPARATION_UNSUPPORTED: governed relation required");
        }
        leafEngines.add(generated.getQueryEngine());
        var stages = generated.getCteStages().stream()
                .map(stage -> new com.foggyframework.dataset.model.semantic.port.ComposeSqlGeneration.CteStage(
                        stage.alias(), stage.sql(), stage.params())).toList();
        var columns = generated.getQueryEngine().getJdbcQuery().getSelect().getColumns().stream()
                .map(column -> column.getAlias()).toList();
        return new com.foggyframework.dataset.model.semantic.port.ComposeSqlGeneration(
                generated.getSql(), generated.getParams(), stages, generated.getDiagnostics(), columns);
    }

    private SemanticQueryResponse validateQueryInternal(String model, SemanticQueryRequest request,
                                                        SemanticRequestContext requestContext) {
        if (request.isPivotMode()) {
            return getPivotPipeline().validate(model, request, requestContext);
        }
        String namespace = requestContext != null ? requestContext.getNamespace() : null;
        if (queryFacade == null) {
            return validateQueryInternalLegacy(model, request, namespace);
        }
        if (request.getColumns() == null || request.getColumns().isEmpty()) {
            throw RX.throwB("请指定查询字段");
        }
        validateTimeWindowResultStageBoundary(request);

        QueryModel queryModel = resolveQueryModel(
                model, namespace, requestContext);
        if (queryModel == null) {
            throw RX.throwB("模型不存在: " + model);
        }

        QueryContextV3 context = new QueryContextV3();
        context.model = model;
        context.originalRequest = request;

        PagingRequest<DbQueryRequestDef> jdbcRequest = buildJdbcRequest(
                model, request, context, namespace, requestContext);
        addRawMeasureSelectionWarnings(
                jdbcRequest.getParam().getColumns(),
                jdbcRequest.getParam().getGroupBy() != null && !jdbcRequest.getParam().getGroupBy().isEmpty(),
                queryModel,
                context.warnings);
        ModelResultContext resultContext = buildSemanticResultContext(jdbcRequest, request, requestContext);
        resultContext.setPermissionAction(
                com.foggyframework.dataset.model.semantic.permission.PermissionAction.VALIDATE);
        queryFacade.buildSqlOnly(resultContext);

        if (resultContext.getExtData().get("timeWindowPlan")
                instanceof com.foggyframework.dataset.model.engine.compose.plan.QueryPlan plan) {
            compileTimeWindowPlan(plan, pinnedTimeWindowContext(requestContext, resultContext), resultContext);
        }

        if (resultContext.getExtData() != null
                && resultContext.getExtData().containsKey("engineWarnings")) {
            @SuppressWarnings("unchecked")
            List<String> engineWarnings =
                    (List<String>) resultContext.getExtData().get("engineWarnings");
            context.warnings.addAll(engineWarnings);
        }

        SemanticQueryResponse response = new SemanticQueryResponse();
        response.setWarnings(context.warnings.isEmpty() ? null : context.warnings);
        return response;
    }

    /**
     * 带命名空间的轻量验证查询。
     *
     * <p>仅用于没有注入 QueryFacade 的单元测试构造；生产路径走 validateQueryInternal
     * 并复用 beforeQuery + SQL 生成前置链路。</p>
     */
    private SemanticQueryResponse validateQueryInternalLegacy(String model, SemanticQueryRequest request,
                                                             String namespace) {
        SemanticQueryResponse response = new SemanticQueryResponse();

        // V3 的验证主要检查字段是否存在
        QueryModel queryModel = queryModelLoader.getJdbcQueryModel(model, namespace);
        if (queryModel == null) {
            throw RX.throwB("模型不存在: " + model);
        }

        List<String> warnings = new ArrayList<>();

        // 检查 columns 中的字段
        if (request.getColumns() != null) {
            for (String col : request.getColumns()) {
                DbQueryColumn queryColumn = queryModel.findJdbcQueryColumnByName(col, false);
                if (queryColumn == null) {
                    warnings.add("字段不存在: " + col);
                }
            }
        }
        if (request.getSlice() != null) {
            for (SemanticQueryRequest.SliceItem slice : request.getSlice()) {
                if (StringUtils.isEmpty(slice.getField())) {
                    throw RX.throwB(JsonUtils.toJson(slice) + "中的name字段不能为空");
                }
            }
        }
        if (request.getHaving() != null) {
            for (SemanticQueryRequest.SliceItem having : request.getHaving()) {
                if (!having._isLogicalGroup() && StringUtils.isEmpty(having.getField())) {
                    throw RX.throwB(JsonUtils.toJson(having) + "中的name字段不能为空");
                }
            }
        }
        if (request.getPostSlice() != null) {
            for (SemanticQueryRequest.SliceItem postSlice : request.getPostSlice()) {
                if (!postSlice._isLogicalGroup() && StringUtils.isEmpty(postSlice.getField())) {
                    throw RX.throwB(JsonUtils.toJson(postSlice) + "中的name字段不能为空");
                }
            }
        }

        // 检查 groupBy 和 columns 的对齐
        if (request.getGroupBy() != null && request.getColumns() != null) {
            Set<String> columnSet = new HashSet<>(request.getColumns());
            for (SemanticQueryRequest.GroupByItem item : request.getGroupBy()) {
                // 非度量字段（没有聚合类型）必须在 columns 中
                if ((item.getAgg() == null || item.getAgg().isEmpty())
                        && !columnSet.contains(item.getField())) {
                    warnings.add("groupBy 字段 " + item.getField() + " 必须出现在 columns 中");
                }
            }
        }
        addRawMeasureSelectionWarnings(
                request.getColumns(),
                request.getGroupBy() != null && !request.getGroupBy().isEmpty(),
                queryModel,
                warnings);
        validateOutputFormatting(request.getOutputFormatting(),
                request.getColumns() == null ? List.of() : request.getColumns());

        response.setWarnings(warnings.isEmpty() ? null : warnings);
        return response;
    }

    private void validateTimeWindowResultStageBoundary(SemanticQueryRequest request) {
        if (request == null || request.getTimeWindow() == null || request.getTimeWindow().isEmpty()) {
            return;
        }
        if (Boolean.TRUE.equals(request.getWithSubtotals())) {
            throw new IllegalArgumentException(
                    "TIMEWINDOW_SUBTOTAL_UNSUPPORTED: derived values have no additive subtotal"
                            + " contract");
        }
        if (request.getHaving() != null && !request.getHaving().isEmpty()) {
            throw RX.throwB(
                    "TIME_WINDOW_HAVING_UNSUPPORTED: timeWindow 模式不支持顶层 having。having 在 timeWindow"
                            + " 中存在基础聚合过滤与最终结果过滤的语义歧义；请使用普通 query_model having，或拆分为受治理的二阶段分析请求");
        }
        if (request.getPostAggregateCalculations() != null && !request.getPostAggregateCalculations().isEmpty()) {
            throw RX.throwB(
                    "TIME_WINDOW_RESULT_STAGE_UNSUPPORTED: timeWindow 模式不支持顶层"
                        + " postAggregateCalculations。timeWindow 已生成独立时间分析结果阶段；请使用 timeWindow 支持的"
                        + " calculatedFields 后置投影，或拆分为普通 query_model result-stage 请求");
        }
        if (request.getPostSlice() != null && !request.getPostSlice().isEmpty()) {
            throw RX.throwB(
                    "TIME_WINDOW_RESULT_STAGE_UNSUPPORTED: timeWindow 模式不支持顶层 postSlice。请先返回"
                            + " timeWindow 结果，再使用受治理的二阶段分析过滤，或拆分为普通 query_model result-stage 请求");
        }
    }

    private void addRawMeasureSelectionWarnings(List<String> columns, boolean hasGroupBy,
                                                QueryModel queryModel, List<String> warnings) {
        if (hasGroupBy || columns == null || columns.isEmpty() || queryModel == null || warnings == null) {
            return;
        }

        List<RawMeasureColumn> rawMeasures = new ArrayList<>();
        boolean hasDetailAnchor = false;
        for (String column : columns) {
            ColumnAliasParts parts;
            try {
                parts = AliasExtractor.extract(column);
            } catch (IllegalArgumentException e) {
                continue;
            }
            String expression = parts.expression();
            if (isAggregateExpression(expression)) {
                continue;
            }
            String rawField = simpleFieldReference(expression);
            if (rawField == null) {
                hasDetailAnchor = true;
                continue;
            }
            DbQueryColumn queryColumn = queryModel.findJdbcQueryColumnByName(rawField, false);
            if (queryColumn == null) {
                continue;
            }
            if (queryColumn.isMeasure()) {
                rawMeasures.add(new RawMeasureColumn(rawField, aggregationName(queryColumn)));
            } else {
                hasDetailAnchor = true;
            }
        }

        if (rawMeasures.isEmpty() || hasDetailAnchor) {
            return;
        }

        String rawFields = rawMeasures.stream()
                .map(RawMeasureColumn::field)
                .distinct()
                .collect(Collectors.joining(", "));
        String examples =
                rawMeasures.stream()
                        .map(
                                measure ->
                                        measure.aggregation()
                                                + "("
                                                + measure.field()
                                                + ") as "
                                                + measure.field())
                        .distinct()
                        .limit(3)
                        .collect(Collectors.joining(", "));
        warnings.add(
                RAW_MEASURE_SELECTION_WARNING_CODE
                        + ": columns ["
                        + rawFields
                        + "] are measure fields selected without groupBy or explicit aggregate"
                        + " expressions. Raw measure columns run as a detail query; use explicit"
                        + " aggregate expressions such as "
                        + examples
                        + ", or include a detail dimension/id column.");
    }

    private boolean isAggregateExpression(String expression) {
        String normalized = expression == null ? "" : expression.strip().toLowerCase(Locale.ROOT);
        int openParen = normalized.indexOf('(');
        if (openParen <= 0) {
            return false;
        }
        String functionName = normalized.substring(0, openParen).strip();
        if ("count".equals(functionName)) {
            return true;
        }
        return AGGREGATE_FUNCTIONS.contains(functionName);
    }

    private String simpleFieldReference(String expression) {
        if (expression == null) {
            return null;
        }
        String field = expression.strip();
        if (field.isEmpty()) {
            return null;
        }
        for (int i = 0; i < field.length(); i++) {
            char ch = field.charAt(i);
            boolean valid = Character.isLetterOrDigit(ch) || ch == '_' || ch == '$';
            if (!valid) {
                return null;
            }
        }
        char first = field.charAt(0);
        return Character.isLetter(first) || first == '_' ? field : null;
    }

    private String aggregationName(DbQueryColumn queryColumn) {
        DbAggregation aggregation = queryColumn.getAggregation();
        if (aggregation == null) {
            return "sum";
        }
        return switch (aggregation) {
            case AVG -> "avg";
            case COUNT -> "count";
            case COUNT_DISTINCT -> "count_distinct";
            case GROUP_CONCAT -> "group_concat";
            case MAX -> "max";
            case MIN -> "min";
            case STDDEV_POP -> "stddev_pop";
            case STDDEV_SAMP -> "stddev_samp";
            case SUM -> "sum";
            case VAR_POP -> "var_pop";
            case VAR_SAMP -> "var_samp";
            case CUSTOM, NONE, PK, WINDOW -> "sum";
        };
    }

    private record RawMeasureColumn(String field, String aggregation) {
    }

    /**
     * 构建JDBC查询请求（V3版本：直接透传字段名）
     */
    private PagingRequest<DbQueryRequestDef> buildJdbcRequest(
            String model,
            SemanticQueryRequest request,
            QueryContextV3 context,
            String namespace,
            SemanticRequestContext requestContext
    ) {
        DbQueryRequestDef queryDef = new DbQueryRequestDef();
        queryDef.setQueryModel(model);
        queryDef.setReturnTotal(request.getReturnTotal());
        queryDef.setStrictColumns(true);
        queryDef.setDistinct(Boolean.TRUE.equals(request.getDistinct()));
        queryDef.setWithSubtotals(Boolean.TRUE.equals(request.getWithSubtotals()));
        queryDef.setExtData(request.getExtData() == null || request.getExtData().isEmpty()
                ? null
                : new HashMap<>(request.getExtData()));

        // 获取模型定义用于字段校验（带命名空间）
        QueryModel queryModel = resolveQueryModel(model, namespace, requestContext);

        // --- Case-insensitive canonical field resolution ---
        if (CaseInsensitiveFieldResolver.isEnabled() && queryModel != null) {
            Set<String> fieldNames = new LinkedHashSet<>();
            for (DbQueryColumn col : queryModel.getJdbcQueryColumns()) {
                if (col.getName() != null) {
                    fieldNames.add(col.getName());
                }
            }
            for (CalculatedFieldDef calc : queryModel.getPredefinedCalculatedFields()) {
                if (calc.getName() != null) {
                    fieldNames.add(calc.getName());
                }
            }
            if (request.getCalculatedFields() != null) {
                for (CalculatedFieldDef calc : request.getCalculatedFields()) {
                    if (calc.getName() != null) {
                        fieldNames.add(calc.getName());
                    }
                }
            }
            if (request.getPostAggregateCalculations() != null) {
                for (var calc : request.getPostAggregateCalculations()) {
                    if (calc.getName() != null) {
                        fieldNames.add(calc.getName());
                    }
                }
            }
            if (request.getColumns() != null) {
                for (String column : request.getColumns()) {
                    String outputName = outputName(column);
                    if (outputName != null) {
                        fieldNames.add(outputName);
                    }
                }
            }
            CaseInsensitiveFieldResolver ciResolver = new CaseInsensitiveFieldResolver(fieldNames);
            resolveRequestFieldsCaseInsensitive(request, ciResolver);
        }

        // 复制 columns 和 groupBy 以便修改
        List<String> columns = new ArrayList<>(request.getColumns());
        List<SemanticQueryRequest.GroupByItem> groupByItems = request.getGroupBy() != null
                ? new ArrayList<>(request.getGroupBy())
                : null;

        // 自动对齐 columns 和 groupBy 中的维度字段
        if (groupByItems != null && !groupByItems.isEmpty()) {
            alignColumnsAndGroupBy(columns, groupByItems, queryModel, context);

            // 校验 groupBy 中的非度量字段必须在 columns 中
            validateGroupByFieldsInColumns(groupByItems, columns);
        }

        queryDef.setColumns(columns);
        context.outputFormattingByField = validateOutputFormatting(request.getOutputFormatting(), columns);
        queryDef.setCalculatedFields(request.getCalculatedFields() == null
                ? null
                : new ArrayList<>(request.getCalculatedFields()));
        queryDef.setPostAggregateCalculations(request.getPostAggregateCalculations() == null
                ? null
                : new ArrayList<>(request.getPostAggregateCalculations()));

        // 转换过滤条件（V3：字段名直接使用）
        if (request.getSlice() != null) {
            queryDef.setSlice(SemanticRequestNormalizer.toJdbcSlices(request.getSlice()));
        }
        if (request.getHaving() != null) {
            queryDef.setHaving(SemanticRequestNormalizer.toJdbcSlices(request.getHaving()));
        }
        if (request.getPostSlice() != null) {
            queryDef.setPostSlice(SemanticRequestNormalizer.toJdbcSlices(request.getPostSlice()));
        }

        // 转换分组（V3：字段名直接使用）
        if (groupByItems != null) {
            List<GroupRequestDef> jdbcGroupBy = groupByItems.stream()
                    .map(item -> {
                        GroupRequestDef group = new GroupRequestDef();
                        group.setField(item.getField());
                        group.setAgg(item.getAgg());
                        return group;
                    })
                    .collect(Collectors.toList());
            queryDef.setGroupBy(jdbcGroupBy);
        }

        // 转换排序（V3：对维度字段自动补充后缀）
        if (request.getOrderBy() != null) {
            List<OrderRequestDef> jdbcOrderBy = request.getOrderBy().stream()
                    .map(item -> {
                        OrderRequestDef order = new OrderRequestDef();
                        String field = normalizeOrderByField(item.getField(), queryModel, context);
                        order.setField(field);
                        order.setDir(item.getDir());
                        order.setNullFirst(Boolean.TRUE.equals(item.getNullFirst()));
                        order.setNullLast(Boolean.TRUE.equals(item.getNullLast()));
                        return order;
                    })
                    .collect(Collectors.toList());
            queryDef.setOrderBy(jdbcOrderBy);
        }

        PagingRequest<DbQueryRequestDef> pagingRequest = new PagingRequest<>();
        pagingRequest.setParam(queryDef);

        if (request.getStart() != null) {
            pagingRequest.setStart(request.getStart());
        }
        if (request.getLimit() != null) {
            pagingRequest.setPageSize(request.getLimit());
        }

        return pagingRequest;
    }

    private QueryModel resolveQueryModel(
            String model,
            String namespace,
            SemanticRequestContext requestContext
    ) {
        CatalogResolution<QueryModel> pinned = requestContext == null
                ? null
                : requestContext.getCatalogResolution();
        if (pinned == null) {
            return queryModelLoader.getJdbcQueryModel(model, namespace);
        }
        if (!pinned.canonicalName().equals(model)) {
            throw new IllegalStateException(
                    "CANDIDATE_MODEL_MISMATCH: requested model does not match "
                            + "the request-local catalog resolution");
        }
        String canonicalNamespace = CatalogIdentity.canonicalNamespace(namespace);
        if (!canonicalNamespace.equals(pinned.catalogIdentity().namespace())) {
            throw new IllegalStateException(
                    "CANDIDATE_NAMESPACE_MISMATCH: request-local catalog resolution "
                            + "belongs to another namespace");
        }
        return pinned.model();
    }

    /**
     * 构建响应
     */
    private SemanticQueryResponse buildResponse(DbQueryRequestDef request, PagingResultImpl queryResult,
                                                QueryContextV3 context, QueryModel queryModel) {
        SemanticQueryResponse response = new SemanticQueryResponse();

        // 转换数据项
        int returnedCount = 0;
        if (queryResult.getItems() != null) {
            List<Map<String, Object>> items = new ArrayList<>();
            for (Object row : queryResult.getItems()) {
                if (row instanceof Map) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> item = (Map<String, Object>) row;
                    items.add(item);
                } else {
                    Map<String, Object> item = new HashMap<>();
                    item.put("data", row);
                    items.add(item);
                }
            }
            response.setItems(items);
            returnedCount = SubtotalStep.dataRowCount(request, items);
        }

        // 获取实际使用的分页参数
        int actualStart = queryResult.getStart();
        int actualLimit = queryResult.getLimit();
        Long totalCount = request.isReturnTotal() || queryResult.getTotal() > 0
                || (context.originalRequest != null && context.originalRequest.getTimeWindow() != null
                    && Boolean.TRUE.equals(context.originalRequest.getReturnTotal()))
                ? queryResult.getTotal() : null;

        // 判断是否有更多数据
        boolean hasMore;
        if (actualLimit <= 0) {
            hasMore = false;
        } else if (totalCount != null) {
            // 有总数时，精确判断
            hasMore = ((long) actualStart + returnedCount) < totalCount;
        } else {
            // 无总数时，根据返回条数判断（返回条数等于 limit 说明可能有更多）
            hasMore = returnedCount > 0 && returnedCount >= actualLimit;
        }

        // 构建分页信息
        SemanticQueryResponse.PaginationInfo pagination = new SemanticQueryResponse.PaginationInfo();
        pagination.setStart(actualStart);
        pagination.setLimit(actualLimit);
        pagination.setReturned(returnedCount);
        pagination.setTotalCount(totalCount);
        pagination.setHasMore(hasMore);
        pagination.setRangeDescription(buildRangeDescription(actualStart, returnedCount,actualLimit, totalCount, hasMore));
        response.setPagination(pagination);

        // Zero and negative limits can request just the totals. An empty detail list
        // in that mode is not evidence of an empty result or an out-of-range page.
        if (returnedCount == 0 && (actualLimit > 0 || Long.valueOf(0).equals(totalCount))) {
            SemanticQueryResponse.SemanticInfo semantic = new SemanticQueryResponse.SemanticInfo();
            semantic.setEmptyResult(true);
            // An empty noninitial page alone cannot establish that no rows match.
            boolean outsidePage = actualStart > 0 && (totalCount == null || totalCount > 0);
            semantic.setEmptyReason(outsidePage ? "PAGE_OUT_OF_RANGE" : "NO_MATCHING_ROWS");
            semantic.setShouldAnswerDirectly(!outsidePage);
            response.setSemantic(semantic);
        }

        // 设置分页信息（保留原有字段以保持兼容性）
        response.setTotal(queryResult.getTotal());
        response.setHasNext(hasMore);
        response.setTotalData(queryResult.getTotalData());

        // 设置警告信息（合并语义层 warnings + 引擎层 engineWarnings）
        if (context.extData != null && context.extData.containsKey("engineWarnings")) {
            @SuppressWarnings("unchecked")
            List<String> engineWarnings = (List<String>) context.extData.get("engineWarnings");
            context.warnings.addAll(engineWarnings);
        }
        response.setWarnings(context.warnings.isEmpty() ? null : context.warnings);

        // 构建 Schema 信息（包含 summary）
        response.setSchema(
                buildSchemaInfo(
                        queryModel,
                        request,
                        queryResult,
                        context.outputFormattingByField,
                        context.boundGroups,
                        context.boundAggregate,
                        context.extData == null
                                ? null
                                : (String) context.extData.get("timeWindowDateAxis")));

        // 设置数据截断信息（如果存在）
        if (context.extData != null && context.extData.containsKey("truncationInfo")) {
            @SuppressWarnings("unchecked")
            Map<String, Object> truncationInfo =
                    (Map<String, Object>) context.extData.get("truncationInfo");
            response.setTruncationInfo(truncationInfo);
        }

        return response;
    }

    /**
     * 构建数据范围描述（人类可读）
     */
    private String buildRangeDescription(int start, int returned,int actualLimit, Long totalCount, boolean hasMore) {
        if (returned == 0) {
            if (actualLimit <= 0 && !Long.valueOf(0).equals(totalCount)) {
                return totalCount == null ? "未请求明细" : "未请求明细，共 " + totalCount + " 条";
            }
            if (start > 0 && (totalCount == null || totalCount > 0)) {
                return totalCount == null ? "当前页无数据" : "当前页无数据，共 " + totalCount + " 条";
            }
            return "无数据";
        }

        int from = start + 1;
        int to = start + returned;

        StringBuilder sb = new StringBuilder();
        sb.append("显示第 ").append(from).append("-").append(to).append(" 条");

        if (totalCount != null && totalCount > 0) {
            sb.append("，共 ").append(totalCount).append(" 条");
        } else if (hasMore) {
            if(returned == actualLimit) {
                sb.append("，可能还有更多数据");
            }else{
                sb.append("，还有更多数据");
            }
        }

        return sb.toString();
    }

    /**
     * 构建结果集 Schema 信息（含 Markdown summary）
     */
    private Map<String, SemanticQueryResponse.SchemaInfo.DisplayFormat> validateOutputFormatting(
            List<SemanticQueryRequest.OutputFormattingItem> outputFormatting,
            List<String> outputColumns) {
        if (outputFormatting == null || outputFormatting.isEmpty()) {
            return Map.of();
        }

        Set<String> outputNames = outputFieldNames(outputColumns);
        Map<String, SemanticQueryResponse.SchemaInfo.DisplayFormat> result = new LinkedHashMap<>();
        for (SemanticQueryRequest.OutputFormattingItem item : outputFormatting) {
            if (item == null) {
                throw RX.throwB(
                        "OUTPUT_FORMATTING_INVALID: outputFormatting item must not be null");
            }
            String field = item.getField() == null ? null : item.getField().trim();
            if (StringUtils.isEmpty(field)) {
                throw RX.throwB(
                        "OUTPUT_FORMATTING_INVALID: outputFormatting.field must be provided");
            }
            if (!outputNames.contains(field)) {
                throw RX.throwB("OUTPUT_FORMATTING_FIELD_NOT_IN_OUTPUT_SCHEMA: field '" + field
                        + "' is not present in final output columns");
            }
            String scope = item.getScope() == null ? null : item.getScope().trim().toLowerCase(Locale.ROOT);
            if (!"display_only".equals(scope)) {
                throw RX.throwB(
                        "OUTPUT_FORMATTING_SCOPE_UNSUPPORTED: outputFormatting.scope must be"
                                + " display_only");
            }
            String kind = item.getKind() == null ? null : item.getKind().trim().toLowerCase(Locale.ROOT);
            if (!"decimal".equals(kind)) {
                throw RX.throwB(
                        "OUTPUT_FORMATTING_KIND_UNSUPPORTED: outputFormatting.kind must be"
                                + " decimal");
            }
            Integer scale = item.getScale();
            if (scale == null || scale < 0 || scale > 6) {
                throw RX.throwB(
                        "OUTPUT_FORMATTING_SCALE_INVALID: decimal scale must be between 0 and 6");
            }
            String mode = normalizeDisplayRoundingMode(item.getMode());
            if (result.containsKey(field)) {
                throw RX.throwB(
                        "OUTPUT_FORMATTING_DUPLICATE_FIELD: duplicate display format for field '"
                                + field
                                + "'");
            }
            SemanticQueryResponse.SchemaInfo.DisplayFormat displayFormat =
                    new SemanticQueryResponse.SchemaInfo.DisplayFormat();
            displayFormat.setKind(kind);
            displayFormat.setScale(scale);
            displayFormat.setMode(mode);
            displayFormat.setScope(scope);
            result.put(field, displayFormat);
        }
        return result;
    }

    private Set<String> outputFieldNames(List<String> outputColumns) {
        Set<String> names = new LinkedHashSet<>();
        if (outputColumns == null) {
            return names;
        }
        for (String column : outputColumns) {
            if (StringUtils.isEmpty(column)) {
                continue;
            }
            names.add(column.trim());
            names.add(outputName(column));
        }
        return names;
    }

    private String normalizeDisplayRoundingMode(String mode) {
        if (StringUtils.isEmpty(mode)) {
            return null;
        }
        String normalized = mode.trim().toUpperCase(Locale.ROOT);
        try {
            java.math.RoundingMode.valueOf(normalized);
            return normalized;
        } catch (IllegalArgumentException ex) {
            throw RX.throwB(
                    "OUTPUT_FORMATTING_MODE_UNSUPPORTED: unsupported rounding mode '" + mode + "'");
        }
    }

    private SemanticQueryResponse.SchemaInfo.DisplayFormat findDisplayFormat(
            String columnName,
            Map<String, SemanticQueryResponse.SchemaInfo.DisplayFormat> outputFormattingByField) {
        if (outputFormattingByField == null || outputFormattingByField.isEmpty() || StringUtils.isEmpty(columnName)) {
            return null;
        }
        SemanticQueryResponse.SchemaInfo.DisplayFormat direct = outputFormattingByField.get(columnName.trim());
        if (direct != null) {
            return direct;
        }
        return outputFormattingByField.get(outputName(columnName));
    }

    private String outputName(String column) {
        try {
            return AliasExtractor.extract(column).outputName();
        } catch (RuntimeException ex) {
            return column == null ? null : column.trim();
        }
    }

    private SemanticQueryResponse.SchemaInfo buildSchemaInfo(QueryModel queryModel,
                                                             DbQueryRequestDef request,
                                                             PagingResultImpl queryResult,
                                                             Map<String, SemanticQueryResponse.SchemaInfo.DisplayFormat> outputFormattingByField,
                                                             List<com.foggyframework.dataset.model.impl.query.DbQueryGroupColumnImpl> boundGroups,
                                                             boolean boundAggregate, String timeWindowDateAxis) {
        SemanticQueryResponse.SchemaInfo schemaInfo = new SemanticQueryResponse.SchemaInfo();
        List<SemanticQueryResponse.SchemaInfo.ColumnDef> columnDefs = new ArrayList<>();

        List<String> columns = request.getColumns();
        if (columns != null && queryModel != null) {
            for (String columnName : columns) {
                DbQueryColumn queryColumn = queryModel.findJdbcQueryColumnByName(columnName, false);

                SemanticQueryResponse.SchemaInfo.ColumnDef columnDef =
                        new SemanticQueryResponse.SchemaInfo.ColumnDef();
                String outputName = com.foggyframework.dataset.model.impl.query.QueryFieldBindings.outputName(queryModel, columnName, request.getCalculatedFields());
                columnDef.setName(outputName);
                if (!columnName.equals(outputName)) columnDef.setQueryName(columnName);

                if (queryColumn != null) {
                    columnDef.setTitle(queryColumn.getCaption());
                    columnDef.setDataType(queryColumn.getType());
                }
                if (timeWindowDateAxis != null && timeWindowDateAxis.equals(AliasExtractor.extract(columnName).expression()))
                    columnDef.setDataType(com.foggyframework.dataset.model.spi.DbColumnType.DAY);
                SemanticQueryResponse.SchemaInfo.DisplayFormat displayFormat =
                        findDisplayFormat(columnName, outputFormattingByField);
                if (displayFormat != null) {
                    columnDef.setDisplayFormat(displayFormat);
                }

                columnDefs.add(columnDef);
            }
        }

        schemaInfo.setColumns(columnDefs);

        // 生成 Markdown summary
        schemaInfo.setSummary(buildSchemaSummary(columnDefs, request, queryResult, boundGroups, boundAggregate));

        return schemaInfo;
    }

    /**
     * 生成 Markdown 格式的结果摘要（仅聚合查询时生成）
     */
    private String buildSchemaSummary(List<SemanticQueryResponse.SchemaInfo.ColumnDef> columnDefs,
                                      DbQueryRequestDef request,
                                      PagingResultImpl queryResult,
                                      List<com.foggyframework.dataset.model.impl.query.DbQueryGroupColumnImpl> boundGroups, boolean boundAggregate) {
        List<GroupRequestDef> groupBy = request.getGroupBy();

        // Detail and deferred queries without bound grouping information have no aggregate summary.
        if (boundGroups == null) return null;
        boolean hasBoundGroups = boundGroups.stream().anyMatch(group -> group.getAggColumn().getGroupByName() != null);
        if (!hasBoundGroups && !boundAggregate) return null;

        StringBuilder sb = new StringBuilder();

        // 提取分组维度和度量指标
        List<String> dimensions = new ArrayList<>();
        List<String> measures = new ArrayList<>();

        Set<String> groupByNames = new LinkedHashSet<>();
        // Use the exact grouping predicate used by SimpleSqlJdbcQueryVisitor.
        // A ratio with multiple aggregates has no single agg type, but is not a dimension.
        for (var group : boundGroups == null ? List.<com.foggyframework.dataset.model.impl.query.DbQueryGroupColumnImpl>of() : boundGroups) {
            if (group.getAggColumn().getGroupByName() != null) {
                groupByNames.add(group.getAggColumn().getAlias());
            }
        }

        for (SemanticQueryResponse.SchemaInfo.ColumnDef col : columnDefs) {
            String queryName = col.getQueryName() != null ? col.getQueryName() : col.getName();
            if (groupByNames.contains(col.getName())) {
                dimensions.add(col.getTitle() != null ? col.getTitle() : queryName);
            } else {
                // 找到对应的聚合类型
                String aggType = findAggregationType(queryName, groupBy);
                if (aggType != null) {
                    measures.add(col.getTitle() != null
                            ? col.getTitle() + "(" + translateAggType(aggType) + ")"
                            : queryName);
                } else {
                    measures.add(col.getTitle() != null ? col.getTitle() : queryName);
                }
            }
        }

        // GROUP BY inputs need not be projected (e.g. SELECT COUNT(*) GROUP BY category).
        for (String grouped : groupByNames) {
            if (columnDefs.stream().noneMatch(col -> grouped.equals(col.getName()))) dimensions.add(grouped);
        }

        // 构建摘要
        if (!dimensions.isEmpty() && !measures.isEmpty()) {
            sb.append("按 ").append(String.join("、", dimensions)).append(" 分组");
            sb.append("，统计 ").append(String.join("、", measures));
        } else if (!dimensions.isEmpty()) {
            sb.append("按 ").append(String.join("、", dimensions)).append(" 分组");
        }

        if (dimensions.isEmpty() && !measures.isEmpty()) {
            sb.append("整体汇总，统计 ").append(String.join("、", measures));
        }

        // 添加数据量信息
        if (queryResult != null && queryResult.getItems() != null) {
            int rowCount = SubtotalStep.dataRowCount(request, queryResult.getItems());
            sb.append("，返回 ").append(rowCount).append(" 条数据");
            if (queryResult.getTotal() > rowCount) {
                sb.append("（共 ").append(queryResult.getTotal()).append(" 条）");
            }
        }

        return sb.length() > 0 ? sb.toString() : null;
    }

    /**
     * 查找列的聚合类型
     */
    private String findAggregationType(String columnName, List<GroupRequestDef> groupBy) {
        if (groupBy == null) return null;
        for (GroupRequestDef g : groupBy) {
            if (columnName.equals(g.getField()) && g.getAgg() != null && !g.getAgg().isEmpty()) {
                return g.getAgg();
            }
        }
        return null;
    }

    /**
     * 翻译聚合类型为中文
     */
    private String translateAggType(String aggType) {
        if (aggType == null) return "";
        return switch (aggType.toUpperCase()) {
            case "SUM" -> "求和";
            case "AVG" -> "平均";
            case "COUNT" -> "计数";
            case "MAX" -> "最大";
            case "MIN" -> "最小";
            default -> aggType;
        };
    }

    /**
     * 添加调试信息
     */
    private void addDebugInfo(SemanticQueryResponse response, QueryContextV3 context, long startTime,
                              DbQueryRequestDef normalizedRequest, DbQueryResult dbQueryResult) {
        SemanticQueryResponse.DebugInfo debugInfo = new SemanticQueryResponse.DebugInfo();
        debugInfo.setDurationMs(System.currentTimeMillis() - startTime);

        SemanticQueryResponse.DebugInfo.NormalizedRequest normalized = new SemanticQueryResponse.DebugInfo.NormalizedRequest();
        normalized.setSlice(toSemanticSliceItems(normalizedRequest.getSlice()));
        normalized.setHaving(toSemanticSliceItems(normalizedRequest.getHaving()));
        normalized.setGroupBy(toSemanticGroupByItems(normalizedRequest.getGroupBy()));
        normalized.setOrderBy(toSemanticOrderItems(normalizedRequest.getOrderBy()));
        debugInfo.setNormalized(normalized);

        if (dbQueryResult.getQueryEngine() instanceof JdbcModelQueryEngine queryEngine) {
            Map<String, Object> extra = new LinkedHashMap<>();
            extra.put("sql", normalizeDebugSql(queryEngine.getSql()));
            extra.put("aggSql", normalizeDebugSql(queryEngine.getAggSql()));
            extra.put("params", queryEngine.getValues());
            List<AggregateRelationDiagnostic> aggregateRelationDiagnostics =
                    collectAggregateRelationDiagnostics(queryEngine);
            if (!aggregateRelationDiagnostics.isEmpty()) {
                extra.put("aggregateRelationDiagnostics", aggregateRelationDiagnostics);
            }
            debugInfo.setExtra(extra);
        }

        response.setDebug(debugInfo);
    }

    private List<AggregateRelationDiagnostic> collectAggregateRelationDiagnostics(JdbcModelQueryEngine queryEngine) {
        QueryModel queryModel = queryEngine == null ? null : queryEngine.getJdbcQueryModel();
        if (queryModel == null || queryModel.getJdbcModelList() == null) {
            return List.of();
        }
        Set<AggregateRelationQueryObject> queryObjects = new LinkedHashSet<>();
        for (TableModel tableModel : queryModel.getJdbcModelList()) {
            collectAggregateRelationQueryObject(tableModel == null ? null : tableModel.getQueryObject(), queryObjects);
            if (tableModel == null || tableModel.getVisibleSelectColumns() == null) {
                continue;
            }
            for (DbColumn column : tableModel.getVisibleSelectColumns()) {
                collectAggregateRelationQueryObject(column == null ? null : column.getQueryObject(), queryObjects);
            }
        }
        return queryObjects.stream()
                .flatMap(queryObject -> queryObject.getAggregateRelationDiagnostics().stream())
                .collect(Collectors.toList());
    }

    private void collectAggregateRelationQueryObject(
            QueryObject queryObject,
            Set<AggregateRelationQueryObject> queryObjects) {
        if (queryObject instanceof AggregateRelationQueryObject aggregateRelationQueryObject) {
            queryObjects.add(aggregateRelationQueryObject);
            return;
        }
        AggregateRelationQueryObject aggregateRelationQueryObject =
                queryObject == null ? null : queryObject.getDecorate(AggregateRelationQueryObject.class);
        if (aggregateRelationQueryObject != null) {
            queryObjects.add(aggregateRelationQueryObject);
        }
    }

    private List<SemanticQueryRequest.SliceItem> toSemanticSliceItems(List<SliceRequestDef> slice) {
        if (slice == null) {
            return null;
        }
        return slice.stream().map(this::toSemanticSliceItem).collect(Collectors.toList());
    }

    private SemanticQueryRequest.SliceItem toSemanticSliceItem(CondRequestDef cond) {
        SemanticQueryRequest.SliceItem item = new SemanticQueryRequest.SliceItem();
        item.setField(cond.getField());
        item.setOp(cond.getOp());
        item.setValue(cond.getValue());

        if (cond.getOr() != null && !cond.getOr().isEmpty()) {
            item.setOr(cond.getOr().stream().map(this::toSemanticSliceItem).collect(Collectors.toList()));
        }
        if (cond.getAnd() != null && !cond.getAnd().isEmpty()) {
            item.setAnd(cond.getAnd().stream().map(this::toSemanticSliceItem).collect(Collectors.toList()));
        }
        return item;
    }

    private List<SemanticQueryRequest.GroupByItem> toSemanticGroupByItems(List<GroupRequestDef> groupBy) {
        if (groupBy == null) {
            return null;
        }
        return groupBy.stream()
                .map(item -> new SemanticQueryRequest.GroupByItem(item.getField(), item.getAgg()))
                .collect(Collectors.toList());
    }

    private List<SemanticQueryRequest.OrderItem> toSemanticOrderItems(List<OrderRequestDef> orderBy) {
        if (orderBy == null) {
            return null;
        }
        return orderBy.stream().map(item -> {
            SemanticQueryRequest.OrderItem orderItem = new SemanticQueryRequest.OrderItem();
            orderItem.setField(item.getField());
            orderItem.setDir(item.getDir());
            orderItem.setNullFirst(item.isNullFirst());
            orderItem.setNullLast(item.isNullLast());
            return orderItem;
        }).collect(Collectors.toList());
    }

    private String normalizeDebugSql(String sql) {
        if (sql == null) {
            return null;
        }
        return sql
                .replaceAll("(?i)\\bnot\\s+in\\s*\\(", "NOT IN (")
                .replaceAll("(?i)\\bin\\s*\\(", "IN (");
    }

    /**
     * 自动对齐 columns 和 groupBy 中的维度字段
     *
     * <p>当 columns 中有维度的 $caption 但 groupBy 中只有 $id（或反之），
     * 自动补全缺失的字段并添加警告信息。</p>
     *
     * @param columns      列列表（会被修改）
     * @param groupByItems 分组项列表（会被修改）
     * @param queryModel   查询模型
     * @param context      查询上下文（用于记录警告）
     */
    private void alignColumnsAndGroupBy(List<String> columns, List<SemanticQueryRequest.GroupByItem> groupByItems,
                                        QueryModel queryModel, QueryContextV3 context) {
        // 收集 columns 中的维度字段（按基础名分组）
        Map<String, Set<String>> columnDimensions = new HashMap<>();
        for (String col : columns) {
            if (col.contains("$")) {
                String baseName = col.substring(0, col.lastIndexOf('$'));
                String suffix = col.substring(col.lastIndexOf('$') + 1);
                columnDimensions.computeIfAbsent(baseName, k -> new HashSet<>()).add(suffix);
            }
        }

        // 收集 groupBy 中的非度量维度字段（按基础名分组）
        Map<String, Set<String>> groupByDimensions = new HashMap<>();
        for (SemanticQueryRequest.GroupByItem item : groupByItems) {
            // 跳过度量字段（有聚合类型的）
            if (item.getAgg() != null && !item.getAgg().isEmpty()) {
                continue;
            }
            String field = item.getField();
            if (field.contains("$")) {
                String baseName = field.substring(0, field.lastIndexOf('$'));
                String suffix = field.substring(field.lastIndexOf('$') + 1);
                groupByDimensions.computeIfAbsent(baseName, k -> new HashSet<>()).add(suffix);
            }
        }

        // 找出需要对齐的维度字段
        Set<String> allDimensionBases = new HashSet<>();
        allDimensionBases.addAll(columnDimensions.keySet());
        allDimensionBases.addAll(groupByDimensions.keySet());

        Set<String> columnsSet = new HashSet<>(columns);
        Set<String> groupByFieldSet = groupByItems.stream()
                .map(SemanticQueryRequest.GroupByItem::getField)
                .collect(Collectors.toSet());

        for (String baseName : allDimensionBases) {
            Set<String> colSuffixes = columnDimensions.getOrDefault(baseName, Collections.emptySet());
            Set<String> grpSuffixes = groupByDimensions.getOrDefault(baseName, Collections.emptySet());

            // columns 有 caption，检查是否需要补充 id 到 columns
            if (colSuffixes.contains("caption")
                    && grpSuffixes.contains("id")
                    && !colSuffixes.contains("id")) {
                String fieldToAdd = baseName + "$id";
                if (!columnsSet.contains(fieldToAdd) && queryModel.findJdbcQueryColumnByName(fieldToAdd, false) != null) {
                    columns.add(fieldToAdd);
                    columnsSet.add(fieldToAdd);
                    context.warnings.add("columns 自动补充字段 " + fieldToAdd + "（与 groupBy 对齐）");
                }
            }

            // columns 有 id，检查是否需要补充 caption 到 columns
            if (colSuffixes.contains("id")
                    && grpSuffixes.contains("caption")
                    && !colSuffixes.contains("caption")) {
                String fieldToAdd = baseName + "$caption";
                if (!columnsSet.contains(fieldToAdd) && queryModel.findJdbcQueryColumnByName(fieldToAdd, false) != null) {
                    columns.add(fieldToAdd);
                    columnsSet.add(fieldToAdd);
                    context.warnings.add("columns 自动补充字段 " + fieldToAdd + "（与 groupBy 对齐）");
                }
            }

            // groupBy 有 id，检查是否需要补充 caption 到 groupBy
            if (grpSuffixes.contains("id")
                    && colSuffixes.contains("caption")
                    && !grpSuffixes.contains("caption")) {
                String fieldToAdd = baseName + "$caption";
                if (!groupByFieldSet.contains(fieldToAdd) && queryModel.findJdbcQueryColumnByName(fieldToAdd, false) != null) {
                    SemanticQueryRequest.GroupByItem newItem = new SemanticQueryRequest.GroupByItem();
                    newItem.setField(fieldToAdd);
                    groupByItems.add(newItem);
                    groupByFieldSet.add(fieldToAdd);
                    context.warnings.add("groupBy 自动补充字段 " + fieldToAdd + "（与 columns 对齐）");
                }
            }

            // groupBy 有 caption，检查是否需要补充 id 到 groupBy
            if (grpSuffixes.contains("caption")
                    && colSuffixes.contains("id")
                    && !grpSuffixes.contains("id")) {
                String fieldToAdd = baseName + "$id";
                if (!groupByFieldSet.contains(fieldToAdd) && queryModel.findJdbcQueryColumnByName(fieldToAdd, false) != null) {
                    SemanticQueryRequest.GroupByItem newItem = new SemanticQueryRequest.GroupByItem();
                    newItem.setField(fieldToAdd);
                    groupByItems.add(newItem);
                    groupByFieldSet.add(fieldToAdd);
                    context.warnings.add("groupBy 自动补充字段 " + fieldToAdd + "（与 columns 对齐）");
                }
            }
        }
    }

    /**
     * 校验 groupBy 中的非度量字段必须在 columns 中
     *
     * @param groupByItems 分组项列表
     * @param columns      列列表
     */
    private void validateGroupByFieldsInColumns(List<SemanticQueryRequest.GroupByItem> groupByItems, List<String> columns) {
        Set<String> columnsSet = new HashSet<>(columns);

        // 解析 inline expression 的别名，加入 columnsSet
        // 例如 "YEAR(dateOrder) as year" → 将 "year" 加入集合
        for (String col : columns) {
            InlineExpressionParser.InlineExpression inlineExpr = InlineExpressionParser.parse(col);
            if (inlineExpr != null && inlineExpr.hasAlias()) {
                columnsSet.add(inlineExpr.getAlias());
            } else {
                // G5 v2-patch-2: 解析 plain alias "base AS alias"，将 base 字段名加入集合
                // 这样 groupBy 引用 base 字段时能通过校验（如 columns=[{field:'salesAmount',as:'revenue'}], groupBy=['salesAmount']）
                try {
                    ColumnAliasParts parts = AliasExtractor.extract(col);
                    if (parts.hasAlias()) {
                        columnsSet.add(parts.expression());  // base field name
                        columnsSet.add(parts.outputName());  // a plain alias is also a selected grouping key
                    }
                } catch (IllegalArgumentException ignored) {
                    // 解析失败 → 非 alias 列，忽略
                }
            }
        }

        // 收集 columns 中的维度基础名
        Set<String> columnBases = new HashSet<>();
        for (String col : columns) {
            if (col.contains("$")) {
                columnBases.add(col.substring(0, col.lastIndexOf('$')));
            }
        }

        for (SemanticQueryRequest.GroupByItem item : groupByItems) {
            // 跳过度量字段（有聚合类型的）
            if (item.getAgg() != null && !item.getAgg().isEmpty()) {
                continue;
            }

            String field = item.getField();

            // 检查字段是否在 columns 中
            if (!columnsSet.contains(field)) {
                // 检查是否是维度字段的变体（例如 columns 中有 product$caption，groupBy 中有 product$id）
                if (field.contains("$")) {
                    String baseName = field.substring(0, field.lastIndexOf('$'));
                    if (!columnBases.contains(baseName)) {
                        throw RX.throwB(
                                "groupBy 字段 " + field + " 必须出现在 columns 中（或 columns 中有其对应的维度字段）");
                    }
                } else {
                    // 非维度字段必须完全匹配
                    throw RX.throwB("groupBy 字段 " + field + " 必须出现在 columns 中");
                }
            }
        }
    }

    /**
     * 规范化 orderBy 字段名
     *
     * <p>对于没有后缀的维度字段，自动补充 $id 后缀</p>
     *
     * @param field      原始字段名
     * @param queryModel 查询模型
     * @param context    查询上下文（用于记录警告）
     * @return 规范化后的字段名
     */
    private String normalizeOrderByField(String field, QueryModel queryModel, QueryContextV3 context) {
        // 如果字段已有后缀，直接返回
        if (field.contains("$")) {
            return field;
        }

        // 检查是否是度量字段（直接存在于模型中）
        DbQueryColumn directColumn = queryModel.findJdbcQueryColumnByName(field, false);
        if (directColumn != null) {
            // 是度量字段，直接返回
            return field;
        }

        // 尝试补充 $id 后缀
        String fieldWithId = field + "$id";
        DbQueryColumn columnWithId = queryModel.findJdbcQueryColumnByName(fieldWithId, false);
        if (columnWithId != null) {
            context.warnings.add("orderBy 字段 " + field + " 自动补充为 " + fieldWithId);
            return fieldWithId;
        }

        // 尝试补充 $caption 后缀
        String fieldWithCaption = field + "$caption";
        DbQueryColumn columnWithCaption = queryModel.findJdbcQueryColumnByName(fieldWithCaption, false);
        if (columnWithCaption != null) {
            context.warnings.add("orderBy 字段 " + field + " 自动补充为 " + fieldWithCaption);
            return fieldWithCaption;
        }

        // 都找不到，返回原字段名，让底层报错
        return field;
    }

    /**
     * V3查询上下文
     */
    private static class QueryContextV3 {
        boolean boundAggregate;
        List<com.foggyframework.dataset.model.impl.query.DbQueryGroupColumnImpl> boundGroups;
        String model;
        SemanticQueryRequest originalRequest;
        Map<String, Object> extData = new HashMap<>();
        List<String> warnings = new ArrayList<>();
        Map<String, SemanticQueryResponse.SchemaInfo.DisplayFormat> outputFormattingByField = Map.of();
    }

    @Override
    public List<Map<String, Object>> executeBoundRollupSql(
            String sql,
            List<Object> params,
            String model,
            SemanticRequestContext context,
            QueryModel binding) {
        if (!(binding instanceof JdbcQueryModel jdbc) || jdbc.getDataSource() == null)
            throw new UnsupportedOperationException("Pinned JDBC rollup binding required");
        return executeSqlOnDataSource(sql, params, jdbc.getDataSource());
    }

    // ---- M7: raw-SQL execution for Compose Query ----

    @Override
    public List<Map<String, Object>> executeSql(String sql, List<Object> params, String routeModel) {
        return executeSql(sql, params, routeModel, currentComposeNamespace());
    }

    @Override
    public List<Map<String, Object>> executeSql(
            String sql, List<Object> params, String routeModel, String namespace) {
        DataSource executionDataSource = resolveRawSqlDataSource(routeModel, namespace);
        return executeSqlOnDataSource(sql, params, executionDataSource);
    }

    private List<Map<String, Object>> executeSqlOnDataSource(String sql, List<Object> params,
                                                           DataSource executionDataSource) {
        if (executionDataSource == null) {
            throw new RuntimeException(
                "executeSql failed: DataSource not injected into SemanticQueryServiceV3Impl;"
                + " host must configure a primary DataSource bean");
        }
        try {
            Object[] paramsArray = params == null ? new Object[0] : params.toArray(new Object[0]);
            return DataSourceQueryUtils.getDatasetTemplate(executionDataSource)
                    .getTemplate()
                    .queryForList(sql, paramsArray);
        } catch (Exception e) {
            throw new RuntimeException("executeSql failed: " + e.getMessage(), e);
        }
    }

    private DataSource resolveRawSqlDataSource(String routeModel, String namespace) {
        String effectiveNamespace = namespace == null ? "" : namespace.trim();
        if (routeModel == null || routeModel.isBlank()) {
            if (!effectiveNamespace.isEmpty()) {
                throw new IllegalArgumentException(
                        "executeSql route resolution failed: routeModel is required"
                                + " for namespace='"
                                + effectiveNamespace
                                + "'");
            }
            return dataSource;
        }
        try {
            if (queryModelLoader == null) {
                throw new IllegalStateException("QueryModelLoader is not configured");
            }
            QueryModel queryModel = queryModelLoader.getJdbcQueryModel(routeModel, effectiveNamespace);
            if (queryModel instanceof JdbcQueryModel jdbcQueryModel
                    && jdbcQueryModel.getDataSource() != null) {
                return jdbcQueryModel.getDataSource();
            }
            throw new IllegalStateException("Model did not resolve to a JDBC datasource");
        } catch (Exception e) {
            throw new IllegalStateException(
                    "executeSql route resolution failed: model='"
                            + routeModel
                            + "', namespace='"
                            + effectiveNamespace
                            + "': "
                            + e.getMessage(),
                    e);
        }
    }

    private static String currentComposeNamespace() {
        ComposeRuntimeBundle bundle = ComposeRuntimeHolder.currentBundle();
        return bundle != null && bundle.ctx() != null ? bundle.ctx().namespace() : null;
    }

    // ---- Case-insensitive field resolution helper ----

    /**
     * Resolve field names in the request to their canonical casing.
     * <p>
     * Mutates the request in-place: columns, slice/having field keys,
     * orderBy fields, and groupBy fields are resolved.
     * </p>
     */
    private static final java.util.regex.Pattern BARE_FIELD_RE =
            java.util.regex.Pattern.compile("^[A-Za-z_]\\w*(?:\\$\\w+)?$");

    private static final java.util.regex.Pattern BARE_ALIAS_RE =
            java.util.regex.Pattern.compile(
                    "^\\s*([A-Za-z_]\\w*(?:\\$\\w+)?)\\s+as\\s+([A-Za-z_]\\w*)\\s*$",
                    java.util.regex.Pattern.CASE_INSENSITIVE);

    private void resolveRequestFieldsCaseInsensitive(SemanticQueryRequest request,
                                                      CaseInsensitiveFieldResolver resolver) {
        // 1. columns (bare identifiers and bare aliases; skip expressions like "sum(amount) as x")
        if (request.getColumns() != null) {
            List<String> resolved = new ArrayList<>();
            for (String col : request.getColumns()) {
                if (col == null) {
                    resolved.add(null);
                    continue;
                }
                String trimmed = col.trim();
                java.util.regex.Matcher aliasMatch = BARE_ALIAS_RE.matcher(trimmed);
                if (BARE_FIELD_RE.matcher(trimmed).matches()) {
                    resolved.add(resolver.resolve(trimmed));
                } else if (aliasMatch.matches()) {
                    resolved.add(
                            resolver.resolve(aliasMatch.group(1)) + " AS " + aliasMatch.group(2));
                } else {
                    resolved.add(col);
                }
            }
            request.setColumns(resolved);
        }

        // 2. slice
        resolveSliceFieldNames(request.getSlice(), resolver);
        resolveSliceFieldNames(request.getHaving(), resolver);
        resolveSliceFieldNames(request.getPostSlice(), resolver);

        // 3. orderBy
        if (request.getOrderBy() != null) {
            for (SemanticQueryRequest.OrderItem item : request.getOrderBy()) {
                if (item.getField() != null) {
                    item.setField(resolver.resolve(item.getField()));
                }
            }
        }

        // 4. groupBy
        if (request.getGroupBy() != null) {
            for (SemanticQueryRequest.GroupByItem item : request.getGroupBy()) {
                if (item.getField() != null) {
                    item.setField(resolver.resolve(item.getField()));
                }
            }
        }

        if (request.getOutputFormatting() != null) {
            for (SemanticQueryRequest.OutputFormattingItem item : request.getOutputFormatting()) {
                if (item.getField() != null) {
                    item.setField(resolver.resolve(item.getField()));
                }
            }
        }
    }

    private void resolveSliceFieldNames(List<SemanticQueryRequest.SliceItem> items,
                                         CaseInsensitiveFieldResolver resolver) {
        if (items == null) return;
        for (SemanticQueryRequest.SliceItem item : items) {
            if (item.getField() != null) {
                item.setField(resolver.resolve(item.getField()));
            }
            if (item.getOr() != null) {
                resolveSliceFieldNames(item.getOr(), resolver);
            }
            if (item.getAnd() != null) {
                resolveSliceFieldNames(item.getAnd(), resolver);
            }
        }
    }
}
