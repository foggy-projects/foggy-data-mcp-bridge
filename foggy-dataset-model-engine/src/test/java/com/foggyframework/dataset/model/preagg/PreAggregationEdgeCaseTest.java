package com.foggyframework.dataset.model.preagg;

import com.foggyframework.dataset.client.domain.PagingRequest;
import com.foggyframework.dataset.model.def.query.request.CondRequestDef;
import com.foggyframework.dataset.model.def.query.request.DbQueryRequestDef;
import com.foggyframework.dataset.model.def.query.request.GroupRequestDef;
import com.foggyframework.dataset.model.def.query.request.PostAggregateCalculationDef;
import com.foggyframework.dataset.model.def.query.request.SliceRequestDef;
import com.foggyframework.dataset.model.engine.query.DbQueryResult;
import com.foggyframework.dataset.model.engine.stage.QueryStagePlan;
import com.foggyframework.dataset.model.plugins.result_set_filter.ModelResultContext;
import com.foggyframework.dataset.model.service.AdvancedQueryFacade;
import com.foggyframework.dataset.model.spi.JdbcQueryModel;
import com.foggyframework.dataset.model.spi.QueryModelLoader;
import com.foggyframework.dataset.model.spi.TableModel;
import com.foggyframework.dataset.model.spi.preagg.PreAggregation;
import com.foggyframework.dataset.model.test.JdbcModelTestApplication;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.junit.jupiter.api.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 预聚合边界情况测试
 *
 * <p>测试场景：</p>
 * <ul>
 *   <li>明细查询（无聚合）不应使用预聚合</li>
 *   <li>包含自定义 WHERE 条件的查询</li>
 *   <li>预聚合表不包含的列被查询时</li>
 * </ul>
 *
 * @author foggy-framework
 * @since 8.2.0
 */
@Slf4j
@SpringBootTest(classes = JdbcModelTestApplication.class)
@ActiveProfiles({"sqlite"})
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DisplayName("预聚合边界情况测试")
class PreAggregationEdgeCaseTest {

    @Resource
    private AdvancedQueryFacade queryFacade;

    @Resource
    private DataSource dataSource;

    @Resource
    private QueryModelLoader queryModelLoader;

    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void setUp() {
        jdbcTemplate = new JdbcTemplate(dataSource);
    }

    // ==========================================
    // 明细查询（无聚合）测试
    // ==========================================

    @Test
    @Order(1)
    @DisplayName("明细查询（只有维度属性，无度量）不应使用预聚合")
    void testDetailQueryWithoutMeasures_ShouldNotUsePreAgg() {
        // 构建明细查询请求（只有维度属性，没有度量）
        DbQueryRequestDef queryRequest = new DbQueryRequestDef();
        queryRequest.setQueryModel("FactSalesPreAggQueryModel");
        queryRequest.setColumns(Arrays.asList(
                "salesDate$caption",
                "product$categoryName",
                "customer$province"
        ));  // 只有维度属性，没有度量
        queryRequest.setReturnTotal(false);

        PagingRequest<DbQueryRequestDef> pagingRequest = new PagingRequest<>();
        pagingRequest.setParam(queryRequest);
        pagingRequest.setStart(0);
        pagingRequest.setLimit(100);

        // 执行查询
        ModelResultContext context = new ModelResultContext(pagingRequest, null);
        context.setCacheConfig(ModelResultContext.QueryCacheConfig.builder()
                .l1Enabled(false)
                .l2Enabled(false)
                .preAggEnabled(true)  // 启用预聚合
                .build());

        DbQueryResult result = queryFacade.queryModelResult(context);

        // 验证：应该不使用预聚合（因为是明细查询）
        ModelResultContext.QueryCacheConfig cacheConfig = context.getCacheConfig();
        assertFalse(cacheConfig.isPreAggHit(),
                "明细查询（无度量）不应使用预聚合");

        // 应该返回原始表的行数
        List<?> items = result.getPagingResult().getItems();
        log.info("明细查询返回 {} 行, preAggHit={}", items.size(), cacheConfig.isPreAggHit());

        // 原始表有 10 行明细数据
        assertTrue(items.size() >= 1, "明细查询应返回数据");
    }

    @Test
    @Order(2)
    @DisplayName("明细查询（有度量但无维度）不应使用预聚合")
    void testDetailQueryWithOnlyMeasures_ShouldNotUsePreAgg() {
        // 构建查询请求（只有度量，没有维度）
        DbQueryRequestDef queryRequest = new DbQueryRequestDef();
        queryRequest.setQueryModel("FactSalesPreAggQueryModel");
        queryRequest.setColumns(Arrays.asList("salesAmount", "quantity"));  // 只有度量
        queryRequest.setReturnTotal(false);

        PagingRequest<DbQueryRequestDef> pagingRequest = new PagingRequest<>();
        pagingRequest.setParam(queryRequest);
        pagingRequest.setStart(0);
        pagingRequest.setLimit(100);

        // 执行查询（启用预聚合）
        ModelResultContext contextWithPreAgg = new ModelResultContext(pagingRequest, null);
        contextWithPreAgg.setCacheConfig(ModelResultContext.QueryCacheConfig.builder()
                .l1Enabled(false)
                .l2Enabled(false)
                .preAggEnabled(true)
                .build());

        DbQueryResult resultWithPreAgg = queryFacade.queryModelResult(contextWithPreAgg);

        // 执行查询（禁用预聚合）
        ModelResultContext contextNoPreAgg = new ModelResultContext(pagingRequest, null);
        contextNoPreAgg.setCacheConfig(ModelResultContext.QueryCacheConfig.builder()
                .l1Enabled(false)
                .l2Enabled(false)
                .preAggEnabled(false)
                .build());

        DbQueryResult resultNoPreAgg = queryFacade.queryModelResult(contextNoPreAgg);

        // 记录结果
        List<?> itemsWithPreAgg = resultWithPreAgg.getPagingResult().getItems();
        List<?> itemsNoPreAgg = resultNoPreAgg.getPagingResult().getItems();

        log.info("只有度量查询: preAggEnabled=true 返回 {} 行, preAggHit={}",
                itemsWithPreAgg.size(), contextWithPreAgg.getCacheConfig().isPreAggHit());
        log.info("只有度量查询: preAggEnabled=false 返回 {} 行, preAggHit={}",
                itemsNoPreAgg.size(), contextNoPreAgg.getCacheConfig().isPreAggHit());

        assertFalse(contextWithPreAgg.getCacheConfig().isPreAggHit(),
                "只有度量且没有聚合维度时必须按明细语义查询，不能命中预聚合");

        // 验证：两种方式的结果应该一致（行数、总额）
        BigDecimal totalWithPreAgg = calculateTotal(itemsWithPreAgg, "salesAmount");
        BigDecimal totalNoPreAgg = calculateTotal(itemsNoPreAgg, "salesAmount");

        assertEquals(totalNoPreAgg, totalWithPreAgg,
                "只有度量查询，预聚合和原始查询的总额应一致");
    }

