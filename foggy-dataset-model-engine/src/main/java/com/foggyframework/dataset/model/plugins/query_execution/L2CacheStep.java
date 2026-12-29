package com.foggyframework.dataset.model.plugins.query_execution;

import com.foggyframework.dataset.model.plugins.cache.CacheResultSnapshot;
import com.foggyframework.dataset.model.plugins.result_set_filter.ModelResultContext;
import com.foggyframework.dataset.model.spi.NoOpQueryCacheProvider;
import com.foggyframework.dataset.model.spi.QueryCacheProvider;
import com.foggyframework.dataset.model.PagingResultImpl;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * L2 缓存步骤
 * <p>
 * 在 SQL 执行前检查 L2 缓存（SQL 级别），命中时跳过执行。
 * 在 SQL 执行后写入 L2 缓存。
 * </p>
 *
 * @author foggy-framework
 * @since 8.2.0
 */
@Slf4j
@Component
public class L2CacheStep implements QueryExecutionStep {

    /** Compose disables inner caches and executes the governed source relation. */
    @Override
    public boolean composeSqlOnlyIsSafe(QueryExecutionContext ctx) { return ctx != null; }

    private static final String LOOKUP_PAGING_SQL = L2CacheStep.class.getName() + ".lookupPagingSql";
    private static final String LOOKUP_PARAMS = L2CacheStep.class.getName() + ".lookupParams";

    private QueryCacheProvider queryCacheProvider = NoOpQueryCacheProvider.INSTANCE;

    @Autowired(required = false)
    public void setQueryCacheProvider(QueryCacheProvider queryCacheProvider) {
        if (queryCacheProvider != null) {
            this.queryCacheProvider = queryCacheProvider;
            log.info("L2CacheStep: QueryCacheProvider initialized: {}",
                    queryCacheProvider.getClass().getSimpleName());
        }
    }

    @Override
    public int order() {
        // Reserved terminal order: every SQL/parameter rewrite must complete before lookup.
        return Integer.MIN_VALUE;
    }

    @Override
    public boolean supports(QueryExecutionPhase phase, QueryExecutionContext ctx) {
        // A cached public row no longer carries its private SUM and COUNT.
        if (ctx != null && ctx.getQueryEngine() != null && ctx.getQueryEngine().hasSubtotalStates()) return false;
        // Prepare 阶段也可以读缓存（虽不短路但可记录命中状态），但不建议在此阶段执行 afterExecute（不写缓存）
        return phase == QueryExecutionPhase.NORMAL_QUERY || phase == QueryExecutionPhase.PREPARE_MANAGED_RELATION;
    }

    @Override
    public int beforeExecute(QueryExecutionContext ctx) {
        ModelResultContext modelCtx = ctx.getModelResultContext();

        // 检查是否启用 L2 缓存
        boolean l2Enabled = QueryCacheProvider.isL2Enabled(modelCtx);
        if (!l2Enabled) {
            return CONTINUE;
        }

        // 获取缓存提供者（优先从 context 获取，兼容旧逻辑）
        QueryCacheProvider cacheProvider = getCacheProvider(modelCtx);
        if (cacheProvider == null) {
            return CONTINUE;
        }

        String modelName = ctx.getModelName();
        String pagingSql = ctx.refreshPagingSql();
        List<?> params = cacheParams(ctx);
        ctx.setExtData(LOOKUP_PAGING_SQL, pagingSql);
        ctx.setExtData(LOOKUP_PARAMS, params == null ? null : new ArrayList<>(params));

        // 检查 L2 缓存
        PagingResultImpl cached = safeSnapshot(
                cacheProvider.checkL2Cache(modelName, pagingSql, params, modelCtx), "read");
        if (cached != null) {
            if (log.isDebugEnabled()) {
                log.debug("L2 cache HIT for model={}", modelName);
            }

            // 标记缓存命中
            QueryCacheProvider.markL2Hit(modelCtx);

            // 检查是否在 prepare 阶段禁用了短路
            if (ctx.getManagedRelationOptions() != null && ctx.getManagedRelationOptions().isDisableInnerCacheShortCircuit()) {
                if (log.isDebugEnabled()) {
                    log.debug("L2 cache short-circuit is disabled by ManagedRelationOptions for model={}", modelName);
                }
            } else {
                // 设置缓存结果并跳过执行
                ctx.setCachedResult(cached);
                ctx.setSkipExecution(true);
            }

            return CONTINUE;
        } else {
            if (log.isDebugEnabled()) {
                log.debug("L2 cache MISS for model={}", modelName);
            }
        }

        return CONTINUE;
    }

