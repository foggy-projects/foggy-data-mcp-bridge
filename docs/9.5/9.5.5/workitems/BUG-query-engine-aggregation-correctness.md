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

## 90bef108 后续审查的十项修复

在 `90bef108` 上通过语义服务和查询缓存复现十项问题，九项断言失败，一项因聚合条件进入 WHERE 而报错。回归数据仍使用 `RowFormulaMeasurementQuery` 的四行固定数据，其中 A 仓一行的重量为空。

| 范围 | 修复与回归断言 |
|---|---|
| 同名聚合 | HAVING 两侧优先绑定同名聚合表达式。按条件汇总件数后筛选正数，只保留 B 仓 |
| 计数合计 | `groupBy.agg=COUNT` 在分组和合计中均统计所有行。重量计数加一为 5，显式 `COUNT(orderWeight) + 1` 为 4 |
| 改名投影 | 纯改名列沿直接来源继承显式聚合。原字段指定 SUM 时，改名为 n 后 A 仓为 8，合计为 12。原名和别名聚合冲突时拒绝请求 |
| 计数条件 | 文本列的 COUNT 和 COUNT_DISTINCT 使用数值参数，覆盖标量和列表过滤。去重计数测试关闭跨组合计 |
| 除法 | 行公式、分组、结果阶段公式和合计共享除法规则。A 仓比率为 0.375，合计为 0.25，零分母返回 NULL |
| 后聚合排序 | 复用绑定后的排序列，保留原字段映射到投影别名后的排序，后计算列按请求中的先后次序参与排序 |
| 窗口排序 | 明细排序依赖随中间查询传递，最终结果不暴露隐藏列。按件数和 id 倒序取首行，排名为 3 |
| 字段比较 | 自动提升开启时，slice 内两个聚合别名的 `$field` 比较进入 HAVING。跨行级和聚合级的比较在执行前拒绝 |
| 缓存 | L1 和 L2 共享非确定性函数判断。相同的确定性计算能命中，`NOW()` 连续查询均绕过缓存。键版本由 v6 更新到 v7，旧结果不再命中，按原过期策略清理 |
| 只取总数 | `limit=-1` 和 `limit=0` 均不执行明细查询，也不提示下一页。总数为 4 时不标记为空，总数确认为 0 时保留 `NO_MATCHING_ROWS` |

### 验证范围

`QueryEngineBindingRegressionTest` 的 17 项已纳入 `scripts/field-binding/run_gate.py` 的默认必跑集。五库扩展回归沿用上轮用例，每库增加 `ViewerModelMeasureHavingTest`。支持窗口函数的四库另跑 `QueryEngineDeepReviewTest`，SQLite 再跑 `CalculateMvpIT`。MySQL 5.7 对窗口明细和依赖窗口的后聚合分别断言能力错误。其余四库执行实际排序并检查首行。

首轮 SQL Server 上两个操作数都转成 `DECIMAL(38,10)` 后，行公式求均值只得到 3.666666。改为在除法前乘十进制常量 `1.0`，保留原精度断言，复测 `11/3` 和 `8/3` 通过。

五库验证对照 Surefire XML 检查必跑测试类和执行数量，四个外部数据库还通过了 JDBC 身份断言。最终源码合计 2,009 项全部通过，失败、错误和跳过均为 0。

| 数据库 | 通过 |
|---|---:|
| SQLite | 618 |
| MySQL 5.7 | 320 |
| MySQL 8.0.44 | 367 |
| PostgreSQL 15 | 367 |
| SQL Server 2022 | 337 |

使用 `mvn -B -ntp -pl addons/foggy-dataset-model-cache -am test -DskipITs` 验证缓存模块及依赖链。5,104 项中通过 5,102 项，无失败或错误。引擎 4,125 项和缓存模块 142 项全部通过。FSScript 的两项 `classpathStarBundleShouldAllowSiblingImportFromExplodedClasses` 沿用 Windows 跳过条件。