    @Test
    void distinctDetailRowsMustKeepTheirValuesWithPreAggregationEnabled() {
        var reference = queryFacade.queryModelResult(queryContext(distinctSales(), false)).getPagingResult();
        var context = queryContext(distinctSales(), true);
        var actual = queryFacade.queryModelResult(context).getPagingResult();
        assertTrue(reference.getTotal() > 0);
        assertEquals(reference.getTotal(), actual.getTotal());
        assertEquals(reference.getTotalData(), actual.getTotalData());
        assertEquals(reference.getItems().size(), actual.getItems().size());
        assertEquals(Set.copyOf(reference.getItems()), Set.copyOf(actual.getItems()));
    }

    private DbQueryRequestDef distinctSales() {
        var request = new DbQueryRequestDef();
        request.setQueryModel("FactSalesPreAggQueryModel");
        request.setColumns(List.of("product$categoryName", "salesAmount", "quantity"));
        request.setDistinct(true);
        request.setReturnTotal(true);
        return request;
    }

    @Test
    @Order(3)
    @DisplayName("聚合查询（有维度+度量）应使用预聚合")
    void testAggregationQueryWithDimensionAndMeasures_ShouldUsePreAgg() {
        // 构建聚合查询请求（有维度+度量）
        DbQueryRequestDef queryRequest = new DbQueryRequestDef();
        queryRequest.setQueryModel("FactSalesPreAggQueryModel");
        queryRequest.setColumns(Arrays.asList(
                "product$categoryName",
                "salesAmount",
                "quantity"
        ));
        queryRequest.setReturnTotal(false);

        PagingRequest<DbQueryRequestDef> pagingRequest = new PagingRequest<>();
        pagingRequest.setParam(queryRequest);
        pagingRequest.setStart(0);
        pagingRequest.setLimit(100);

        // 执行查询
        ModelResultContext context = new ModelResultContext(pagingRequest, null);
        context.setCacheConfig(ModelResultContext.QueryCacheConfig.builder()
                .l1Enabled(false)
                .l2Enabled(false)
                .preAggEnabled(true)
                .hybridQueryEnabled(false)
                .build());

        DbQueryResult result = queryFacade.queryModelResult(context);

        // 验证：应该使用预聚合
        ModelResultContext.QueryCacheConfig cacheConfig = context.getCacheConfig();
        assertTrue(cacheConfig.isPreAggHit(),
                "聚合查询（有维度+度量）应使用预聚合");
        assertEquals("daily_product_sales", cacheConfig.getPreAggName(),
                "应使用 daily_product_sales 预聚合");

        List<?> items = result.getPagingResult().getItems();
        log.info("聚合查询返回 {} 行, preAggHit={}, preAggName={}",
                items.size(), cacheConfig.isPreAggHit(), cacheConfig.getPreAggName());
    }

    // ==========================================
    // WHERE 条件处理测试
    // ==========================================

    @Test
    @Order(10)
    @DisplayName("带 slice 条件的查询：验证预聚合与原始查询结果一致性")
    void testQueryWithSlices_ResultConsistency() {
        // 构建带过滤条件的查询请求
        DbQueryRequestDef queryRequest = new DbQueryRequestDef();
        queryRequest.setQueryModel("FactSalesPreAggQueryModel");
        queryRequest.setColumns(Arrays.asList("product$categoryName", "salesAmount"));
        queryRequest.setReturnTotal(false);

        // 设置 slice（过滤条件）- 按 categoryName 过滤，使用 = 操作符
        // 注意：这个测试依赖于预聚合表包含 category_name 列
        List<SliceRequestDef> slices = new ArrayList<>();
        slices.add(new SliceRequestDef("product$categoryName", "=", "数码电器"));
        queryRequest.setSlice(slices);

        PagingRequest<DbQueryRequestDef> pagingRequest = new PagingRequest<>();
        pagingRequest.setParam(queryRequest);
        pagingRequest.setStart(0);
        pagingRequest.setLimit(100);

        // 执行查询（启用预聚合）
        ModelResultContext contextWithPreAgg = new ModelResultContext(pagingRequest, null);
        contextWithPreAgg.setCacheConfig(ModelResultContext.QueryCacheConfig.builder()
                .l1Enabled(false)
                .l2Enabled(false)
                .preAggEnabled(true)
                .hybridQueryEnabled(false)
                .build());

        DbQueryResult resultWithPreAgg = queryFacade.queryModelResult(contextWithPreAgg);

        // 执行查询（禁用预聚合）
        ModelResultContext contextNoPreAgg = new ModelResultContext(pagingRequest, null);
        contextNoPreAgg.setCacheConfig(ModelResultContext.QueryCacheConfig.builder()
                .l1Enabled(false)
                .l2Enabled(false)
                .preAggEnabled(false)
                .build());

        DbQueryResult resultNoPreAgg = queryFacade.queryModelResult(contextNoPreAgg);

        // 计算两次查询的 salesAmount 总额
        List<?> itemsWithPreAgg = resultWithPreAgg.getPagingResult().getItems();
        List<?> itemsNoPreAgg = resultNoPreAgg.getPagingResult().getItems();

        BigDecimal totalWithPreAgg = calculateTotal(itemsWithPreAgg, "salesAmount");
        BigDecimal totalNoPreAgg = calculateTotal(itemsNoPreAgg, "salesAmount");

        log.info("带 slices 条件查询: preAggEnabled=true 总额={}, preAggHit={}",
                totalWithPreAgg, contextWithPreAgg.getCacheConfig().isPreAggHit());
        log.info("带 slices 条件查询: preAggEnabled=false 总额={}",
                totalNoPreAgg);

        assertTrue(contextWithPreAgg.getCacheConfig().isPreAggHit(),
                "预聚合包含 category_name 时，受支持的等值 slice 应命中预聚合");
        assertEquals("daily_product_sales", contextWithPreAgg.getCacheConfig().getPreAggName());
        assertFalse(itemsWithPreAgg.isEmpty(), "等值 slice fixture 应返回非空结果");
        assertTrue(totalWithPreAgg.compareTo(BigDecimal.ZERO) > 0,
                "等值 slice fixture 应产生正数销售额，避免空结果伪绿");

        // 验证结果一致性
        assertEquals(totalNoPreAgg, totalWithPreAgg,
                String.format("带 slices 条件的查询，预聚合(%s)与原始查询(%s)的总额应一致",
                        totalWithPreAgg, totalNoPreAgg));
    }

