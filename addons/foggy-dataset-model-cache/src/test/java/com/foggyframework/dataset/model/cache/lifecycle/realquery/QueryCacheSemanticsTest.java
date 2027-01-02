package com.foggyframework.dataset.model.cache.lifecycle.realquery;

import com.foggyframework.dataset.client.domain.PagingRequest;
import com.foggyframework.dataset.model.cache.provider.CaffeineQueryCacheProvider;
import com.foggyframework.dataset.model.cache.provider.RedisQueryCacheProvider;
import com.foggyframework.dataset.model.def.query.request.CalculatedFieldDef;
import com.foggyframework.dataset.model.def.query.request.DbQueryRequestDef;
import com.foggyframework.dataset.model.def.query.request.GroupRequestDef;
import com.foggyframework.dataset.model.def.query.request.OrderRequestDef;
import com.foggyframework.dataset.model.def.query.request.PostAggregateCalculationDef;
import com.foggyframework.dataset.model.def.query.request.SliceRequestDef;
import com.foggyframework.dataset.model.def.query.request.WindowOrderDef;
import com.foggyframework.dataset.model.engine.expression.QueryCalculationException;
import com.foggyframework.dataset.model.plugins.result_set_filter.ModelResultContext;
import com.foggyframework.dataset.model.semantic.domain.SemanticQueryRequest;
import com.foggyframework.dataset.model.semantic.domain.SemanticQueryResponse;
import com.foggyframework.dataset.model.semantic.domain.SemanticRequestContext;
import com.foggyframework.dataset.model.semantic.service.SemanticQueryServiceV3;
import com.foggyframework.dataset.model.service.AdvancedQueryFacade;
import com.foggyframework.dataset.model.spi.QueryCacheProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

/** Same production query paths for the default in-process backend and the Redis integration lane. */
@SpringBootTest(classes = {
        QueryCacheLifecycleRealQueryIT.CacheRealQueryApplication.class,
        QueryCacheLifecycleRealQueryIT.CacheRealQueryConfiguration.class
}, webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.datasource.url=jdbc:sqlite:file:cache-semantics?mode=memory&cache=shared",
        "spring.datasource.driver-class-name=org.sqlite.JDBC",
        "spring.sql.init.mode=never",
        "foggy.query-cache.enabled=true",
        "foggy.query-cache.caffeine.record-stats=true"
})
class QueryCacheSemanticsTest {
    private static final String MODEL = "CacheStockQuery";
    private static final String PROVIDER = System.getProperty("v933.cache.provider", "caffeine");