`QueryCacheSemanticsTest` 在 Caffeine 和独立 Redis 7.4.9 上各通过 16 项。新增两项分别只开启 L1 或 L2，以确定性计算的重复命中为对照，检查 `NOW()` 连续请求的实际命中标记。Redis 另通过两项目录与缓存生命周期测试和一项跨 JVM 测试，共 19 项。缓存使用内存 SQLite 数据，与上述五库统计分开。

## 5c0eb920 第二轮审查的十项修复

在基线 `5c0eb920` 上使用同一个四行仓库模型，15 项定向测试在五库共执行 75 次。其中 38 项返回错误结果，21 项 SQL 执行失败，13 项通过，3 项因 MySQL 5.7 不支持窗口函数而跳过。

| 问题 | 处理方式与验收值 |
|---|---|
| 1. 比率的分母引用明细列 | 分组公式识别请求指定的聚合，函数参数内保留行值。A 仓 n=3、m=8、n/m=0.375，全量比率 0.25。关闭合计时同样验证分母 |
| 2. 复合聚合漏分组 | 自动分组单独记录公式包含聚合的事实。多聚合公式加括号、使用命名计算字段或包在 IF 中仍按仓库输出两行 |
| 3. 窗口隐藏输入改变行数 | 明细窗口直接读取隐藏依赖。按件数倒序排名保留 4 行，排名为 1、1、3、3 |
| 4. 分区求和提前分组 | 分区或带窗口定义的 SUM 不触发基础层自动分组。去掉 id 后 A 仓仍有 3 行，每行分区总数为 8 |
| 5. 派生公式拆分分组 | 分组判断读取属性和直接别名上的显式聚合。n+1 在 A 仓等于 9，合计为 13。id 按行计数后加一得到 4 |
| 6. 改名丢失默认聚合 | 纯别名保留模型的默认聚合。用户显式指定原列或别名为分组键时保留行值。orderPieces 改名后仍按仓库输出 2 行，明细合计 MAX 为 4 |
| 7. 小计维度次序颠倒 | 按第一分组字段定位展示别名。即使 id 在投影中排在 wh 之前，也只生成 A、B 两条仓库小计 |
| 8. SQL Server 整数均值截断 | AVG 内部先提升整数输入精度，覆盖显式函数、groupBy 和派生公式。A 仓均值为 8/3 |
| 9. SQL Server 均值合计精度 | 合并 SUM 和非空 COUNT 时复用普通除法的十进制提升规则。按组重算的合计与直接计算的 11/3 在 1e-9 容差内一致 |
| 10. 计算列数值参数不一致 | HAVING、窗口和后聚合过滤按投影类型处理标量、列表、区间端点。SQLite 绑定整数或实数，其他方言保留十进制精度。数值 8 和字符串 "8" 的查询结果一致 |

查询缓存键版本由 v7 更新为 v8，防止同一请求读取修复前的结果。旧条目按原过期策略清理。

### 第二轮验证

`QueryEngineFollowupReviewTest` 将 15 条复现固化为回归测试，另补隐藏分区列和排名区间、条件聚合、显式均值与派生值、小数列表过滤、按改名度量分组 5 项。`scripts/field-binding/run_gate.py` 在每个数据库都要求该类执行。MySQL 5.7 的窗口相关用例检查明确的能力错误，支持窗口的四库核对实际查询结果。

全量检查中另外覆盖了以下边界。

- `RuntimeComposeGovernanceIntegrationTest` 确保窗口分区与计算使用内部列名。外层组合查询按公开列名 `categoryOut` 读取，累计值为 30 和 70。
- `F4ColumnObjectIT` 检查字段对象改名后，按源字段分组仍返回 9 行。语义接口接受已选择字段的原名和普通别名，两种写法都保留显式分组键。
- `SqlFormulaSupportTest` 补测日期列表的 JDBC 日期转换，并确认非法数值触发包含字段名的 `slice.value` 校验错误。