    @Test
    @Order(11)
    @DisplayName("带 date 范围条件的查询：验证预聚合与原始查询结果一致性")
    void testQueryWithDateRangeSlice_ResultConsistency() {
        // 构建带日期范围过滤的查询请求
        DbQueryRequestDef queryRequest = new DbQueryRequestDef();
        queryRequest.setQueryModel("FactSalesPreAggQueryModel");
        queryRequest.setColumns(Arrays.asList("salesDate$caption", "salesAmount"));
        queryRequest.setReturnTotal(false);

        // 设置日期范围过滤（使用 >= 操作符）
        List<SliceRequestDef> slices = new ArrayList<>();
        slices.add(new SliceRequestDef("salesDate$id", ">=", "20240102"));
        queryRequest.setSlice(slices);

        PagingRequest<DbQueryRequestDef> pagingRequest = new PagingRequest<>();
        pagingRequest.setParam(queryRequest);
        pagingRequest.setStart(0);
        pagingRequest.setLimit(100);

        // 执行查询（启用预聚合）
        ModelResultContext contextWithPreAgg = new ModelResultContext(pagingRequest, null);
        contextWithPreAgg.setCacheConfig(ModelResultContext.QueryCacheConfig.builder()
                .l1Enabled(false)
                .l2Enabled(false)
                .preAggEnabled(true)
                .hybridQueryEnabled(false)
                .build());

        DbQueryResult resultWithPreAgg = queryFacade.queryModelResult(contextWithPreAgg);

        // 执行查询（禁用预聚合）
        ModelResultContext contextNoPreAgg = new ModelResultContext(pagingRequest, null);
        contextNoPreAgg.setCacheConfig(ModelResultContext.QueryCacheConfig.builder()
                .l1Enabled(false)
                .l2Enabled(false)
                .preAggEnabled(false)
                .build());

        DbQueryResult resultNoPreAgg = queryFacade.queryModelResult(contextNoPreAgg);

        // 计算两次查询的 salesAmount 总额
        List<?> itemsWithPreAgg = resultWithPreAgg.getPagingResult().getItems();
        List<?> itemsNoPreAgg = resultNoPreAgg.getPagingResult().getItems();

        BigDecimal totalWithPreAgg = calculateTotal(itemsWithPreAgg, "salesAmount");
        BigDecimal totalNoPreAgg = calculateTotal(itemsNoPreAgg, "salesAmount");

        log.info("带日期范围查询: preAggEnabled=true 总额={}, 行数={}, preAggHit={}",
                totalWithPreAgg, itemsWithPreAgg.size(),
                contextWithPreAgg.getCacheConfig().isPreAggHit());
        log.info("带日期范围查询: preAggEnabled=false 总额={}, 行数={}",
                totalNoPreAgg, itemsNoPreAgg.size());

        assertTrue(contextWithPreAgg.getCacheConfig().isPreAggHit(),
                "可证明的日期范围 slice 应命中预聚合");
        assertEquals("daily_product_sales", contextWithPreAgg.getCacheConfig().getPreAggName());

        // 验证结果一致性
        assertEquals(totalNoPreAgg, totalWithPreAgg,
                String.format("带日期范围的查询，预聚合(%s)与原始查询(%s)的总额应一致",
                        totalWithPreAgg, totalNoPreAgg));
        BigDecimal unfilteredTotal = jdbcTemplate.queryForObject(
                "SELECT SUM(sales_amount) FROM fact_sales", BigDecimal.class);
        assertNotNull(unfilteredTotal);
        assertTrue(totalWithPreAgg.compareTo(BigDecimal.ZERO) > 0,
                "日期范围 fixture 应返回非空聚合，避免空结果伪绿");
        assertTrue(totalWithPreAgg.compareTo(unfilteredTotal) < 0,
                "日期范围 fixture 必须排除至少一行，证明格式化后的过滤真正生效");
    }

    // ==========================================
    // 预聚合表不包含的列测试
    // ==========================================

    @Test
    @Order(20)
    @DisplayName("查询预聚合表不包含的属性时：应正确处理")
    void testQueryPropertyNotInPreAgg_ShouldHandleCorrectly() {
        // 查询 store 维度的属性（预聚合表 daily_product_sales 不包含 store）
        DbQueryRequestDef queryRequest = new DbQueryRequestDef();
        queryRequest.setQueryModel("FactSalesPreAggQueryModel");
        queryRequest.setColumns(Arrays.asList(
                "store$storeType",  // daily_product_sales 不包含 store 维度
                "salesAmount"
        ));
        queryRequest.setReturnTotal(false);

        PagingRequest<DbQueryRequestDef> pagingRequest = new PagingRequest<>();
        pagingRequest.setParam(queryRequest);
        pagingRequest.setStart(0);
        pagingRequest.setLimit(100);

        // 执行查询（启用预聚合）
        ModelResultContext contextWithPreAgg = new ModelResultContext(pagingRequest, null);
        contextWithPreAgg.setCacheConfig(ModelResultContext.QueryCacheConfig.builder()
                .l1Enabled(false)
                .l2Enabled(false)
                .preAggEnabled(true)
                .build());

        DbQueryResult resultWithPreAgg = queryFacade.queryModelResult(contextWithPreAgg);

        // 执行查询（禁用预聚合）
        ModelResultContext contextNoPreAgg = new ModelResultContext(pagingRequest, null);
        contextNoPreAgg.setCacheConfig(ModelResultContext.QueryCacheConfig.builder()
                .l1Enabled(false)
                .l2Enabled(false)
                .preAggEnabled(false)
                .build());

        DbQueryResult resultNoPreAgg = queryFacade.queryModelResult(contextNoPreAgg);

        // 计算两次查询的 salesAmount 总额
        List<?> itemsWithPreAgg = resultWithPreAgg.getPagingResult().getItems();
        List<?> itemsNoPreAgg = resultNoPreAgg.getPagingResult().getItems();

        BigDecimal totalWithPreAgg = calculateTotal(itemsWithPreAgg, "salesAmount");
        BigDecimal totalNoPreAgg = calculateTotal(itemsNoPreAgg, "salesAmount");

        log.info("查询 store 维度: preAggEnabled=true 总额={}, preAggHit={}, preAggName={}",
                totalWithPreAgg,
                contextWithPreAgg.getCacheConfig().isPreAggHit(),
                contextWithPreAgg.getCacheConfig().getPreAggName());
        log.info("查询 store 维度: preAggEnabled=false 总额={}", totalNoPreAgg);

        // 验证结果一致性
        assertEquals(totalNoPreAgg, totalWithPreAgg,
                String.format("查询预聚合表不包含的维度，预聚合(%s)与原始查询(%s)的总额应一致",
                        totalWithPreAgg, totalNoPreAgg));
    }