    @Autowired AdvancedQueryFacade facade;
    @Autowired SemanticQueryServiceV3 service;
    @Autowired QueryCacheProvider provider;

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry properties) {
        String prefix = "cache-semantics:" + UUID.randomUUID() + ":";
        properties.add("foggy.query-cache.key-prefix", () -> prefix);
        properties.add("foggy.query-cache.type", () -> PROVIDER);
        if ("redis".equals(PROVIDER)) {
            properties.add("spring.data.redis.host", () -> System.getProperty("v933.redis.host", "127.0.0.1"));
            properties.add("spring.data.redis.port", () -> Integer.getInteger("v933.redis.port"));
        }
    }

    @BeforeEach void isolate() {
        if ("redis".equals(PROVIDER)) assertInstanceOf(RedisQueryCacheProvider.class, provider);
        else assertInstanceOf(CaffeineQueryCacheProvider.class, provider);
        provider.evict(MODEL);
    }

    private DbQueryRequestDef request(String... fields) {
        var request = new DbQueryRequestDef();
        request.setQueryModel(MODEL);
        request.setColumns(new ArrayList<>(List.of(fields)));
        request.setReturnTotal(true);
        return request;
    }

    private ModelResultContext run(DbQueryRequestDef request, int start, int limit, boolean l1, boolean l2) {
        var paging = new PagingRequest<DbQueryRequestDef>();
        paging.setParam(request);
        paging.setStart(start);
        paging.setPageSize(limit);
        var ctx = new ModelResultContext(paging, null);
        ctx.setSecurityContext(ModelResultContext.SecurityContext.fromAuthorization("Bearer cache-test"));
        ctx.setCacheConfig(ModelResultContext.QueryCacheConfig.builder()
                .l1Enabled(l1).l2Enabled(l2).preAggEnabled(false).build());
        facade.queryModelResult(ctx);
        assertNotNull(ctx.getPagingResult());
        return ctx;
    }

    private void checkL1Change(DbQueryRequestDef first, int firstStart, Supplier<DbQueryRequestDef> second,
                               int start, int limit, int expectedRows) {
        run(first, firstStart, limit, true, false);
        var warm = run(second.get(), start, limit, true, false);
        var cold = run(second.get(), start, limit, false, false);
        assertEquals(expectedRows, cold.getPagingResult().getItems().size());
        assertEquals(cold.getPagingResult().getItems(), warm.getPagingResult().getItems());
        assertFalse(warm.getCacheConfig().isL1CacheHit());
        assertTrue(run(second.get(), start, limit, true, false).getCacheConfig().isL1CacheHit());
    }

    @ParameterizedTest @ValueSource(ints = {1, 3})
    void l1DistinguishesAlignedAndUnalignedOffsets(int start) {
        checkL1Change(request("id"), 0, () -> request("id"), start, 3, Math.min(3, 4 - start));
    }

    @Test void distinctChangesTheResult() {
        checkL1Change(request("warehouse"), 0, () -> {
            var r = request("warehouse");
            r.setDistinct(true);
            return r;
        }, 0, 10, 2);
    }

    private DbQueryRequestDef grouped(boolean filter) {
        var r = request("warehouse", "pieces");
        var group = new GroupRequestDef();
        group.setField("warehouse");
        r.setGroupBy(List.of(group));
        if (filter) r.setHaving(List.of(new SliceRequestDef("pieces", ">", 1)));
        return r;
    }

    @Test void havingChangesTheResult() {
        checkL1Change(grouped(false), 0, () -> grouped(true), 0, 10, 1);
    }

    private DbQueryRequestDef sorted(boolean first) {
        var r = request("id", "weight");
        var order = new OrderRequestDef();
        order.setField("weight");
        order.setDir("asc");
        order.setNullFirst(first);
        order.setNullLast(!first);
        r.setOrderBy(List.of(order));
        return r;
    }

    @Test void nullOrderingChangesTheFirstPage() {
        checkL1Change(sorted(true), 0, () -> sorted(false), 0, 1, 1);
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void totalFlagChangesBothCacheLayers(boolean l1) {
        var first = request("id", "pieces");
        first.setReturnTotal(false);
        run(first, 0, 2, l1, !l1);
        var second = run(request("id", "pieces"), 0, 2, l1, !l1);
        assertEquals(4L, second.getPagingResult().getTotal());
        assertEquals(3, ((Number) ((Map<?, ?>) second.getPagingResult().getTotalData()).get("pieces")).intValue());
        var hit = run(request("id", "pieces"), 0, 2, l1, !l1);
        assertTrue(l1 ? hit.getCacheConfig().isL1CacheHit() : hit.getCacheConfig().isL2CacheHit());
        assertEquals(4L, hit.getPagingResult().getTotal());
    }

    private SemanticQueryResponse semantic(boolean total) {
        var request = new SemanticQueryRequest();
        request.setColumns(new ArrayList<>(List.of("id", "pieces")));
        request.setLimit(2);
        request.setReturnTotal(total);
        return service.queryModel(MODEL, request, "execute", SemanticRequestContext.empty());
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void semanticTotalsAreIndependentOfRequestOrder(boolean total) {
        semantic(!total);
        var result = semantic(total);
        long hits = ((Number) provider.getStats().get("l2Hits")).longValue();
        var cached = semantic(total);
        assertEquals(hits + 1, ((Number) provider.getStats().get("l2Hits")).longValue());
        provider.evict(MODEL);
        var cold = semantic(total);
        assertEquals(total ? 4L : 0L, cold.getTotal());
        assertEquals(cold.getTotal(), result.getTotal());
        assertEquals(cold.getTotalData(), result.getTotalData());
        assertEquals(cold.getTotal(), cached.getTotal());
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void readsAndWritesUseTheSameL1Identity(boolean filtered) {
        for (int i = 0; i < 3; i++) {
            var r = request("warehouse", "pieces");
            if (filtered) r.setSlice(List.of(new SliceRequestDef("id", ">", 1)));
            var ctx = run(r, 0, 10, true, false);
            assertEquals(filtered ? 3 : 4, ctx.getPagingResult().getItems().size());
            assertEquals(i > 0, ctx.getCacheConfig().isL1CacheHit());
        }
    }

    private DbQueryRequestDef calculated(String expression) {
        var r = request("id", "scaled");
        r.setCalculatedFields(List.of(new CalculatedFieldDef("scaled", expression)));
        return r;
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void currentTimeMustNotComeFromEitherCacheLayer(boolean l1) {
        run(calculated("pieces + 1"), 0, 1, l1, !l1);
        var control = run(calculated("pieces + 1"), 0, 1, l1, !l1).getCacheConfig();
        assertTrue(l1 ? control.isL1CacheHit() : control.isL2CacheHit());

        for (int i = 0; i < 2; i++) {
            var query = run(calculated("NOW()"), 0, 1, l1, !l1);
            assertNotNull(((Map<?, ?>) query.getPagingResult().getItems().get(0)).get("scaled"));
            assertFalse(query.getCacheConfig().isL1CacheHit());
            assertFalse(query.getCacheConfig().isL2CacheHit());
        }
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void sqliteTimeNowMustNotComeFromCache(boolean l1) {
        assertClockBypassesCache("TIME('now')", l1);
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void sqliteTimeWithoutArgumentsMustNotComeFromCache(boolean l1) {
        assertClockBypassesCache("TIME()", l1);
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void fixedTimeMatchesColdQueryAndStaysCacheable(boolean l1) {
        var cold = run(calculated("TIME('12:34:56')"), 0, 1, false, false);
        run(calculated("TIME('12:34:56')"), 0, 1, l1, !l1);
        var warm = run(calculated("TIME('12:34:56')"), 0, 1, l1, !l1);
        assertEquals(cold.getPagingResult().getItems(), warm.getPagingResult().getItems());
        assertTrue(l1 ? warm.getCacheConfig().isL1CacheHit() : warm.getCacheConfig().isL2CacheHit());
    }

    private void assertClockBypassesCache(String expression, boolean l1) {
        run(calculated("pieces + 1"), 0, 1, l1, !l1);
        var control = run(calculated("pieces + 1"), 0, 1, l1, !l1).getCacheConfig();
        assertTrue(l1 ? control.isL1CacheHit() : control.isL2CacheHit());
        run(calculated(expression), 0, 1, l1, !l1);
        var next = run(calculated(expression), 0, 1, l1, !l1);
        assertNotNull(((Map<?, ?>) next.getPagingResult().getItems().get(0)).get("scaled"));
        assertFalse(next.getCacheConfig().isL1CacheHit(), expression);
        assertFalse(next.getCacheConfig().isL2CacheHit(), expression);
    }

    @Test void l1CanReuseDeterministicCalculatedFields() {
        var cold = run(calculated("pieces * 2"), 0, 10, true, false);
        var same = run(calculated("pieces * 2"), 0, 10, true, false);
        var changed = run(calculated("pieces * 3"), 0, 10, true, false);
        assertEquals(cold.getPagingResult().getItems(), same.getPagingResult().getItems());
        assertNotEquals(cold.getPagingResult().getItems(), changed.getPagingResult().getItems());
        assertFalse(changed.getCacheConfig().isL1CacheHit());
        assertTrue(same.getCacheConfig().isL1CacheHit(), "Identical calculated fields should hit L1");
    }

    private DbQueryRequestDef post(String kind) {
        var r = request("warehouse", "SUM(pieces) AS n");
        r.setPostAggregateCalculations(List.of(
                new PostAggregateCalculationDef("stat", kind, "n", "grandTotal", "value")));
        return r;
    }

    @Test void l1ReusesTheSamePostAggregateButDistinguishesKinds() {
        var first = run(post("rankByMeasure"), 0, 10, true, false);
        var changed = run(post("cumulativeSum"), 0, 10, true, false);
        var control = run(post("cumulativeSum"), 0, 10, false, false);
        assertNotEquals(control.getPagingResult().getItems(), first.getPagingResult().getItems());
        assertEquals(control.getPagingResult().getItems(), changed.getPagingResult().getItems());
        assertFalse(changed.getCacheConfig().isL1CacheHit());
        var same = run(post("cumulativeSum"), 0, 10, true, false);
        assertEquals(control.getPagingResult().getItems(), same.getPagingResult().getItems());
        assertTrue(same.getCacheConfig().isL1CacheHit(), "Repeated cumulative sum should hit L1");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void hiddenWindowInputIsNotExposedByTheResultCache(boolean l1) {
        Supplier<DbQueryRequestDef> query = () -> {
            var r = request("warehouse", "prev");
            var group = new GroupRequestDef();
            group.setField("warehouse");
            r.setGroupBy(List.of(group));
            var lag = new CalculatedFieldDef("prev", "LAG(n)");
            lag.setWindowOrderBy(List.of(new WindowOrderDef("warehouse", "asc")));
            r.setCalculatedFields(new ArrayList<>(List.of(new CalculatedFieldDef("n", "SUM(weight)"), lag)));
            return r;
        };
        var publicQuery = query.get();
        publicQuery.getColumns().add("n");
        var visible = run(publicQuery, 0, 10, l1, !l1);
        assertTrue(((Map<?, ?>) visible.getPagingResult().getItems().get(0)).containsKey("n"));
        var control = run(query.get(), 0, 10, false, false);
        var cold = run(query.get(), 0, 10, l1, !l1);
        var warm = run(query.get(), 0, 10, l1, !l1);
        for (var result : List.of(control, cold, warm)) {
            assertEquals(2L, result.getPagingResult().getTotal());
            assertFalse(((Map<?, ?>) result.getPagingResult().getTotalData()).containsKey("n"));
            for (Object item : result.getPagingResult().getItems()) {
                Map<?, ?> row = (Map<?, ?>) item;
                assertFalse(row.containsKey("n"));
                if ("B".equals(row.get("warehouse"))) assertEquals(32, ((Number) row.get("prev")).intValue());
                else assertNull(row.get("prev"));
            }
        }
        assertFalse(l1 ? cold.getCacheConfig().isL1CacheHit() : cold.getCacheConfig().isL2CacheHit());
        assertTrue(l1 ? warm.getCacheConfig().isL1CacheHit() : warm.getCacheConfig().isL2CacheHit());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void unusedSumPreservesDetailsOnColdAndWarmQueries(boolean l1) {
        Supplier<DbQueryRequestDef> query = () -> {
            var r = request("warehouse", "pieces");
            r.setCalculatedFields(List.of(new CalculatedFieldDef("unused", "SUM(weight)")));
            return r;
        };
        var detail = run(request("warehouse", "pieces"), 0, 10, false, false);
        var cold = run(query.get(), 0, 10, l1, !l1);
        var warm = run(query.get(), 0, 10, l1, !l1);
        for (var ctx : List.of(cold, warm)) {
            assertEquals(4L, ctx.getPagingResult().getTotal());
            assertEquals(detail.getPagingResult().getItems(), ctx.getPagingResult().getItems());
            assertEquals(detail.getPagingResult().getTotalData(), ctx.getPagingResult().getTotalData());
        }
        assertFalse(l1 ? cold.getCacheConfig().isL1CacheHit() : cold.getCacheConfig().isL2CacheHit());
        assertTrue(l1 ? warm.getCacheConfig().isL1CacheHit() : warm.getCacheConfig().isL2CacheHit());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void removingWarehouseAliasAlsoRemovesProjectedSourceOnBothCacheLayers(boolean l1) {
        Supplier<DbQueryRequestDef> query = () -> {
            var r = request("warehouse", "warehouse AS wh", "totalWeight");
            var key = new GroupRequestDef();
            key.setField("wh");
            r.setGroupBy(List.of(key));
            r.setCalculatedFields(new ArrayList<>(List.of(new CalculatedFieldDef("totalWeight",
                    "CALCULATE(SUM(weight), REMOVE(wh))"))));
            return r;
        };
        var control = run(query.get(), 0, 10, false, false);
        var cold = run(query.get(), 0, 10, l1, !l1);
        var warm = run(query.get(), 0, 10, l1, !l1);
        for (var result : List.of(control, cold, warm)) {
            assertEquals(2L, result.getPagingResult().getTotal());
            for (Object item : result.getPagingResult().getItems()) {
                var row = (Map<?, ?>) item;
                assertEquals(row.get("wh"), row.get("warehouse"));
                assertEquals(52, ((Number) row.get("totalWeight")).intValue());
            }
        }
        assertFalse(l1 ? cold.getCacheConfig().isL1CacheHit() : cold.getCacheConfig().isL2CacheHit());
        assertTrue(l1 ? warm.getCacheConfig().isL1CacheHit() : warm.getCacheConfig().isL2CacheHit());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void calculateIgnoresTheGroupedMeasureOnColdAndWarmQueries(boolean l1) {
        Supplier<DbQueryRequestDef> query = () -> {
            var r = request("warehouse", "weight", "totalWeight");
            var key = new GroupRequestDef();
            key.setField("warehouse");
            var metric = new GroupRequestDef();
            metric.setField("weight");
            metric.setAgg("SUM");
            r.setGroupBy(List.of(key, metric));
            r.setCalculatedFields(new ArrayList<>(List.of(new CalculatedFieldDef("totalWeight",
                    "CALCULATE(SUM(weight), REMOVE(warehouse))"))));
            return r;
        };
        var control = run(query.get(), 0, 10, false, false);
        var cold = run(query.get(), 0, 10, l1, !l1);
        var warm = run(query.get(), 0, 10, l1, !l1);
        for (var result : List.of(control, cold, warm)) {
            assertEquals(2, result.getPagingResult().getItems().size());
            for (Object row : result.getPagingResult().getItems()) {
                assertEquals(52, ((Number) ((Map<?, ?>) row).get("totalWeight")).intValue());
            }
        }
        assertFalse(l1 ? cold.getCacheConfig().isL1CacheHit() : cold.getCacheConfig().isL2CacheHit());
        assertTrue(l1 ? warm.getCacheConfig().isL1CacheHit() : warm.getCacheConfig().isL2CacheHit());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void parenthesizedRatioMatchesUncachedQueryOnBothCacheLayers(boolean l1) {
        Supplier<DbQueryRequestDef> query = () -> {
            var r = request("warehouse", "((SUM(pieces))) AS n", "share");
            r.setCalculatedFields(new ArrayList<>(List.of(new CalculatedFieldDef("share", "ratio_to_total(n)"))));
            return r;
        };
        var control = run(query.get(), 0, 10, false, false);
        var cold = run(query.get(), 0, 10, l1, !l1);
        var warm = run(query.get(), 0, 10, l1, !l1);
        assertEquals(2, control.getPagingResult().getItems().size());
        assertEquals(control.getPagingResult().getItems(), cold.getPagingResult().getItems());
        assertEquals(control.getPagingResult().getItems(), warm.getPagingResult().getItems());
        assertFalse(l1 ? cold.getCacheConfig().isL1CacheHit() : cold.getCacheConfig().isL2CacheHit());
        assertTrue(l1 ? warm.getCacheConfig().isL1CacheHit() : warm.getCacheConfig().isL2CacheHit());
    }

    @Test void l1ReusesPostAggregateShorthandAfterNormalization() {
        for (int i = 0; i < 2; i++) {
            var query = request("warehouse", "SUM(pieces) AS n", "stat");
            query.setCalculatedFields(new ArrayList<>(List.of(
                    new CalculatedFieldDef("stat", "cumulative_sum(n, desc)"))));
            var result = run(query, 0, 10, true, false);
            assertEquals(2, result.getPagingResult().getItems().size());
            assertEquals(i > 0, result.getCacheConfig().isL1CacheHit());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void constantGroupingWorksOnColdAndWarmProjections(boolean l1) {
        for (boolean swapped : List.of(false, true)) {
            Supplier<DbQueryRequestDef> query = () -> {
                var r = swapped ? request("warehouse", "n", "c") : request("warehouse", "c", "n");
                var key = new GroupRequestDef();
                key.setField("warehouse");
                r.setGroupBy(List.of(key));
                r.setCalculatedFields(new ArrayList<>(List.of(new CalculatedFieldDef("c", "3"),
                        new CalculatedFieldDef("n", "SUM(weight)"))));
                return r;
            };
            var control = run(query.get(), 0, 10, false, false).getPagingResult();
            assertEquals(2L, control.getTotal());
            assertTrue(((Map<?, ?>) control.getTotalData()).containsKey("c"));
            for (Object item : control.getItems()) {
                assertEquals(3, ((Number) ((Map<?, ?>) item).get("c")).intValue());
            }
            var first = run(query.get(), 0, 10, l1, !l1);
            var warm = run(query.get(), 0, 10, l1, !l1);
            assertFalse(l1 ? first.getCacheConfig().isL1CacheHit() : first.getCacheConfig().isL2CacheHit());
            for (var result : List.of(first, warm)) {
                assertEquals(control.getItems(), result.getPagingResult().getItems());
                assertEquals(control.getTotalData(), result.getPagingResult().getTotalData());
                assertEquals(query.get().getColumns(), columnOrder(result));
            }
            assertTrue(l1 ? warm.getCacheConfig().isL1CacheHit() : warm.getCacheConfig().isL2CacheHit());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void cachedGroupedResultCannotMaskAnInvalidInput(boolean l1) {
        for (String expression : List.of("SUM(weight)+id", "SUM(SUM(weight))")) {
            Supplier<DbQueryRequestDef> query = () -> {
                var r = request("warehouse", "n");
                var key = new GroupRequestDef();
                key.setField("warehouse");
                r.setGroupBy(List.of(key));
                r.setCalculatedFields(new ArrayList<>(List.of(new CalculatedFieldDef("n", expression))));
                return r;
            };
            var valid = query.get();
            valid.getCalculatedFields().get(0).setExpression("SUM(weight)");
            run(valid, 0, 10, l1, !l1);
            for (boolean enabled : List.of(false, true, true)) {
                var error = assertThrows(RuntimeException.class, () -> run(query.get(), 0, 10, enabled && l1, enabled && !l1));
                String code = expression.contains("id") ? "UNGROUPED_COLUMN" : "ILLEGAL_DOUBLE_AGGREGATION";
                assertTrue(error.getMessage().contains(code), error::getMessage);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void groupedWindowSurvivesResultStageAndCacheRoundTrip(boolean l1) {
        for (boolean visible : List.of(false, true)) {
            Supplier<DbQueryRequestDef> query = () -> {
                var r = visible ? request("warehouse", "s", "v", "prev") : request("warehouse", "v", "prev");
                var key = new GroupRequestDef();
                key.setField("warehouse");
                r.setGroupBy(List.of(key));
                var lag = new CalculatedFieldDef("prev", "LAG(s)");
                lag.setWindowOrderBy(List.of(new WindowOrderDef("warehouse", "asc")));
                r.setCalculatedFields(new ArrayList<>(List.of(lag, new CalculatedFieldDef("v", "s+1"),
                        new CalculatedFieldDef("s", "CALCULATE(SUM(weight), REMOVE(warehouse))"))));
                return r;
            };
            var control = run(query.get(), 0, 10, false, false);
            var cold = run(query.get(), 0, 10, l1, !l1);
            var warm = run(query.get(), 0, 10, l1, !l1);
            assertFalse(l1 ? cold.getCacheConfig().isL1CacheHit() : cold.getCacheConfig().isL2CacheHit());
            assertTrue(l1 ? warm.getCacheConfig().isL1CacheHit() : warm.getCacheConfig().isL2CacheHit());
            for (var result : List.of(control, cold, warm)) {
                var page = result.getPagingResult();
                assertEquals(2L, page.getTotal());
                assertEquals(control.getPagingResult().getItems(), page.getItems());
                assertEquals(control.getPagingResult().getTotalData(), page.getTotalData());
                var totals = (Map<?, ?>) page.getTotalData();
                assertEquals(visible, totals.containsKey("s"));
                assertTrue(totals.containsKey("v"));
                assertNull(totals.get("v"));
                for (Object item : page.getItems()) {
                    var row = (Map<?, ?>) item;
                    assertEquals(visible, row.containsKey("s"));
                    assertEquals(53, ((Number) row.get("v")).intValue());
                    if ("B".equals(row.get("warehouse"))) assertEquals(52, ((Number) row.get("prev")).intValue());
                }
            }
        }
    }

    private static List<?> columnOrder(ModelResultContext result) {
        return new ArrayList<>(((Map<?, ?>) result.getPagingResult().getItems().get(0)).keySet());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void reversingProjectionWarmsAnIndependentEntry(boolean l1) {
        for (int round = 0; round < 2; round++) {
            for (var fields : List.of(List.of("id", "pieces"), List.of("pieces", "id"))) {
                var columns = fields.toArray(String[]::new);
                var control = run(request(columns), 0, 10, false, false);
                var cached = run(request(columns), 0, 10, l1, !l1);
                assertEquals(fields, columnOrder(control));
                assertEquals(columnOrder(control), columnOrder(cached));
                assertEquals(control.getPagingResult().getItems(), cached.getPagingResult().getItems());
                assertEquals(control.getPagingResult().getTotalData(), cached.getPagingResult().getTotalData());
                assertEquals(round == 1, l1 ? cached.getCacheConfig().isL1CacheHit() : cached.getCacheConfig().isL2CacheHit());
            }
        }
    }

    private DbQueryRequestDef partitionedRatio(String expression) {
        var query = request("warehouse", "id", "n", "v");
        var warehouse = new GroupRequestDef();
        warehouse.setField("warehouse");
        var id = new GroupRequestDef();
        id.setField("id");
        query.setGroupBy(List.of(warehouse, id));
        query.setCalculatedFields(List.of(new CalculatedFieldDef("n", "SUM(id)"),
                new CalculatedFieldDef("v", expression)));
        var order = new OrderRequestDef();
        order.setField("id");
        order.setDir("asc");
        query.setOrderBy(List.of(order));
        return query;
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void partitionedRatiosKeepIndependentEntries(boolean l1) {
        var expressions = List.of("n/NULLIF(CALCULATE(SUM(n),REMOVE(id)),0)",
                "n/NULLIF(CALCULATE(SUM(n),REMOVE(warehouse)),0)", "ratio_to_total(n)");
        var expected = List.of(1d / 7, 1d, .1d);
        for (int round = 0; round < 2; round++) {
            for (int i = 0; i < expressions.size(); i++) {
                var control = run(partitionedRatio(expressions.get(i)), 0, 10, false, false);
                var result = run(partitionedRatio(expressions.get(i)), 0, 10, l1, !l1);
                assertEquals(round == 1, l1 ? result.getCacheConfig().isL1CacheHit() : result.getCacheConfig().isL2CacheHit());
                var row = (Map<?, ?>) result.getPagingResult().getItems().get(0);
                assertEquals(expected.get(i), ((Number) row.get("v")).doubleValue(), .0001);
                assertEquals(control.getPagingResult().getItems(), result.getPagingResult().getItems());
                assertEquals(control.getPagingResult().getTotalData(), result.getPagingResult().getTotalData());
            }
        }
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void postAggregateAliasesStayBoundAcrossCacheHits(boolean l1) {
        for (int round = 0; round < 2; round++) {
            for (String alias : List.of("z", "other")) {
                var r = request("warehouse", "n");
                var key = new GroupRequestDef();
                key.setField("warehouse");
                r.setGroupBy(List.of(key));
                var n = new CalculatedFieldDef("n", "SUM(id)");
                n.setAlias(alias);
                r.setCalculatedFields(List.of(n));
                r.setPostAggregateCalculations(List.of(
                        new PostAggregateCalculationDef("v", "ratioToTotal", "n", "grandTotal", "ratio")));
                var result = run(r, 0, 10, l1, !l1);
                assertEquals(round == 1, l1 ? result.getCacheConfig().isL1CacheHit() : result.getCacheConfig().isL2CacheHit());
                var page = result.getPagingResult();
                assertEquals(2L, page.getTotal());
                for (Object item : page.getItems()) {
                    var row = (Map<?, ?>) item;
                    int expected = "A".equals(row.get("warehouse")) ? 7 : 3;
                    assertEquals(expected, ((Number) row.get(alias)).intValue());
                    assertEquals(expected / 10d, ((Number) row.get("v")).doubleValue(), .0001);
                    assertFalse(row.containsKey("n"));
                }
            }
        }
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void cachedGroupCannotMaskInvalidHiddenConsumers(boolean l1) {
        for (int round = 0; round < 2; round++) {
            for (String consumer : List.of("none", "having", "postSlice", "order")) {
                var r = request("warehouse", "SUM(id) AS n");
                var key = new GroupRequestDef();
                key.setField("warehouse");
                r.setGroupBy(List.of(key));
                var w = new CalculatedFieldDef("w", "LAG(q)");
                w.setWindowOrderBy(List.of(new WindowOrderDef("warehouse", "asc")));
                r.setCalculatedFields(List.of(new CalculatedFieldDef("q", "SUM(id)+id"), w));
                if ("none".equals(consumer)) {
                    var result = run(r, 0, 10, l1, !l1);
                    assertEquals(2L, result.getPagingResult().getTotal());
                    assertEquals(round == 1, l1 ? result.getCacheConfig().isL1CacheHit() : result.getCacheConfig().isL2CacheHit());
                    continue;
                }
                if ("having".equals(consumer)) r.setHaving(List.of(new SliceRequestDef("q", ">", 0)));
                if ("postSlice".equals(consumer)) r.setPostSlice(List.of(new SliceRequestDef("w", ">", 0)));
                if ("order".equals(consumer)) {
                    var order = new OrderRequestDef();
                    order.setField("w");
                    order.setDir("desc");
                    r.setOrderBy(List.of(order));
                }
                var failure = assertThrows(RuntimeException.class, () -> run(r, 0, 10, l1, !l1));
                var typed = QueryCalculationException.find(failure);
                assertNotNull(typed, failure::getMessage);
                assertEquals("UNGROUPED_COLUMN", typed.getCode());
            }
        }
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void hiddenWindowOrderSurvivesColdAndWarmPaging(boolean l1) {
        for (int round = 0; round < 2; round++) {
            for (int start = 0; start < 2; start++) {
                var r = request("warehouse", "SUM(id) AS q");
                var key = new GroupRequestDef();
                key.setField("warehouse");
                r.setGroupBy(List.of(key));
                var w = new CalculatedFieldDef("w", "ROW_NUMBER()");
                w.setWindowOrderBy(List.of(new WindowOrderDef("warehouse", "asc")));
                r.setCalculatedFields(List.of(w));
                var order = new OrderRequestDef();
                order.setField("w");
                order.setDir("desc");
                r.setOrderBy(List.of(order));
                var result = run(r, start, 1, l1, !l1);
                assertEquals(round == 1, l1 ? result.getCacheConfig().isL1CacheHit() : result.getCacheConfig().isL2CacheHit());
                var page = result.getPagingResult();
                assertEquals(2L, page.getTotal());
                assertEquals(1, page.getItems().size());
                var row = (Map<?, ?>) page.getItems().get(0);
                assertEquals(start == 0 ? "B" : "A", row.get("warehouse"));
                assertFalse(row.containsKey("w"));
            }
        }
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void rankMultiplierSurvivesCacheHits(boolean l1) {
        String rank = "RANK() OVER (ORDER BY n DESC)";
        for (boolean scaledFirst : List.of(true, false)) {
            provider.evict(MODEL);
            for (int round = 0; round < 2; round++) {
                for (boolean scaled : List.of(scaledFirst, !scaledFirst)) {
                    var r = request("id", "SUM(id) AS n", "v");
                    var key = new GroupRequestDef();
                    key.setField("id");
                    r.setGroupBy(List.of(key));
                    String expression = !scaled ? rank : round == 0 ? "100 * " + rank : rank + " * 100";
                    r.setCalculatedFields(List.of(new CalculatedFieldDef("v", expression)));
                    var result = run(r, 0, 10, l1, !l1);
                    assertEquals(round == 1, l1 ? result.getCacheConfig().isL1CacheHit() : result.getCacheConfig().isL2CacheHit());
                    var page = result.getPagingResult();
                    assertEquals(4L, page.getTotal());
                    for (var item : page.getItems()) {
                        var row = (Map<?, ?>) item;
                        int position = 5 - ((Number) row.get("id")).intValue();
                        assertEquals(position * (scaled ? 100 : 1), ((Number) row.get("v")).intValue());
                    }
                }
            }
        }
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void averageBranchTypesPreservePrecisionOnCacheHits(boolean l1) {
        for (int round = 0; round < 2; round++) {
            for (String input : List.of("NULLIF(id,0)", "COALESCE(NULL,id)", "IF(id<1,NULL,id)")) {
                var r = request("warehouse", "n");
                var key = new GroupRequestDef();
                key.setField("warehouse");
                r.setGroupBy(List.of(key));
                r.setCalculatedFields(List.of(new CalculatedFieldDef("n", "AVG(" + input + ")")));
                r.setHaving(List.of(new SliceRequestDef("n", ">", 2.25)));
                var result = run(r, 0, 10, l1, !l1);
                assertEquals(round == 1, l1 ? result.getCacheConfig().isL1CacheHit() : result.getCacheConfig().isL2CacheHit());
                var page = result.getPagingResult();
                assertEquals(2L, page.getTotal());
                assertEquals(2.5, ((Number) ((Map<?, ?>) page.getTotalData()).get("n")).doubleValue(), .00001);
                for (var item : page.getItems()) {
                    var row = (Map<?, ?>) item;
                    assertEquals("A".equals(row.get("warehouse")) ? 7.0 / 3 : 3,
                            ((Number) row.get("n")).doubleValue(), .00001);
                }
            }
        }
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void textFilterParametersCannotBypassValidationOnCacheHits(boolean l1) {
        for (int round = 0; round < 2; round++) {
            var result = run(previousWarehouseAbove("1"), 0, 10, l1, !l1);
            assertEquals(round == 1, l1 ? result.getCacheConfig().isL1CacheHit() : result.getCacheConfig().isL2CacheHit());
            assertEquals(3L, result.getPagingResult().getTotal());
            var invalid = assertThrows(RuntimeException.class,
                    () -> run(previousWarehouseAbove(1), 0, 10, l1, !l1));
            assertTrue(invalid.getMessage().contains("POST_AGGREGATE_SLICE_TYPE_MISMATCH"), invalid::getMessage);
        }
    }

    private DbQueryRequestDef previousWarehouseAbove(Object value) {
        var r = request("id", "warehouse", "w");
        var w = new CalculatedFieldDef("w", "LAG(warehouse)");
        w.setWindowOrderBy(List.of(new WindowOrderDef("id", "asc")));
        r.setCalculatedFields(List.of(w));
        r.setPostSlice(List.of(new SliceRequestDef("w", ">", value)));
        return r;
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void namedTextFiltersKeepTheirTypeOnCacheHits(boolean l1) {
        for (int round = 0; round < 2; round++) {
            for (Object value : List.of("1", 1)) {
                var r = request("id", "warehouse");
                var w = new CalculatedFieldDef("w", "LAG(label)");
                w.setWindowOrderBy(List.of(new WindowOrderDef("id", "asc")));
                r.setCalculatedFields(List.of(new CalculatedFieldDef("label", "COALESCE(NULL,warehouse)"), w));
                r.setPostSlice(List.of(new SliceRequestDef("w", ">", value)));
                if (value instanceof String) {
                    var result = run(r, 0, 10, l1, !l1);
                    assertEquals(round == 1, l1 ? result.getCacheConfig().isL1CacheHit() : result.getCacheConfig().isL2CacheHit());
                    assertEquals(3L, result.getPagingResult().getTotal());
                } else {
                    var invalid = assertThrows(RuntimeException.class, () -> run(r, 0, 10, l1, !l1));
                    assertTrue(invalid.getMessage().contains("POST_AGGREGATE_SLICE_TYPE_MISMATCH"), invalid::getMessage);
                }
            }
            var unknown = previousWarehouseAbove(1);
            unknown.getCalculatedFields().get(0).setExpression("LAG(IF(id>0,warehouse,id))");
            var error = assertThrows(RuntimeException.class, () -> run(unknown, 0, 10, l1, !l1));
            assertTrue(error.getMessage().contains("POST_AGGREGATE_SLICE_TYPE_UNKNOWN"), error::getMessage);
        }
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void nullAliasesPreserveAggregateSemanticsOnCacheHits(boolean l1) {
        for (int round = 0; round < 2; round++) {
            var r = request("n", "v");
            r.setCalculatedFields(List.of(new CalculatedFieldDef("nil", "NULL"),
                    new CalculatedFieldDef("n", "COUNT(nil)"), new CalculatedFieldDef("v", "AVG(nil)")));
            var result = run(r, 0, 10, l1, !l1);
            assertEquals(round == 1, l1 ? result.getCacheConfig().isL1CacheHit() : result.getCacheConfig().isL2CacheHit());
            var row = (Map<?, ?>) result.getPagingResult().getItems().get(0);
            assertEquals(0L, ((Number) row.get("n")).longValue());
            assertTrue(row.containsKey("v"));
            assertNull(row.get("v"));
            for (String expr : List.of("MAX(nil)", "SUM(IF(id>0,nil,NULL))")) {
                var invalid = request("v");
                invalid.setCalculatedFields(List.of(new CalculatedFieldDef("nil", "NULL"),
                        new CalculatedFieldDef("v", expr)));
                var error = assertThrows(RuntimeException.class, () -> run(invalid, 0, 10, l1, !l1));
                assertTrue(error.getMessage().contains(expr.startsWith("MAX")
                        ? "UNTYPED_NULL_AGGREGATE" : "UNTYPED_NULL_EXPRESSION"), error::getMessage);
            }
        }
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void nullAggregateUsesTypedInputAcrossCacheHits(boolean l1) {
        for (int round = 0; round < 2; round++) {
            var r = request("COUNT(NULL) AS numberOfValues", "AVG(NULL) AS meanValue");
            var result = run(r, 0, 10, l1, !l1);
            assertEquals(round == 1, l1 ? result.getCacheConfig().isL1CacheHit() : result.getCacheConfig().isL2CacheHit());
            var row = (Map<?, ?>) result.getPagingResult().getItems().get(0);
            assertEquals(0L, ((Number) row.get("numberOfValues")).longValue());
            assertTrue(row.containsKey("meanValue"));
            assertNull(row.get("meanValue"));
            var error = assertThrows(RuntimeException.class,
                    () -> run(request("MAX(NULL) AS meanValue"), 0, 10, l1, !l1));
            assertTrue(error.getMessage().contains("UNTYPED_NULL_AGGREGATE"), error::getMessage);
        }
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void orderedSumFramesDoNotShareCacheEntries(boolean l1) {
        for (int round = 0; round < 2; round++) {
            for (String variant : List.of("default", "rows", "scaled")) {
                boolean rows = "rows".equals(variant);
                boolean scaled = "scaled".equals(variant);
                var query = request("id", "SUM(pieces) AS n", "v");
                var key = new GroupRequestDef();
                key.setField("id");
                query.setGroupBy(List.of(key));
                String frame = rows ? " ROWS BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW" : "";
                query.setCalculatedFields(List.of(new CalculatedFieldDef("v",
                        "SUM(n) OVER (ORDER BY n DESC" + frame + ")" + (scaled ? " * 100" : ""))));
                var result = run(query, 0, 10, l1, !l1);
                assertEquals(round == 1, l1 ? result.getCacheConfig().isL1CacheHit() : result.getCacheConfig().isL2CacheHit());
                List<Integer> values = new ArrayList<>();
                for (Object item : result.getPagingResult().getItems()) {
                    values.add(((Number) ((Map<?, ?>) item).get("v")).intValue());
                }
                values.sort(Integer::compareTo);
                assertEquals(rows ? List.of(1, 2, 3, 3)
                        : scaled ? List.of(300, 300, 300, 300) : List.of(3, 3, 3, 3), values);
            }
        }
    }
}
