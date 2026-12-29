---
doc_type: bug
intended_for: Java 数据引擎维护者和评审者
purpose: 记录共享模型上的计算字段隔离、聚合查询结果及分页修复的范围和验证方法。
version: 9.5.5
status: LOCALLY VERIFIED
---

# JDBC 查询隔离、聚合和分页

在基线 `d01e363b` 上先运行 `QueryEngineReviewTest` 的 12 条复现用例。11 条断言失败，另 1 条因聚合关联缺少过滤所需的 `aQuantity` 列而执行失败。测试通过真实语义服务和 SQLite 执行。

| 范围 | 验收条件 |
| --- | --- |
| 并发编译 | 同一模型的两个请求交错定义同名计算字段，第一条查询的 `finalValue` 始终为 4 |
| 聚合关联 | 外层 HAVING 按重分组后的数值判断。未选出的过滤依赖可用于 OR 和空值条件，且不会出现在结果中 |
| 分组和汇总 | 显式 `groupBy.agg` 优先于标量列的默认聚合。单独及混合使用内联聚合均能返回合计。DISTINCT 保留完整去重键 |
| 别名 | 公开指标名为 `total` 时，`totalData.total` 保存指标值，响应的 `total` 和 `pagination.totalCount` 保存行数 |
| 小计和分页 | 模型默认度量参与小计。保持数据顺序，每组在本页最后一次出现处输出一次小计。分页和摘要只统计真实数据行。明细不会标为整体汇总 |

## 小计范围

有 `totalData` 时，总计行使用全部命中数据的汇总，保留数据库返回的空值。关闭 `returnTotal` 时，总计行汇总当前页。普通 JDBC 分组查询通过原始 SUM 和非空 COUNT 合并 AVG。多行结果缺少可合并状态时，相关小计值留空，避免对均值再次取平均或累加去重计数。

小计依赖已绑定的查询列，因此跳过只缓存结果的 L1。需要额外 AVG 状态的请求也跳过 L2 和预聚合重写。普通查询仍可使用原缓存路径。通过 SPI 显式注入的自定义字段处理器需自行保证并发安全。

## 验证

`QueryEngineReviewTest` 覆盖语义服务入口，`AggregateCountRollupRegressionTest` 比较开启和关闭汇总 SQL 优化时的真实 JDBC 结果。`PreAggregationEdgeCaseTest` 复现了启用预聚合后 9 条 DISTINCT 明细被改写为 3 条分类合计的问题，现对这类明细保留完整投影并跳过预聚合重写。

模块和依赖的单元测试命令如下。

```sh
mvn -B -ntp -pl foggy-dataset-model-engine -am test -DskipITs -Dlogging.level.root=WARN
```

单元测试共 4,336 项通过，其中引擎 4,081 项，依赖模块 255 项，失败、错误和跳过均为 0。对照修复前后的 Surefire 报告，12 条初始复现用例全部通过。相对基线共新增 20 项测试。

### 五数据库回归

使用 `scripts/field-binding/run_gate.py` 的默认测试集和隔离数据库配置。每个数据库额外运行 `QueryEngineReviewTest`、`AggregateCountRollupRegressionTest`、`RowFormulaAggregationTest` 和 `RowFormulaHavingTest`。SQLite 另加 `DistinctOrderByRegressionIT`、`MultiDatabaseQueryTest` 和 `PreAggregationEdgeCaseTest`。

首轮 SQL Server 有 7 项在测试建表阶段失败。改用 `IF OBJECT_ID(...) IS NULL CREATE TABLE` 后，以同一份源码重新执行五库矩阵。逐库检查 Surefire 报告、必需测试类及外部数据库 JDBC 身份验证，合计 1,767 项通过，失败、错误和跳过均为 0。

| 数据库 | 通过 |
| --- | ---: |
| SQLite | 555 |
| MySQL 5.7 | 288 |
| MySQL 8.0.44 | 318 |
| PostgreSQL 15 | 318 |
| SQL Server 2022 | 288 |

## 后续修复

基线 `d85ebc37` 已包含前述修复。先在项目中加入测试，确认 `PagingRequestTest` 有 2 项失败，`QueryEngineReviewTest` 有 5 项失败。`QueryCacheSemanticsTest` 分别连接 Caffeine 和独立 Redis，两次各有相同的 10 项失败，无执行错误。

### 缓存

- 查询缓存键从 v4 升到 v5。已有缓存会自然过期，部署后需要重新预热。
- L1 记录实际起点、有效条数、去重和总数开关、排除列、空值排序，分开编码 WHERE、HAVING 和外层过滤条件。读写均使用请求条件，保留授权、数据源、模型版本和 JDBC 不可缓存条件检查。带过滤条件的重复查询必须实际命中。
- L2 区分是否请求汇总。取汇总时将实际汇总 SQL 和独立绑定值纳入缓存键，包括预聚合计划。查询过程中参数变化时放弃写入。
- `QueryCacheSemanticsTest` 使用内存 SQLite 执行真实查询，覆盖开关双向切换、整页及非整页偏移、过滤和排序。默认使用 Caffeine。复用现有 Redis 测试配置，设置 `v933.cache.provider=redis` 和独立实例的 `v933.redis.host`、`v933.redis.port`、`v933.redis.key-prefix`，可与 `QueryCacheLifecycleRealQueryIT`、`RedisCrossJvmCacheIT` 一起运行。

### 接口行为

- `start/limit` 优先，页码从 1 开始。请求总数且没有匹配时 `pagination.totalCount` 返回 0。非首页空页在总数为正或未知时返回 `PAGE_OUT_OF_RANGE`，不建议直接回答无数据。
- 启用分组小计时，投影别名 `_rowType` 保留给行类型，冲突在 SQL 执行前报错。关闭总数时，当前页 MIN 和 MAX 支持同类型可比较值。文本使用 Java 自然顺序，可能与特定数据库排序规则不同。全量汇总仍优先采用数据库结果。
- `IF` 和 `IIF` 条件中的 `field=value` 会被解析为默认参数，现在提示用 `==` 比较。保留 `groupBy.agg=COUNT` 统计所有行、`COUNT(field)` 只统计非空值的约定。

### 后续修复验证

- Maven 从 `addons/foggy-dataset-model-cache` 使用 `-am test` 验证依赖链。5,060 项中 5,058 项通过，无失败和错误。FSScript 中两项 `classpathStarBundleShouldAllowSiblingImportFromExplodedClasses` 按原有 Windows 条件跳过。引擎 4,088 项、缓存模块 135 项全部通过。
- Caffeine 和实际 Redis 7.4.9 上，11 项查询语义用例各自全部通过。Redis 另有 2 项目录刷新和缓存生命周期用例、1 项跨 JVM 读写用例通过。校验相同请求会再次命中，并对照禁用或清空缓存的真实查询结果。
- 沿用上面的五库回归集，每库补入 `QueryExecutionStepOrderingTest`。核对执行报告、必跑类及 JDBC 数据源校验。SQLite 568 项、MySQL 5.7 和 SQL Server 2022 各 301 项、MySQL 8.0.44 和 PostgreSQL 15 各 331 项，共 1,832 项全部通过，无跳过。