    @Test
    @Order(21)
    @DisplayName("多阶段 postAggregate 查询保留 final stage 时跳过预聚合")
    void testPostAggregateResultStageSkipsPreAggOptimization() {
        DbQueryRequestDef queryRequest = new DbQueryRequestDef();
        queryRequest.setQueryModel("FactSalesPreAggQueryModel");
        queryRequest.setColumns(Arrays.asList(
                "product$categoryName",
                "sum(salesAmount) as teamSales",
                "salesShare"
        ));
        queryRequest.setGroupBy(buildGroupBy("product$categoryName"));
        queryRequest.setPostAggregateCalculations(new ArrayList<>(List.of(new PostAggregateCalculationDef(
                "salesShare", "ratioToTotal", "teamSales", "grandTotal", "ratio"
        ))));
        queryRequest.setPostSlice(new ArrayList<>(List.of(new SliceRequestDef("salesShare", ">", 0.2))));
        queryRequest.setReturnTotal(true);

        PagingRequest<DbQueryRequestDef> pagingRequest = new PagingRequest<>();
        pagingRequest.setParam(queryRequest);
        pagingRequest.setStart(0);
        pagingRequest.setLimit(100);

        ModelResultContext context = new ModelResultContext(pagingRequest, null);
        context.setCacheConfig(ModelResultContext.QueryCacheConfig.builder()
                .l1Enabled(false)
                .l2Enabled(false)
                .preAggEnabled(true)
                .build());

        DbQueryResult result = queryFacade.queryModelResult(context);
        assertNotNull(result.getPagingResult());

        Map<String, Object> plan = queryStagePlan(context);
        assertEquals("preserve-final-stage-sql", plan.get("aggSqlOptimizationPolicy"));
        assertEquals("skip-final-stage-required", plan.get("preAggOptimizationPolicy"));
        assertEquals(Boolean.TRUE, context.getExtData().get("preAggSkippedByStagePlan"));
        assertEquals("skip-final-stage-required", context.getExtData().get("preAggSkipReason"));
        assertFalse(context.getCacheConfig().isPreAggHit());
        assertFalse(context.getExtData().containsKey("preAggUsed"));
        assertFalse(context.getExtData().containsKey("preAggAggregateUsed"));
        assertFalse(result.getPagingResult().getItems().isEmpty());
        assertTrue(result.getPagingResult().getTotal() >= result.getPagingResult().getItems().size(),
                "returnTotal should count the final semantic result set");
    }

    @Test
    @Order(22)
    @DisplayName("多阶段 postAggregate 无结果过滤时 returnTotal 可使用等价预聚合")
    void testPostAggregateWithoutResultFilterUsesEquivalentPreAggForReturnTotal() {
        ModelResultContext contextWithPreAgg = queryContext(postAggregateShareRequest(), true);
        DbQueryResult resultWithPreAgg = queryFacade.queryModelResult(contextWithPreAgg);

        ModelResultContext contextNoPreAgg = queryContext(postAggregateShareRequest(), false);
        DbQueryResult resultNoPreAgg = queryFacade.queryModelResult(contextNoPreAgg);

        Map<String, Object> plan = queryStagePlan(contextWithPreAgg);
        assertEquals("preserve-final-stage-sql", plan.get("aggSqlOptimizationPolicy"));
        assertEquals("return-total-equivalent-only", plan.get("preAggOptimizationPolicy"));
        assertEquals(Boolean.TRUE, contextWithPreAgg.getExtData().get("preAggMainSkippedByStagePlan"));
        assertFalse(contextWithPreAgg.getCacheConfig().isPreAggHit(),
                "主查询不能被预聚合整体替换，避免破坏 postAggregate stage");
        assertFalse(contextWithPreAgg.getExtData().containsKey("preAggUsed"));
        assertEquals("daily_product_sales", contextWithPreAgg.getExtData().get("preAggAggregateUsed"));
        assertEquals("final-stage-equivalent", contextWithPreAgg.getExtData().get("preAggAggregateMode"));
        assertEquals(
                resultNoPreAgg.getPagingResult().getTotal(),
                resultWithPreAgg.getPagingResult().getTotal(),
                "等价预聚合 returnTotal 应匹配 final-stage count"
        );
    }

    @Test
    @Order(23)
    @DisplayName("多阶段 postAggregate 等价预聚合遇到 hybrid 匹配时 fail closed")
    void testPostAggregateEquivalentPreAggFailsClosedForHybridMatch() {
        Map<PreAggregation, Object> originalWatermarks = setSalesPreAggWatermarks(LocalDate.of(2024, 3, 20));
        assertFalse(originalWatermarks.isEmpty(), "fixture should contain hybrid-capable sales pre-aggregations");

        try {
            ModelResultContext contextWithPreAgg = queryContext(postAggregateShareRequest(), true, true);
            DbQueryResult resultWithPreAgg = queryFacade.queryModelResult(contextWithPreAgg);

            ModelResultContext contextNoPreAgg = queryContext(postAggregateShareRequest(), false);
            DbQueryResult resultNoPreAgg = queryFacade.queryModelResult(contextNoPreAgg);

            Map<String, Object> plan = queryStagePlan(contextWithPreAgg);
            assertEquals("return-total-equivalent-only", plan.get("preAggOptimizationPolicy"));
            assertEquals(Boolean.TRUE, contextWithPreAgg.getExtData().get("preAggMainSkippedByStagePlan"));
            assertEquals(Boolean.TRUE, contextWithPreAgg.getExtData().get("preAggAggregateSkippedByStagePlan"));
            assertEquals("return-total-equivalent-not-matched",
                    contextWithPreAgg.getExtData().get("preAggAggregateSkipReason"));
            assertFalse(contextWithPreAgg.getCacheConfig().isPreAggHit());
            assertFalse(contextWithPreAgg.getExtData().containsKey("preAggAggregateUsed"));
            assertEquals(
                    resultNoPreAgg.getPagingResult().getTotal(),
                    resultWithPreAgg.getPagingResult().getTotal(),
                    "hybrid preAgg cannot prove final-stage equivalence and must fall back to original final count"
            );
        } finally {
            restoreSalesPreAggWatermarks(originalWatermarks);
        }
    }

    @Test
    @Order(24)
    @DisplayName("多阶段 postAggregate 等价预聚合无法证明映射时 fail closed")
    void testPostAggregateEquivalentPreAggFailsClosedWhenMappingNotProvable() {
        DbQueryRequestDef request = postAggregateShareRequest("store$storeType");

        ModelResultContext contextWithPreAgg = queryContext(request, true);
        DbQueryResult resultWithPreAgg = queryFacade.queryModelResult(contextWithPreAgg);

        ModelResultContext contextNoPreAgg = queryContext(postAggregateShareRequest("store$storeType"), false);
        DbQueryResult resultNoPreAgg = queryFacade.queryModelResult(contextNoPreAgg);

        Map<String, Object> plan = queryStagePlan(contextWithPreAgg);
        assertEquals("return-total-equivalent-only", plan.get("preAggOptimizationPolicy"));
        assertEquals(Boolean.TRUE, contextWithPreAgg.getExtData().get("preAggMainSkippedByStagePlan"));
        assertEquals(Boolean.TRUE, contextWithPreAgg.getExtData().get("preAggAggregateSkippedByStagePlan"));
        assertEquals("return-total-equivalent-not-matched",
                contextWithPreAgg.getExtData().get("preAggAggregateSkipReason"));
        assertFalse(contextWithPreAgg.getCacheConfig().isPreAggHit());
        assertFalse(contextWithPreAgg.getExtData().containsKey("preAggAggregateUsed"));
        assertEquals(
                resultNoPreAgg.getPagingResult().getTotal(),
                resultWithPreAgg.getPagingResult().getTotal(),
                "unprovable preAgg group mapping must fall back to original final count"
        );
    }

