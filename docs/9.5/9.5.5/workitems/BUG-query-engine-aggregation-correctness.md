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