沿用上轮五库扩展集，每库增加 20 项查询回归。逐库核对 Surefire XML、必跑类和执行数量，四个外部数据库也检查 JDBC 身份。共 2,109 项全部通过，无失败、错误和跳过。

| 数据库 | 通过 |
|---|---:|
| SQLite | 638 |
| MySQL 5.7 | 340 |
| MySQL 8.0.44 | 387 |
| PostgreSQL 15 | 387 |
| SQL Server 2022 | 357 |

另用 SQLite 配置显式选择 `foggy-dataset-model-engine` 测试源码中的全部 41 个 `*IT.java` 类，传入 `-Dv933.expectedDatabase=sqlite`，514 项均通过。独立 Redis 7.4.9 上的 `QueryCacheSemanticsTest`、`QueryCacheLifecycleRealQueryIT` 和 `RedisCrossJvmCacheIT` 共 19 项均通过。各批次存在重叠，分开计数。

在 Windows 上用 Java 17 执行 `mvn -B -ntp -fae verify`，44 个模块全部成功。逐模块核对本次 Surefire XML 与 Maven 汇总，Java 测试共 6,717 项，通过 6,705 项，失败和错误均为 0。引擎模块 4,147 项全部通过。其余模块跳过 12 项，其中 9 项需要符号链接权限，2 项在 Windows 禁用，1 项需要另行配置跨仓库 CLI 图片导出环境。两个控制台的前端测试分别通过 12 项和 38 项。

单独校验本仓库的 `current-main.json` 通过。包含本机相邻 `foggy-runtime-cli` 工作区的版本检查未通过。清单要求 CLI 0.1.22、Launcher 0.1.18、分析技能 0.1.17，本机对应版本为 0.1.26、0.1.24、0.1.18。本次保留原版本声明。

## bffe6efe 第三轮审查的九项修复

在基线 `bffe6efe` 上，13 条语义查询在五库共运行 65 次，57 次失败，4 次通过，MySQL 5.7 跳过 4 次。另有 4 次 SQLite 时钟查询复现缓存误命中。

| 阶段 | 审查项 | 行为与验收值 |
|---|---|---|
| 窗口与缓存 | 1. 窗口前错误去重 | 保留完整窗口输入，结果过滤后只按公开列去重。A 仓分区和为 8，B 仓为 4，各一行。只选行号时保留 1 至 4。SQL Server 分页包装只包裹最终查询，保留前置 CTE |
| 窗口与缓存 | 9. HAVING 引用窗口 | 支持窗口的数据库在执行前拒绝直接引用、传递引用以及逻辑组内的右值引用，提示使用 `postSlice`。MySQL 5.7 优先返回窗口能力错误 |
| 窗口与缓存 | 8. 当前时间误命中 | L1 与 L2 均绕过 `TIME()`、`TIME('now')`，固定时间字面量仍可命中。查询缓存键由 v8 升至 v9，已有条目按原策略过期 |
| 分组与类型 | 2. 原名与改名分组不一致 | 显式无操作的分组项保留行值。按仓库和件数分组返回 3 行，按件数分组并求和返回 2 行。自动补入的列继续使用模型默认值，两类请求的缓存键不同 |
| 分组与类型 | 5. 内联表达式覆盖已有列 | 显式选择 `warehouse` 后再用该名称输出聚合时，返回 `COLUMN_OUTPUT_ALIAS_COLLISION`。单独选择 `SUM(pieces) AS pieces` 仍然有效 |
| 分组与类型 | 6. 混合公式读取任意明细 | `SUM(pieces)/orderPieces` 中的分母未分组且未指定聚合时，返回 `UNAGGREGATED_MEASURE`。为分母指定 SUM 后与显式双 SUM 的明细一致，合计为 0.25 |
| 分组与类型 | 3. 均值过滤截断 | 按聚合结果类型处理 HAVING。以 2.8 为上界能保留 A 仓。原名、普通改名及内联 AVG 的标量、区间和列表比较保留小数 |
| 分组与类型 | 7. SQL Server 均值截断 | ABS 保留整数类型信息，AVG 在聚合前提升精度。样例中 A 仓的 `AVG(ABS(orderPieces))` 与直接 AVG 一致，为 8/3 |
| 小计与合计 | 4. 负号丢失或极值反转 | 以非空数量加权合并均值再施加外层负号。已取负的极值按反向比较合并。A 仓的负均值、负最大值、负最小值依次为 -16、-4、-2。关闭全量合计时，四行同页的负均值为 -52/3 |