    @Test
    @Order(25)
    @DisplayName("多阶段 postAggregate 等价预聚合同维度未声明属性时 fail closed")
    void testPostAggregateEquivalentPreAggFailsClosedWhenDimensionPropertyNotDeclared() {
        DbQueryRequestDef request = postAggregateShareRequest("product$subCategoryName");

        ModelResultContext contextWithPreAgg = queryContext(request, true);
        DbQueryResult resultWithPreAgg = queryFacade.queryModelResult(contextWithPreAgg);

        ModelResultContext contextNoPreAgg = queryContext(postAggregateShareRequest("product$subCategoryName"), false);
        DbQueryResult resultNoPreAgg = queryFacade.queryModelResult(contextNoPreAgg);

        Map<String, Object> plan = queryStagePlan(contextWithPreAgg);
        assertEquals("return-total-equivalent-only", plan.get("preAggOptimizationPolicy"));
        assertEquals(Boolean.TRUE, contextWithPreAgg.getExtData().get("preAggMainSkippedByStagePlan"));
        assertEquals(Boolean.TRUE, contextWithPreAgg.getExtData().get("preAggAggregateSkippedByStagePlan"));
        assertEquals("return-total-equivalent-not-matched",
                contextWithPreAgg.getExtData().get("preAggAggregateSkipReason"));
        assertFalse(contextWithPreAgg.getCacheConfig().isPreAggHit());
        assertFalse(contextWithPreAgg.getExtData().containsKey("preAggAggregateUsed"));
        assertEquals(
                resultNoPreAgg.getPagingResult().getTotal(),
                resultWithPreAgg.getPagingResult().getTotal(),
                "undeclared preAgg dimension property must fall back to original final count"
        );
    }

    @Test
    @Order(26)
    @DisplayName("多阶段 postAggregate 等价预聚合未声明度量时 fail closed")
    void testPostAggregateEquivalentPreAggFailsClosedWhenMeasureNotDeclared() {
        DbQueryRequestDef request = postAggregateShareRequest("product$categoryName", "unitPrice");

        ModelResultContext contextWithPreAgg = queryContext(request, true);
        DbQueryResult resultWithPreAgg = queryFacade.queryModelResult(contextWithPreAgg);

        ModelResultContext contextNoPreAgg = queryContext(
                postAggregateShareRequest("product$categoryName", "unitPrice"), false);
        DbQueryResult resultNoPreAgg = queryFacade.queryModelResult(contextNoPreAgg);

        Map<String, Object> plan = queryStagePlan(contextWithPreAgg);
        assertEquals("return-total-equivalent-only", plan.get("preAggOptimizationPolicy"));
        assertEquals(Boolean.TRUE, contextWithPreAgg.getExtData().get("preAggMainSkippedByStagePlan"));
        assertEquals(Boolean.TRUE, contextWithPreAgg.getExtData().get("preAggAggregateSkippedByStagePlan"));
        assertEquals("return-total-equivalent-not-matched",
                contextWithPreAgg.getExtData().get("preAggAggregateSkipReason"));
        assertFalse(contextWithPreAgg.getCacheConfig().isPreAggHit());
        assertFalse(contextWithPreAgg.getExtData().containsKey("preAggAggregateUsed"));
        assertEquals(
                resultNoPreAgg.getPagingResult().getTotal(),
                resultWithPreAgg.getPagingResult().getTotal(),
                "undeclared preAgg measure must fall back to original final count"
        );
    }

    @Test
    @Order(27)
    @DisplayName("多阶段 postAggregate 等价预聚合遇到部分 groupBy 不可映射时 fail closed")
    void testPostAggregateEquivalentPreAggFailsClosedWhenAnyGroupMappingNotProvable() {
        DbQueryRequestDef request = postAggregateShareRequest(
                List.of("product$categoryName", "store$storeType"), "salesAmount");

        ModelResultContext contextWithPreAgg = queryContext(request, true);
        DbQueryResult resultWithPreAgg = queryFacade.queryModelResult(contextWithPreAgg);

        ModelResultContext contextNoPreAgg = queryContext(
                postAggregateShareRequest(List.of("product$categoryName", "store$storeType"), "salesAmount"), false);
        DbQueryResult resultNoPreAgg = queryFacade.queryModelResult(contextNoPreAgg);

        Map<String, Object> plan = queryStagePlan(contextWithPreAgg);
        assertEquals("return-total-equivalent-only", plan.get("preAggOptimizationPolicy"));
        assertEquals(Boolean.TRUE, contextWithPreAgg.getExtData().get("preAggMainSkippedByStagePlan"));
        assertEquals(Boolean.TRUE, contextWithPreAgg.getExtData().get("preAggAggregateSkippedByStagePlan"));
        assertEquals("return-total-equivalent-not-matched",
                contextWithPreAgg.getExtData().get("preAggAggregateSkipReason"));
        assertFalse(contextWithPreAgg.getCacheConfig().isPreAggHit());
        assertFalse(contextWithPreAgg.getExtData().containsKey("preAggAggregateUsed"));
        assertEquals(
                resultNoPreAgg.getPagingResult().getTotal(),
                resultWithPreAgg.getPagingResult().getTotal(),
                "partially mapped groupBy fields must not be dropped from equivalent preAgg count"
        );
    }

    @Test
    @Order(28)
    @DisplayName("多阶段 postAggregate 等价预聚合可证明 $field/$expr 谓词时保持命中")
    void testPostAggregateEquivalentPreAggKeepsProvableFieldReferenceAndExpressionPredicates() {
        List<SliceRequestDef> slices = List.of(SliceRequestDef.and(List.of(
                fieldReferenceCondition("product$categoryName", "=", "product$brand"),
                CondRequestDef.expr("product$categoryName == product$brand")
        )));

        ModelResultContext contextWithPreAgg = queryContext(postAggregateShareRequestWithSlices(slices), true);
        DbQueryResult resultWithPreAgg = queryFacade.queryModelResult(contextWithPreAgg);

        ModelResultContext contextNoPreAgg = queryContext(postAggregateShareRequestWithSlices(slices), false);
        DbQueryResult resultNoPreAgg = queryFacade.queryModelResult(contextNoPreAgg);
        DbQueryResult unfiltered = queryFacade.queryModelResult(
                queryContext(postAggregateShareRequest(), false));

        Map<String, Object> plan = queryStagePlan(contextWithPreAgg);
        assertEquals("return-total-equivalent-only", plan.get("preAggOptimizationPolicy"));
        assertEquals(Boolean.TRUE, contextWithPreAgg.getExtData().get("preAggMainSkippedByStagePlan"));
        assertEquals("daily_product_sales", contextWithPreAgg.getExtData().get("preAggAggregateUsed"));
        assertEquals("final-stage-equivalent", contextWithPreAgg.getExtData().get("preAggAggregateMode"));
        assertEquals(
                resultNoPreAgg.getPagingResult().getTotal(),
                resultWithPreAgg.getPagingResult().getTotal(),
                "provable $field/$expr predicates should preserve equivalent preAgg returnTotal"
        );
        assertEquals(0, resultWithPreAgg.getPagingResult().getTotal(),
                "fixture category and brand values are deliberately disjoint");
        assertTrue(unfiltered.getPagingResult().getTotal() > 0,
                "unfiltered baseline must contain groups so predicate loss cannot pass vacuously");
    }