    @Override
    public int afterExecute(QueryExecutionPhase phase, QueryExecutionContext ctx) {
        if (phase == QueryExecutionPhase.PREPARE_MANAGED_RELATION) {
            return CONTINUE;
        }

        ModelResultContext modelCtx = ctx.getModelResultContext();

        // 检查是否启用 L2 缓存
        boolean l2Enabled = QueryCacheProvider.isL2Enabled(modelCtx);
        if (!l2Enabled) {
            return CONTINUE;
        }

        // 如果是缓存命中，不需要写入
        if (ctx.isSkipExecution()) {
            return CONTINUE;
        }

        // 获取缓存提供者
        QueryCacheProvider cacheProvider = getCacheProvider(modelCtx);
        if (cacheProvider == null) {
            return CONTINUE;
        }

        // 写入 L2 缓存
        PagingResultImpl result = ctx.getExecutionResult();
        if (result != null) {
            String modelName = ctx.getModelName();
            String pagingSql = ctx.getExtData(LOOKUP_PAGING_SQL);
            List<?> params = ctx.getExtData(LOOKUP_PARAMS);

            if (pagingSql == null) {
                log.warn("Skip L2 cache write for model={}: lookup identity is unavailable", modelName);
                return CONTINUE;
            }
            if (!Objects.equals(pagingSql, ctx.getPagingSql()) || !Objects.equals(params, cacheParams(ctx))) {
                log.warn("Skip L2 cache write for model={}: SQL identity changed after cache lookup", modelName);
                return CONTINUE;
            }

            PagingResultImpl snapshot = safeSnapshot(result, "write");
            if (snapshot == null) {
                return CONTINUE;
            }
            cacheProvider.writeL2Cache(modelName, pagingSql, params, snapshot, modelCtx);

            if (log.isDebugEnabled()) {
                log.debug("L2 cache WRITE for model={}", modelName);
            }
        }

        return CONTINUE;
    }

    // The cached page includes totalData. Two identical page SQL statements may use
    // different aggregate plans or bindings. Keep both sets of inputs separate.
    private static List<?> cacheParams(QueryExecutionContext ctx) {
        var model = ctx.getModelResultContext();
        if (model == null || model.getRequest() == null || model.getRequest().getParam() == null
                || !model.getRequest().getParam().isReturnTotal()) return ctx.getParams();
        boolean preAgg = ctx.getPreAggAggregateSql() != null;
        if (!preAgg && ctx.getQueryEngine() == null) return ctx.getParams();
        String sql = preAgg ? ctx.getPreAggAggregateSql() : ctx.getQueryEngine().getAggSql();
        List<?> values = preAgg ? ctx.getPreAggAggregateParams() : ctx.getQueryEngine().getAggValues();
        return java.util.Arrays.asList(ctx.getParams() == null ? null : new ArrayList<>(ctx.getParams()),
                sql, values == null ? null : new ArrayList<>(values));
    }

    /**
     * 获取缓存提供者
     * <p>
     * 优先从 ModelResultContext.cacheConfig 获取（新逻辑），
     * 兜底使用注入的 queryCacheProvider。
     * </p>
     */
    private QueryCacheProvider getCacheProvider(ModelResultContext modelCtx) {
        if (modelCtx != null && modelCtx.getCacheConfig() != null
                && modelCtx.getCacheConfig().getProvider() != null) {
            return modelCtx.getCacheConfig().getProvider();
        }
        return queryCacheProvider;
    }

    private PagingResultImpl safeSnapshot(PagingResultImpl source, String operation) {
        try {
            return CacheResultSnapshot.copy(source);
        } catch (CacheResultSnapshot.UnsafeCacheValueException e) {
            log.warn("Skip L2 cache {} because the result cannot be isolated: {}",
                    operation, e.getMessage());
            return null;
        }
    }
}