### 等价性和兼容性

`QueryEngineBoundaryReviewTest` 包含 20 项测试，已加入 `scripts/field-binding/run_gate.py` 的五库必测清单。等价查询对照涵盖原名与改名、隐藏与公开窗口输入、窗口去重与分组求和、整页与分页拼接、开关合计、显式操作与内联聚合、页内小计与直接聚合。支持窗口的四库对比实际结果，MySQL 5.7 检查能力诊断。

首轮扩展验证发现 Pivot 辅助汇总以空操作传递指标，依赖旧版分组行为。主查询和辅助汇总现在共用指标操作解析。大域传输测试显式指定 `COUNT_DISTINCT`，沿用原有 501 个绑定参数和独立 SQL 的行数、值断言。SQL Server 的方言测试同时覆盖 CTE 后带排序与不带排序的 DISTINCT 分页。

### 第三轮验证

五库扩展回归共 2,209 项，均通过，无跳过或遗漏的必测类。各库数字已按本次 Surefire XML 复核。

| 数据库 | 通过 | 其中本轮查询用例 |
|---|---:|---:|
| SQLite | 658 | 20 |
| MySQL 5.7 | 360 | 20 |
| MySQL 8.0.44 | 407 | 20 |
| PostgreSQL 15 | 407 | 20 |
| SQL Server 2022 | 377 | 20 |

使用 SQLite 配置显式执行引擎的全部 41 个 `*IT.java` 测试类，514 项通过，没有失败、错误或跳过。五库、集成测试与默认构建的范围存在重叠，分别统计。

从基线逐批应用改动后，在隔离副本上重复运行同一组定向测试。第一阶段覆盖窗口和缓存，共通过 313 项。第二阶段加入分组、类型和 Pivot，累计通过 322 项。第三阶段加入负号与小计，累计通过 326 项。各阶段均无跳过。

`QueryCacheSemanticsTest` 在 Caffeine 和 Redis 上分别通过 22 项。独立 Redis 7.4.9 另通过两项缓存生命周期测试和一项跨 JVM 测试，共 25 项。缓存测试使用 SQLite 模型。

Windows 与 Java 17 下执行 `mvn -B -ntp -fae verify`，44 个模块全部成功。逐模块核对本次 Maven 汇总和 Surefire XML，Java 共 6,744 项，通过 6,732 项，无失败或错误。引擎模块 4,168 项全部通过。其余模块跳过 12 项，其中 9 项需要符号链接权限，2 项在 Windows 禁用，1 项需要另行配置跨仓库 CLI 图片导出。Analytics Console 和 Runtime Console 的前端测试分别通过 12 项、38 项。

`scripts/current-main/verify_current_main.py` 在仅含本仓库的隔离副本中通过。额外检查本机相邻的 `foggy-runtime-cli` 工作区时，清单要求的 CLI、Launcher 和分析技能版本分别为 0.1.22、0.1.18、0.1.17，本机版本分别为 0.1.26、0.1.24、0.1.18。跨仓库版本检查未通过，本轮未改动版本声明或相邻仓库。

## P0-A　共享表达式分析

在基线 `e36f464d` 上先运行 17 项 `ExpressionConsistencyTest`。6 项断言失败、3 项执行报错。随后补充直接 JDBC 入口的测试。完整规则见[引擎字段绑定与计算依赖](../../../architecture/engine-field-binding-and-dependencies.md)。