    @Test
    @Order(29)
    @DisplayName("多阶段 postAggregate 等价预聚合遇到不可映射 $field 右侧时 fail closed")
    void testPostAggregateEquivalentPreAggFailsClosedWhenFieldReferenceRightSideNotProvable() {
        List<SliceRequestDef> slices = List.of(fieldReferenceSlice("product$categoryName", ">", "unitPrice"));

        assertPredicateProofFallback(
                postAggregateShareRequestWithSlices(slices),
                postAggregateShareRequestWithSlices(slices),
                "unmapped $field RHS must fall back to original final count"
        );
    }

    @Test
    @Order(30)
    @DisplayName("多阶段 postAggregate 等价预聚合遇到不可映射 $expr token 时 fail closed")
    void testPostAggregateEquivalentPreAggFailsClosedWhenExpressionTokenNotProvable() {
        List<SliceRequestDef> slices = List.of(expressionSlice("product$categoryName > unitPrice"));

        assertPredicateProofFallback(
                postAggregateShareRequestWithSlices(slices),
                postAggregateShareRequestWithSlices(slices),
                "unmapped $expr token must fall back to original final count"
        );
    }

    @Test
    @Order(31)
    @DisplayName("多阶段 postAggregate 等价预聚合遇到逻辑组部分不可证明时 fail closed")
    void testPostAggregateEquivalentPreAggFailsClosedWhenLogicalGroupPartiallyNotProvable() {
        List<SliceRequestDef> slices = List.of(SliceRequestDef.or(List.of(
                fieldReferenceCondition("product$categoryName", "=", "product$categoryName"),
                CondRequestDef.expr("product$categoryName > unitPrice")
        )));

        assertPredicateProofFallback(
                postAggregateShareRequestWithSlices(slices),
                postAggregateShareRequestWithSlices(slices),
                "partially unprovable logical group must fall back to original final count"
        );
    }

    @Test
    @Order(32)
    @DisplayName("access builder 直接修改 WHERE 与 request slice 并存时 final-stage fail closed")
    void testFinalStagePreAggFailsClosedForDirectAccessWhereMutation() {
        DbQueryRequestDef withPreAggRequest = postAggregateShareRequestWithSlices(List.of(
                new SliceRequestDef("salesDate$id", ">=", 20240101)
        ));
        withPreAggRequest.setQueryModel("FactSalesPreAggAccessQueryModel");

        DbQueryRequestDef withoutPreAggRequest = postAggregateShareRequestWithSlices(List.of(
                new SliceRequestDef("salesDate$id", ">=", 20240101)
        ));
        withoutPreAggRequest.setQueryModel("FactSalesPreAggAccessQueryModel");

        ModelResultContext contextWithPreAgg = queryContext(withPreAggRequest, true);
        DbQueryResult resultWithPreAgg = queryFacade.queryModelResult(contextWithPreAgg);
        ModelResultContext contextNoPreAgg = queryContext(withoutPreAggRequest, false);
        DbQueryResult resultNoPreAgg = queryFacade.queryModelResult(contextNoPreAgg);
        DbQueryResult resultWithoutAccess = queryFacade.queryModelResult(queryContext(
                postAggregateShareRequestWithSlices(List.of(
                        new SliceRequestDef("salesDate$id", ">=", 20240101))), false));

        assertEquals(Boolean.TRUE, contextWithPreAgg.getExtData().get("preAggAggregateSkippedByStagePlan"));
        assertEquals("return-total-equivalent-not-matched",
                contextWithPreAgg.getExtData().get("preAggAggregateSkipReason"));
        assertFalse(contextWithPreAgg.getExtData().containsKey("preAggAggregateUsed"));
        assertEquals(resultNoPreAgg.getPagingResult().getTotal(),
                resultWithPreAgg.getPagingResult().getTotal(),
                "access predicate must remain effective when pre-aggregation is enabled");
        assertTrue(resultWithPreAgg.getPagingResult().getTotal() > 0,
                "SHIPPED access fixture must retain one selective group");
        assertTrue(resultWithPreAgg.getPagingResult().getTotal()
                        < resultWithoutAccess.getPagingResult().getTotal(),
                "access fixture must remove groups so predicate loss cannot pass vacuously");
    }

    @Test
    @Order(33)
    @DisplayName("HAVING 会过滤分组时 main 与 final-stage 预聚合均 fail closed")
    void testHavingFailsClosedWithoutChangingFinalTotal() {
        DbQueryRequestDef withPreAggRequest = postAggregateShareRequest();
        withPreAggRequest.setHaving(List.of(new SliceRequestDef("teamSales", ">", 5000)));
        DbQueryRequestDef withoutPreAggRequest = postAggregateShareRequest();
        withoutPreAggRequest.setHaving(List.of(new SliceRequestDef("teamSales", ">", 5000)));

        ModelResultContext contextWithPreAgg = queryContext(withPreAggRequest, true);
        DbQueryResult resultWithPreAgg = queryFacade.queryModelResult(contextWithPreAgg);
        ModelResultContext contextNoPreAgg = queryContext(withoutPreAggRequest, false);
        DbQueryResult resultNoPreAgg = queryFacade.queryModelResult(contextNoPreAgg);
        DbQueryResult resultWithoutHaving = queryFacade.queryModelResult(
                queryContext(postAggregateShareRequest(), false));

        Map<String, Object> plan = queryStagePlan(contextWithPreAgg);
        assertEquals("skip-final-stage-required", plan.get("preAggOptimizationPolicy"));
        assertEquals(Boolean.TRUE, contextWithPreAgg.getExtData().get("preAggMainSkippedByStagePlan"));
        assertEquals(Boolean.TRUE, contextWithPreAgg.getExtData().get("preAggAggregateSkippedByStagePlan"));
        assertEquals("skip-final-stage-required",
                contextWithPreAgg.getExtData().get("preAggAggregateSkipReason"));
        assertFalse(contextWithPreAgg.getExtData().containsKey("preAggAggregateUsed"));
        assertEquals(resultNoPreAgg.getPagingResult().getTotal(),
                resultWithPreAgg.getPagingResult().getTotal(),
                "HAVING must remain effective when pre-aggregation is enabled");
        assertTrue(resultWithPreAgg.getPagingResult().getTotal() > 0,
                "fixture must retain at least one group after HAVING");
        assertTrue(resultWithPreAgg.getPagingResult().getTotal()
                        < resultWithoutHaving.getPagingResult().getTotal(),
                "fixture HAVING must remove at least one group so this regression cannot pass vacuously");
    }