| 场景 | 修复与验收条件 |
|---|---|
| 常量改变分组或重名判断 | 内联、请求命名和预定义公式按实际调用判定。字符串 `'SUM('`、`'MAX('` 和无关文本均得到 A=4、B=4。字符串或推断出的 agg 不能放行重名，真实的 `SUM(pieces) AS pieces` 可用 |
| 已选指标名、窗口名出现在字符串里 | 请求校验只用实际列引用建立依赖。保留真正的同层指标拒绝、窗口依赖链和原始错误路径 |
| 单个聚合外的括号影响占比 | 内联、命名、显式后聚合及占比简写交叉检查。支持窗口的四库返回 2/3 和 1/3，n 合计 12。MySQL 5.7 保留窗口能力错误。复合公式仍不能冒充单个聚合 |
| 缓存与编译顺序 | 编译前后指标识别一致，改写表达式不复用旧树。L1、L2 键版本由 v9 升至 v10，旧条目正常过期。对照禁用缓存、冷查询和命中结果 |

本批未改动 CTE 输出名选择、投影绑定、CALCULATE 分区规则或隐藏窗口输入的聚合方式。未开放新的公式语法。

首轮全量测试中，给直接 JDBC 路径补加内联来源标记使 `CalculatedFieldTest` 的两项重名保护失效。已撤回该改动并保留原测试。经语义预处理的真实聚合仍允许使用来源名。绕过预处理直接调用引擎时仍要求独立别名，新增测试实际执行生成的 SQL 并校验冲突错误码。

### P0-A 验证

2027-01-02 在最终源码上使用 `scripts/field-binding/run_gate.py` 的真实 JDBC 夹具，沿用第三轮扩展清单。新增 `ExpressionConsistencyTest` 为五库必跑项，SQLite 门禁还增加 `SqlExpressionAnalysisTest` 与 `QueryRequestValidationStepTest`。本次 SQLite 扩展验证额外执行 `CalculatedFieldTest`，共 33 项。

| 数据库 | 通过 | 其中表达式一致性测试 |
|---|---:|---:|
| SQLite 3.42.0 | 746 | 18 |
| MySQL 5.7.44 | 378 | 18 |
| MySQL 8.0.44 | 425 | 18 |
| PostgreSQL 15.17 | 425 | 18 |
| SQL Server 2022 16.00.4236 | 395 | 18 |
| 合计 | 2,369 | 90 |

各库的 Surefire XML 与运行汇总相符，无失败、错误、跳过或缺失的必测类。另在 `RowFormulaMeasurementQuery` 上重放 300 次基线请求。四库 64 次占比查询恢复正确数值，MySQL 5.7 的 16 次恢复 `WINDOW_RESULT_STAGE_WINDOW_FUNCTION_UNSUPPORTED`。其余 220 次按仓库及输出名对齐后，值、总数、合计和错误结果均与基线一致。探索请求与测试项分开统计。

SQLite 显式运行引擎 41 个 `*IT.java` 类，514 项通过。缓存模块的 Caffeine 批次通过 47 项，Redis 7.4.9 批次通过 27 项。两者均包含 24 项 `QueryCacheSemanticsTest` 和 2 项 `QueryCacheLifecycleRealQueryIT`。Caffeine 批次另包含指纹与数据源隔离测试，Redis 批次另包含跨 JVM 测试。上述批次和默认构建有重叠，不累加。早期并行编译时出现缺类错误，最终结果只采纳独立目录内串行执行且与当前源码一致的批次。

Windows、Java 17 下执行 `mvn -B -ntp -fae verify`，44 个模块全部构建成功。Java 测试共 6,773 项，通过 6,761 项，跳过 12 项，无失败或错误。其中引擎 4,194 项全部通过。另有 Analytics Console 12 项、Runtime Console 38 项前端测试通过。

跳过项中，9 项依赖当前环境无法创建的符号链接，2 项在 Windows 上禁用，1 项需要显式指定 CLI。单独补跑最后一项时，本机 CLI 0.1.26 缺少 `query export-image` 命令。使用交付记录指定的 CLI 分支 `codex/query-image-export`（`d4a0429`）在独立目录复验通过，实际通过 HTTP 导出表格、柱状图和折线图三张 PNG。补跑不计入 Maven 通过数。

额外执行 `scripts/current-main/verify_current_main.py`。独立副本校验通过，联检相邻 CLI 仓库时版本不一致。清单中的 CLI、Launcher 和分析技能版本依次为 0.1.22、0.1.18、0.1.17，相邻仓库为 0.1.26、0.1.24、0.1.18。本批保留原清单和相邻仓库。

## CTE 输出名解耦与 P0-B1 投影绑定

从 `eb099b40` 起分两次交付。先保留公开的 CTE 名称入口，移除公式和阶段规划器对 JDBC 引擎的反向引用。对照名称优先级、方言引用符、绑定顺序和实际结果。第二步在请求内按投影绑定操作，区分显式分组、用户聚合、自动补项和模型默认值。以原名与别名、同源多操作、公式、HAVING、排序、合计和隐藏依赖的等价查询验收。两批均保持原有语义与缓存版本。CALCULATE 分区和隐藏窗口重复聚合的行为修复分别留给 P0-B2、P0-B3。

### CTE 解耦验证

将未加引号的名称选择提取到 `CteProjectionNames.outputOf`。原公开静态方法保留并委托。两个表达式入口分别按方言加引号，阶段规划器只记录名称。三处均已移除对 `JdbcModelQueryEngine` 的引用。

SQLite 改造前 49 项通过，改造后扩大到 287 项，均无失败、错误和跳过。改造前 JDBC 日志中的 22 种 CTE SQL 共 32 次，在改造后日志中均逐字匹配。新增 9 组名称优先级断言，覆盖 null、空串和空格。真实查询比较 LAG 输入列公开和隐藏时的结果，运行合计对照手写 SQL，并断言 slice、postSlice 参数绑定顺序。五库门禁复用窗口等价查询，SQLite 另跑名称测试。

### P0-B1 投影绑定验证

以 CTE 提交 `07c403e0` 为起点。先运行 46 项基线测试，再将主投影、公式、分组判断、HAVING、窗口依赖与排序接入请求内绑定。保留原有公开方法、字段权限和缓存键 v10。最终 SQLite 定向回归 438 项通过。CTE 提交生成的 85 种 SQL 共 228 次，在新日志中均逐字匹配。

新增 `ProjectionBindingTest` 和 `ProjectionBindingConsistencyTest`。前者覆盖直接改名链、循环、分组键、模型默认值、过滤类型、请求隔离和内部引用。后者在 `RowFormulaMeasurementQuery` 中分别打开和关闭合计，真实执行以下查询。

| 场景 | 核对结果 |
|---|---|
| 原名和别名分别指定 SUM | 只在 n 指定时，A 仓 `n+1` 为 9，`orderPieces+1` 为 5。原名指定时，两者均为 9 |
| HAVING 大于 5 | 只在 n 指定 SUM 时，按 n 筛出 A 仓，按原名无结果 |
| 同源 n 取 SUM、m 取 MAX | 交换列顺序后，A 仓仍为 8、4，合计仍为 12、4。按 n 和 m 各自排序，验证不同结果顺序 |
| AVG 过滤 | 原名和别名均接受数字与字符串小数阈值，均筛出 B 仓 |
| 聚合内外同时引用来源 | 显式 SUM 时，`SUM(orderPieces)+orderPieces` 与两个 SUM 相加均为 A 仓 16、B 仓 8 |

### 两批改造的联合验证