    @Test
    @Order(34)
    @DisplayName("普通聚合主查询带 HAVING 时预聚合 fail closed")
    void testMainPreAggFailsClosedForHaving() {
        DbQueryRequestDef withPreAggRequest = groupedSalesHavingRequest();
        DbQueryRequestDef withoutPreAggRequest = groupedSalesHavingRequest();

        ModelResultContext contextWithPreAgg = queryContext(withPreAggRequest, true);
        DbQueryResult resultWithPreAgg = queryFacade.queryModelResult(contextWithPreAgg);
        ModelResultContext contextNoPreAgg = queryContext(withoutPreAggRequest, false);
        DbQueryResult resultNoPreAgg = queryFacade.queryModelResult(contextNoPreAgg);

        assertFalse(contextWithPreAgg.getCacheConfig().isPreAggHit());
        assertFalse(contextWithPreAgg.getExtData().containsKey("preAggUsed"));
        assertEquals(resultNoPreAgg.getPagingResult().getItems(),
                resultWithPreAgg.getPagingResult().getItems(),
                "main-query HAVING must not be dropped by pre-aggregation rewriting");
        assertFalse(resultWithPreAgg.getPagingResult().getItems().isEmpty(),
                "fixture must retain at least one group after HAVING");
    }

    @Test
    @Order(35)
    @DisplayName("普通聚合主查询带 $field 时在严格证明器接入前 fail closed")
    void testMainPreAggFailsClosedForFieldReferencePredicate() {
        DbQueryRequestDef withPreAggRequest = groupedSalesFieldReferenceRequest();
        DbQueryRequestDef withoutPreAggRequest = groupedSalesFieldReferenceRequest();

        ModelResultContext contextWithPreAgg = queryContext(withPreAggRequest, true);
        DbQueryResult resultWithPreAgg = queryFacade.queryModelResult(contextWithPreAgg);
        ModelResultContext contextNoPreAgg = queryContext(withoutPreAggRequest, false);
        DbQueryResult resultNoPreAgg = queryFacade.queryModelResult(contextNoPreAgg);

        assertFalse(contextWithPreAgg.getCacheConfig().isPreAggHit());
        assertFalse(contextWithPreAgg.getExtData().containsKey("preAggUsed"));
        assertEquals(resultNoPreAgg.getPagingResult().getItems(),
                resultWithPreAgg.getPagingResult().getItems(),
                "main rewrite must not partially rebuild a $field predicate");
        assertTrue(resultWithPreAgg.getPagingResult().getItems().isEmpty(),
                "fixture category and brand values are deliberately disjoint");
        assertFalse(queryFacade.queryModelResult(queryContext(groupedSalesRequest(), false))
                        .getPagingResult().getItems().isEmpty(),
                "unfiltered grouped baseline must contain rows");
    }

    @Test
    @Order(36)
    @DisplayName("final-stage slice 复用语义类型、LIKE contains 与开放区间")
    void testFinalStagePredicateFormattingMatchesSourceSemantics() {
        List<SliceRequestDef> slices = List.of(
                new SliceRequestDef("salesDate$id", "[)", List.of("20240102", "")),
                new SliceRequestDef("product$categoryName", "like", "数码")
        );

        ModelResultContext contextWithPreAgg = queryContext(
                postAggregateShareRequestWithSlices(slices), true);
        DbQueryResult resultWithPreAgg = queryFacade.queryModelResult(contextWithPreAgg);
        DbQueryResult resultNoPreAgg = queryFacade.queryModelResult(queryContext(
                postAggregateShareRequestWithSlices(slices), false));
        DbQueryResult unfiltered = queryFacade.queryModelResult(
                queryContext(postAggregateShareRequest(), false));

        assertEquals("daily_product_sales",
                contextWithPreAgg.getExtData().get("preAggAggregateUsed"));
        assertEquals("final-stage-equivalent",
                contextWithPreAgg.getExtData().get("preAggAggregateMode"));
        assertEquals(resultNoPreAgg.getPagingResult().getTotal(),
                resultWithPreAgg.getPagingResult().getTotal());
        assertTrue(resultWithPreAgg.getPagingResult().getTotal() > 0,
                "date>=20240102 and category contains 数码 must retain a group");
        assertTrue(resultWithPreAgg.getPagingResult().getTotal()
                        < unfiltered.getPagingResult().getTotal(),
                "typed/open-range/LIKE predicate must be selective");
    }

    // ==========================================
    // 辅助方法
    // ==========================================

    private void assertPredicateProofFallback(DbQueryRequestDef requestWithPreAgg,
                                              DbQueryRequestDef requestNoPreAgg,
                                              String message) {
        ModelResultContext contextWithPreAgg = queryContext(requestWithPreAgg, true);
        DbQueryResult resultWithPreAgg = queryFacade.queryModelResult(contextWithPreAgg);

        ModelResultContext contextNoPreAgg = queryContext(requestNoPreAgg, false);
        DbQueryResult resultNoPreAgg = queryFacade.queryModelResult(contextNoPreAgg);

        Map<String, Object> plan = queryStagePlan(contextWithPreAgg);
        assertEquals("return-total-equivalent-only", plan.get("preAggOptimizationPolicy"));
        assertEquals(Boolean.TRUE, contextWithPreAgg.getExtData().get("preAggMainSkippedByStagePlan"));
        assertEquals(Boolean.TRUE, contextWithPreAgg.getExtData().get("preAggAggregateSkippedByStagePlan"));
        assertEquals("return-total-equivalent-predicate-not-provable",
                contextWithPreAgg.getExtData().get("preAggAggregateSkipReason"));
        assertFalse(contextWithPreAgg.getCacheConfig().isPreAggHit());
        assertFalse(contextWithPreAgg.getExtData().containsKey("preAggAggregateUsed"));
        assertEquals(
                resultNoPreAgg.getPagingResult().getTotal(),
                resultWithPreAgg.getPagingResult().getTotal(),
                message
        );
    }

    private DbQueryRequestDef postAggregateShareRequestWithSlices(List<SliceRequestDef> slices) {
        DbQueryRequestDef request = postAggregateShareRequest();
        request.setSlice(new ArrayList<>(slices));
        return request;
    }

    private DbQueryRequestDef groupedSalesHavingRequest() {
        GroupRequestDef categoryGroup = new GroupRequestDef();
        categoryGroup.setField("product$categoryName");

        DbQueryRequestDef request = new DbQueryRequestDef();
        request.setQueryModel("FactSalesPreAggQueryModel");
        request.setColumns(List.of("product$categoryName", "sum(salesAmount) as teamSales"));
        request.setGroupBy(List.of(categoryGroup));
        request.setHaving(List.of(new SliceRequestDef("teamSales", ">", 5000)));
        return request;
    }