在相同源码的隔离目录执行扩展五库测试。Surefire XML、执行汇总和必测类清单逐库相符，均无失败、错误、跳过或缺失类。窗口能力不支持时检查拒绝结果。

| 数据库 | 通过 | 其中 P0-B1 等价查询 |
|---|---:|---:|
| SQLite 3.42.0 | 811 | 10 |
| MySQL 5.7.44 | 389 | 10 |
| MySQL 8.0.44 | 436 | 10 |
| PostgreSQL 15.17 | 436 | 10 |
| SQL Server 2022 16.00.4236 | 406 | 10 |
| 合计 | 2,478 | 50 |

另将 P0-A 的编译产物与本轮引擎在每库同一实例上分别重放 78 次架构评审请求。共 390 对，按无序行集、字段、总数、合计、拒绝信息或 JDBC 状态及错误码比较，无差异。214 对返回数据、146 对被拒绝、30 对产生相同 JDBC 异常。重放用于检查兼容性，未计入通过数。

保留两个已知问题。P0-B2 的 `calcMetric` 在 SQLite 仍返回 8 和 4，期望均为 12。MySQL 8、PostgreSQL 和 SQL Server 打开和关闭合计均抛出异常，共 6 对。P0-B3 的已聚合隐藏窗口输入在支持窗口的四库中共 24 对异常，涉及 SUM、MAX、AVG。MySQL 5.7 保留能力拒绝。

SQLite 显式执行全部 41 个引擎 IT 类，514 项通过。Caffeine 47 项、Redis 7.4.9 含跨 JVM 测试 27 项通过。两份验证副本和工作区的 P0-B1 源码、测试及脚本逐文件校验相符。各测试批次存在重叠，不累加。

Windows、Java 17 下执行 `mvn -B -ntp -fae verify` 用时 11 分 08 秒。44 个模块全部成功。Java 测试共 6,799 项，通过 6,787 项，跳过 12 项，失败和错误均为 0。引擎模块 4,220 项全部通过。Analytics Console 和 Runtime Console 的前端测试分别通过 12 项、38 项。

9 项需要符号链接权限，2 项在 Windows 上禁用，1 项需要配套 CLI。最后一项使用 CLI 提交 `d4a0429` 单独补跑通过，HTTP 实际导出表格、折线图和柱状图三张 PNG。补跑未计入 Maven 通过数。额外的 `current-main` 检查在隔离副本通过，联检相邻 CLI 时仍有 P0-A 记录的三项版本差异，未修改版本清单或相邻仓库。

## P0-B2 和 P0-B3

基线为 `3248f2ed`。先修正 CALCULATE 实际分组键的解析及 REMOVE 校验，再修复已有聚合结果作为隐藏窗口输入时的重复聚合。两批分别隔离旧结果缓存，保留字段权限、系统过滤和方言限制。通过实际查询、冷热缓存、五库重放和全量构建验收。

### P0-B2 分区与 REMOVE

先编译普通投影，按依赖顺序延后 CALCULATE 和依赖它的公式。根据实际选择的列和 `ProjectionBinding` 确定分组键。保留显式键，排除度量、窗口、未选择及被排除的来源列。REMOVE 与剩余分区共用这份清单，原选择清单和系统约束独立保留。直接改名和派生键不能绕过系统过滤。L1、L2 缓存键从 v10 升至 v11。

基线新增 7 项分区对照中有 6 项失败。最终 SQLite 定向回归 448 项、Caffeine 缓存回归 48 项全部通过，包括 8 项分区一致性测试及 16 项 CalculateMvpIT。显式 SUM、内联 SUM、自动分组、默认 MAX 和只选择总计列均得到两个 12。移除 id 后按仓库分别为 8、4。显式无操作的度量仍可作分组键。另测排除列、改名、合计开关、系统约束和禁用缓存、冷查询、热命中。

### P0-B3 窗口输入复用