    private DbQueryRequestDef groupedSalesFieldReferenceRequest() {
        DbQueryRequestDef request = groupedSalesRequest();

        SliceRequestDef fieldReference = new SliceRequestDef();
        fieldReference.setField("product$categoryName");
        fieldReference.setOp("=");
        fieldReference.setValue(Map.of(
                CondRequestDef.FIELD_REFERENCE_KEY, "product$brand"));
        request.setSlice(List.of(fieldReference));
        return request;
    }

    private DbQueryRequestDef groupedSalesRequest() {
        GroupRequestDef categoryGroup = new GroupRequestDef();
        categoryGroup.setField("product$categoryName");
        GroupRequestDef amountGroup = new GroupRequestDef();
        amountGroup.setField("salesAmount");
        amountGroup.setAgg("SUM");

        DbQueryRequestDef request = new DbQueryRequestDef();
        request.setQueryModel("FactSalesPreAggQueryModel");
        request.setColumns(List.of("product$categoryName", "salesAmount"));
        request.setGroupBy(List.of(categoryGroup, amountGroup));
        return request;
    }

    private SliceRequestDef fieldReferenceSlice(String leftField, String op, String rightField) {
        SliceRequestDef slice = new SliceRequestDef();
        slice.setField(leftField);
        slice.setOp(op);
        slice.setValue(Map.of(CondRequestDef.FIELD_REFERENCE_KEY, rightField));
        return slice;
    }

    private CondRequestDef fieldReferenceCondition(String leftField, String op, String rightField) {
        CondRequestDef cond = new CondRequestDef();
        cond.setField(leftField);
        cond.setOp(op);
        cond.setValue(Map.of(CondRequestDef.FIELD_REFERENCE_KEY, rightField));
        return cond;
    }

    private SliceRequestDef expressionSlice(String expression) {
        SliceRequestDef slice = new SliceRequestDef();
        slice.setExpr(expression);
        return slice;
    }

    private ModelResultContext queryContext(DbQueryRequestDef queryRequest, boolean preAggEnabled) {
        return queryContext(queryRequest, preAggEnabled, false);
    }

    private ModelResultContext queryContext(DbQueryRequestDef queryRequest,
                                            boolean preAggEnabled,
                                            boolean hybridQueryEnabled) {
        PagingRequest<DbQueryRequestDef> pagingRequest = new PagingRequest<>();
        pagingRequest.setParam(queryRequest);
        pagingRequest.setStart(0);
        pagingRequest.setLimit(100);

        ModelResultContext context = new ModelResultContext(pagingRequest, null);
        context.setCacheConfig(ModelResultContext.QueryCacheConfig.builder()
                .l1Enabled(false)
                .l2Enabled(false)
                .preAggEnabled(preAggEnabled)
                .hybridQueryEnabled(hybridQueryEnabled)
                .build());
        return context;
    }

    private DbQueryRequestDef postAggregateShareRequest() {
        return postAggregateShareRequest("product$categoryName");
    }

    private DbQueryRequestDef postAggregateShareRequest(String groupField) {
        return postAggregateShareRequest(groupField, "salesAmount");
    }

    private DbQueryRequestDef postAggregateShareRequest(String groupField, String measureField) {
        return postAggregateShareRequest(List.of(groupField), measureField);
    }

    private DbQueryRequestDef postAggregateShareRequest(List<String> groupFields, String measureField) {
        DbQueryRequestDef queryRequest = new DbQueryRequestDef();
        queryRequest.setQueryModel("FactSalesPreAggQueryModel");
        List<String> columns = new ArrayList<>(groupFields);
        columns.add("sum(" + measureField + ") as teamSales");
        columns.add("salesShare");
        queryRequest.setColumns(columns);
        queryRequest.setGroupBy(buildGroupBy(groupFields.toArray(new String[0])));
        queryRequest.setPostAggregateCalculations(new ArrayList<>(List.of(new PostAggregateCalculationDef(
                "salesShare", "ratioToTotal", "teamSales", "grandTotal", "ratio"
        ))));
        queryRequest.setReturnTotal(true);
        return queryRequest;
    }

    private Map<PreAggregation, Object> setSalesPreAggWatermarks(Object watermark) {
        Map<PreAggregation, Object> originalWatermarks = new LinkedHashMap<>();
        for (PreAggregation preAgg : salesPreAggregations()) {
            if (preAgg.supportsHybridQuery()) {
                originalWatermarks.put(preAgg, preAgg.getDataWatermark());
                preAgg.setDataWatermark(watermark);
            }
        }
        return originalWatermarks;
    }

    private void restoreSalesPreAggWatermarks(Map<PreAggregation, Object> originalWatermarks) {
        for (Map.Entry<PreAggregation, Object> entry : originalWatermarks.entrySet()) {
            entry.getKey().setDataWatermark(entry.getValue());
        }
    }

    private List<PreAggregation> salesPreAggregations() {
        JdbcQueryModel queryModel = (JdbcQueryModel) queryModelLoader.getJdbcQueryModel("FactSalesPreAggQueryModel", null);
        assertNotNull(queryModel, "FactSalesPreAggQueryModel should load");
        TableModel tableModel = queryModel.getJdbcModel();
        assertNotNull(tableModel, "FactSalesPreAggQueryModel table model should load");
        assertNotNull(tableModel.getPreAggregations(), "sales pre-aggregations should load");
        return tableModel.getPreAggregations();
    }

    private List<GroupRequestDef> buildGroupBy(String... fields) {
        List<GroupRequestDef> groups = new ArrayList<>();
        for (String field : fields) {
            GroupRequestDef group = new GroupRequestDef();
            group.setField(field);
            groups.add(group);
        }
        return groups;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> queryStagePlan(ModelResultContext context) {
        Object plan = context.getExtData().get(QueryStagePlan.EXT_DATA_KEY);
        assertNotNull(plan, "queryStagePlan diagnostics should be attached to context.extData");
        assertTrue(plan instanceof Map<?, ?>, "queryStagePlan diagnostics should be a map");
        return (Map<String, Object>) plan;
    }

    /**
     * 计算总额
     */
    private BigDecimal calculateTotal(List<?> items, String field) {
        if (items == null || items.isEmpty()) {
            return BigDecimal.ZERO;
        }

        BigDecimal total = BigDecimal.ZERO;
        for (Object item : items) {
            if (item instanceof Map) {
                Object value = ((Map<?, ?>) item).get(field);
                if (value != null) {
                    total = total.add(toBigDecimal(value));
                }
            }
        }
        return total.setScale(2, RoundingMode.HALF_UP);
    }

    /**
     * 转换为 BigDecimal
     */
    private BigDecimal toBigDecimal(Object value) {
        if (value == null) {
            return BigDecimal.ZERO;
        }
        if (value instanceof BigDecimal) {
            return ((BigDecimal) value).setScale(2, RoundingMode.HALF_UP);
        }
        if (value instanceof Number) {
            return BigDecimal.valueOf(((Number) value).doubleValue())
                    .setScale(2, RoundingMode.HALF_UP);
        }
        return BigDecimal.ZERO;
    }
}