以 P0-B2 提交 `f1244ed4` 为基线，新增 9 项 `WindowInputConsistencyTest`，修复前 7 项发生 JDBC 异常。结果阶段按统一的 CTE 名称规则查找已投影的输入。补入隐藏依赖时，已聚合的表达式直接沿用，行级度量按分组操作聚合一次。明细窗口仍读行值，原有的同层嵌套聚合及对窗口结果重新聚合的限制保持不变。L1、L2 缓存键由 v11 升至 v12。

SQLite 定向回归 471 项、Caffeine 缓存回归 50 项全部通过。按仓库升序执行 LAG，B 仓的 SUM、MAX、AVG 前值分别为 8、4、8/3。隐藏指标与公开指标裁掉该列后的结果一致。另测同源不同操作、多次引用同一输入、分页、distinct、窗口前后筛选、只取总数和隐藏字段授权。先缓存公开查询再执行隐藏版，验证缓存命中后明细和合计仍不包含内部列。

### P0-B2 和 P0-B3 联合验证

逐库核对 Maven 汇总、必测类和 Surefire XML，均无失败、错误、跳过或缺失类。MySQL 5.7 的窗口用例检查现有能力拒绝。

| 数据库 | 通过 | 其中分区一致性 | 其中窗口输入一致性 |
|---|---:|---:|---:|
| SQLite 3.42.0 | 830 | 8 | 9 |
| MySQL 5.7.44 | 406 | 8 | 9 |
| MySQL 8.0.44 | 453 | 8 | 9 |
| PostgreSQL 15.17 | 453 | 8 | 9 |
| SQL Server 2022 16.00.4236 | 423 | 8 | 9 |
| 合计 | 2,565 | 40 | 45 |

与 `3248f2ed` 在每库同一实例上分别执行 78 个请求。逐项比较无序行集、返回字段、总数、合计、拒绝信息或 JDBC 状态及错误码。390 对中仅 40 对发生预期变化，另 350 对一致。重放结果单列，不计入测试项。

| 变化 | 对数 | 验收依据 |
|---|---:|---|
| SQLite 分区错数修正 | 2 | 开关合计时，显式 SUM 移除仓库键后均为 12、12 |
| 其他三库显式 SUM 的 JDBC 异常消除 | 6 | 同一查询每仓总计为 12 |
| 内联 SUM 不再误作分区键 | 8 | 四库均由拒绝改为正确返回，件数列与显式 SUM 一致 |
| 隐藏窗口输入的 JDBC 异常消除 | 24 | 四库三种操作和两种合计模式下，公开与隐藏投影等价 |

重放最终返回数据 252 对，保留既有拒绝 138 对，JDBC 异常为 0。SQLite 另行执行全部 41 个引擎 IT 类，516 项通过。

缓存批次 Caffeine 51 项、Redis 7.4.9 含跨 JVM 测试 31 项全部通过。两份隔离副本和工作区逐文件校验一致。各批次与全量测试存在重叠，不累加。

首次全量构建中，`QueryModelLoaderSingleFlightTest.syntheticCallersShareOneFactoryBuildAndPublication` 在等待 99 个并发调用者时超时。该类在 3 个独立 JVM 中分别复跑 4 项，全部通过。未修改并发代码、测试或超时配置。随后从根目录重新执行 `mvn -B -ntp -fae verify`，用时 9 分 17 秒，44 个模块全部成功。Windows、Java 17 下 Java 测试共 6,820 项，通过 6,808 项，跳过 12 项，无失败或错误。引擎 4,237 项全部通过。Analytics Console 和 Runtime Console 分别通过 12 项、38 项前端测试。

9 项依赖符号链接权限，2 项在 Windows 上禁用，1 项需要指定 CLI。最后一项使用 CLI 提交 `d4a0429` 单独复验通过，实际导出三张 PNG。额外的 `current-main` 校验在隔离副本中通过，联检相邻 CLI 时仍有此前记录的 CLI、Launcher 和分析技能版本差异。本批未改动版本清单和相邻仓库。
