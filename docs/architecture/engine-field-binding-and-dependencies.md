---
doc_type: architecture
intended_for: engine maintainers
purpose: Define the current internal field identity and calculated dependency boundaries.
---

# 引擎字段绑定与计算依赖

字段身份分为来源 ref、查询 name 和输出 alias。绑定保留实际 QM 列及来源 owner，
不能用输出字符串推断权限、聚合类型或维度角色。alias 不是通用输入同义词。

`QmColumnNaming` 管理实际 QM 列的命名与元数据来源；`QueryFieldBindings` 在结果投影边界
解析输出键。普通查询 schema.name 对应 items 键，必要时 queryName 保留查询标识。
pivot 主数据、domain、属性查询、层级 skeleton、非可加总计及 SQL 下推在边界转为逻辑键，
对外轴与 metric 名称保持查询标识。聚合语义从实际 QM 绑定取值，不能把 AVG 等总计改成求和。

`CalculatedFieldDependencies` 统一收集 expression、partitionBy、windowOrderBy 及传递公式依赖。
语义权限、物理列映射、元数据可见性、公式注入复用该规则；非法解析和循环依赖明确失败。
已有后聚合表达式沿用原规范化器。依赖注入不会自动把依赖字段加入最终投影。

`SqlExpressionAnalysis` 从当前 SQL 表达式树收集列引用、聚合和窗口调用。
字符串常量不产生依赖。每次引用单独记录是否位于聚合参数内，例如 `SUM(x) / x` 的两个 x。
自动分组可以从公式内的单次聚合推断类型，结果阶段的单个聚合别名则要求解开透明括号后根节点为聚合调用，
且没有窗口选项。`CALCULATE` 自行处理内部聚合，来源列和 `REMOVE` 字段仍参与依赖检查。
请求改写表达式时清除旧编译树，窗口展开后用新树重新收集依赖。分析不保存模型列、权限或缓存决定。

请求校验从列清单识别聚合别名，JDBC 规划和缓存指纹还检查请求中的计算字段。
这些入口共享结构规则，各自保留原来的名称可见范围。语义查询预处理标记的内联列只有实际包含聚合时
才可沿用已有列名，自动推断的聚合类型本身不能允许重名。跳过预处理直接调用 JDBC 引擎时仍要求别名不重名。

已选表达式的 ORDER BY 输出别名追溯来源校验，不因此扩展 columns/slice/groupBy 的输入合同。
不同已选字段争用输出键时拒绝，避免结果 Map 静默覆盖。

成员入口由 `MemberFieldBinding` 将源 QM 查询 name 或无歧义维度路径解析到真实 owner。
`QM#完整维度路径` 是 synthetic 模型身份，嵌套成员直接查询目标维表，包含未被事实引用的成员。
显式 `QM#root` 仍可查询根及子树字段；输出 alias 不成为新的通用输入名称。
synthetic 实例固定编译时的源 QM，MEMBER_QUERY、行谓词与 TM/QM 成员权限均针对该实例求值。
字段白名单映射到完整的相对子树字段名；普通 QM 保持原有维度权限分组规则。
自动生成的旧列不能重新开放已隐藏的 renamed 投影，物理列拒绝不会在转换中被清空。
无法映射到目标成员查询的源行权限明确拒绝，不能通过丢弃谓词扩大数据范围。

成员 patch 的 `visibleColumns` / `allowedHierarchyOps` 用 null 表示未声明，空列表表示禁止；
visibleColumns 中未知字段明确失败。同一维度仍以 QM 覆盖 TM。祖先成员入口引用子树的选择、
筛选、排序、分组、计算字段（含窗口）依赖时，叠加沿途子维度策略；不同维度约束取交集，
强制谓词转换为相对完整路径并 AND。仅查询父自身不引入子级过滤，独立子入口不反向继承父级。
无法重定位的子级 SQL queryBuilder 明确拒绝祖先入口，使用独立子入口执行原策略。
最终成员权限检查在 system/external patch 之后，递归覆盖 slice、having、postSlice 的层级操作。
客户端 external patch 单独校验语义/物理字段依赖，不能利用后置合并绕过权限；可信内部行谓词保持既有权限。
用户条件中的 `$expr` 和 `$field` 同样展开为来源依赖；被 exColumns 排除且无其他使用的子列不激活子策略。

Viewer 从 `MemberBindingService` 获取当前完整维度路径及真实 id/caption 查询名，不截断路径、
不以输出 alias 推导查询字段，不缓存模型名对应的层级元数据。主查询与已选回填均经 QueryFacade
并透传 authorization / namespace；字段描述只有执行授权查询成功后才返回。签名链接仍使用原查询作用域。

这些组件属于 model-engine 内部。公共 Model SPI v2、namespace、catalog、原子刷新和缓存身份
不因此增加接口或改变生命周期。模型刷新及受影响旧结果缓存失效仍遵循既有发布流程。

当前实现及兼容说明见[字段名称合同](../dev-guide/qm-field-names.md)和
[修复工作项](../9.5/9.5.5/workitems/BUG-field-binding-dependencies.md)。

## 分组与结果阶段

自动分组从当前查询的输出、筛选、分组、排序和后聚合输入出发，沿计算字段依赖展开到
窗口参数、分区和排序列。声明但没有消费者的聚合不改变明细粒度。声明仍参与权限、语法
和循环引用检查。推断出的聚合操作只保存在本次查询的投影信息中，不写回调用方或模型
持有的计算字段。Java 调用方显式指定的 `agg` 仍然有效。

`GroupAggregations` 按请求区分三种来源。用户给出的 `groupBy` 项没有 `agg` 时，该列为分组键，
保留原值。用户指定的聚合操作优先于模型默认值。`AutoGroupByStep` 补入的投影带有内部标记，
未指定操作时仍可继承模型默认值。纯改名沿直接引用查找同一决定，算术式和窗口参数不会继承输出名的操作。
Pivot 的主查询和辅助汇总通过 `MetricAdditivityAnalyzer` 显式指定指标操作。

`GroupAggregations` 在编译公式前读取请求意图。`ProjectionBinding` 再按每次引用或选择绑定列、
直接来源和本次操作。两个投影即使指向同一个模型列，也有各自的操作和输出名。绑定仅在请求内使用，
不写回共享模型列。明细选择保留行值，分组选择区分实际键、常量、待聚合列、已聚合公式和窗口。
ORDER BY 沿已选投影与生成列的位置关系追踪别名，内部引用不因此获得对外输出名。

例如 `orderPieces` 默认取 MAX，选择 `orderPieces AS n` 时，若在原名上指定 SUM，直接改名
继承 SUM。若只在 n 上指定 SUM，公式和 HAVING 中的原名仍取 MAX。另选同源的 m 时，m 的操作
不受 n 影响。聚合参数内外按各自出现的位置绑定，COUNT 行数和 COUNT(列) 的非空计数仍有区别。

`SqlFragment.scalarInputs` 记录本层标量运算直接读取的列。进入聚合参数的引用和已被提升到聚合
操作的引用都已消费。JOIN 规划仍使用包含传递依赖的 `referencedColumns`。结果窗口读取前一级
输出符号，其参数、分区及排序列都要检查。JDBC 包装投影之前，`GroupedProjectionValidator`
按真实键的来源核对这些引用。比如只按仓库分组时，`SUM(orderPieces)+id` 和 `LAG(id)`
都报告 `UNGROUPED_COLUMN`，并给出依赖路径。将 id 作为键或在公式里显式使用 MAX(id) 均可。

同一层的聚合参数读取行值。若引用已聚合的计算字段且没有可回退的同名模型列，或在聚合参数内
再次调用聚合，则报告 `ILLEGAL_DOUBLE_AGGREGATION`。行级字段的聚合提示不会把行表达式
变成已计算的聚合。`CalculateExpressionAnalyzer` 沿已绑定别名传递 CALCULATE 来源和
`NULLIF(...,0)` 保护状态，区分同层的表达式展开与跨层的窗口输入。

`ProjectionBinding.Stage.CONSTANT` 仅用于能证明为常量且没有聚合操作的分组投影。字面量、
由常量组成的算术表达式及少量确定性函数保留 SELECT 原式，从分组和 CALCULATE 分区中省略。
零引用的函数如 NOW() 不自动归入常量。唯一的键是常量时，带指标的查询通过
`HAVING COUNT(*) > 0` 保留空输入的零行结果，只有常量投影时使用 DISTINCT。

处理 `CALCULATE(SUM(...), REMOVE(...))` 时，先按依赖顺序编译普通投影，再编译 CALCULATE
和使用其结果的公式。对每个实际选择的列，只有分组键参与 REMOVE 校验和窗口分区。用户显式
分组的列即使默认取 MAX，也保留为键。指定 SUM 的指标、已聚合的公式、窗口和被排除的列
均不进入分区。REMOVE 先校验可引用的分组键名，随后按绑定来源移除该键的全部直接改名。
同时显示原名和一个或多个别名不会增加分区。独立的表达式键仍然保留，移除最后一个键后
生成 `OVER ()`。每个被移除的键都检查系统过滤，改名不能绕过限制。

内联表达式替换投影前先检查输出名冲突。聚合参数内的列引用取行值。聚合表达式在参数外引用度量时，
该度量必须有明确的分组键或聚合操作。过滤值按投影结果类型转换，例如整数列的均值可以使用小数阈值。

`CteProjectionNames.outputOf` 返回前一阶段的输出名。对于 `DbQueryColumn`，非空 name 优先。
其余情况优先取非空 alias，再回落到 name。阶段计划记录原名，SQL 渲染时由方言加引号。
公开入口 `JdbcModelQueryEngine.getCteProjectionAlias` 继续委托给该方法。

`CalculatedDbColumn.resultStageDepth` 决定产出层。深度 0 包含分组 SELECT 内的 CALCULATE
及其同层标量，深度 1 为结果窗口，更深的层为消费前级符号的标量。原有 CTE 标记读写同一深度。
`hasWindow()` 用来判断分组、前置筛选与合计的限制，`isResultStage()` 用来安排 CTE。
JDBC 聚合包装后，结果准备沿来源映射找回产出层。显示 CALCULATE 与隐藏 CALCULATE 在基础查询中
按相同规则生成。后续 LAG、分区或排序只读取已产出的列。需要在结果标量中使用 CALCULATE 时，
先将其命名为分组字段。直接在结果层展开底表计算会被拒绝。

分组窗口及其派生值的合计为 null，按公开投影保留键，隐藏输入不会进入合计输出。AVG 等独立
合计状态继续按原粒度计算。分组窗口不作为可合并公式重新展开到合计 SQL。

窗口引用的中间列未被选择时，结果阶段按前级输出名补齐隐藏依赖。已在前级完成的聚合公式
直接复用，分组查询中的行级度量才按本次绑定聚合。明细查询保留行值。隐藏列只供后级计算，
不会进入公开结果或合计。窗口读取命名聚合与在同一层嵌套聚合的校验规则保持独立。

明细查询同时选择窗口和 `distinct` 时，`QueryStagePlanner` 将去重放在最终投影。
窗口读取完整的明细，结果过滤在窗口计算后执行，隐藏依赖不参与去重。分页前的结果用于计数。
直接或间接依赖窗口值的条件使用 `postSlice`，在 `having` 中出现时拒绝执行。

分组校验只从实际分组投影收集键。公开表达式、进入 HAVING 的计算指标（含从 slice 提升的条件和
字段比较两侧）、排序和结果过滤所消费的窗口都在同一组键上检查。普通 WHERE 不受此约束。
隐藏输入不会扩大分组粒度。无效依赖在生成业务查询前返回 `UNGROUPED_COLUMN`，并保留公式位置和依赖链。

MySQL 的 HAVING 按已选计算分组键筛选时，使用该键在 SELECT 中的实际输出别名。
例如 `k = id + 1` 改名为 `adjusted` 后，HAVING 引用 `adjusted`。别名由方言引用，
且必须能唯一对应到已选键。SELECT、GROUP BY 和 WHERE 保留原表达式。
与聚合条件混用的 AND、OR 仍在 HAVING 中求值，分页与合计共用相同的条件。

最终排序若引用隐藏窗口，或需要用额外表达式模拟窗口值的空值顺序，结果阶段计划会记录对窗口输入的依赖。
此时 MAIN 保留窗口层，再按公开投影输出。普通窗口仍可合并，DISTINCT 依旧要求排序字段在公开投影中。

## 后聚合的分区和窗口边界

显式 `postAggregateCalculations` 和公式简写均可引用已选的内联聚合别名或命名聚合。
只声明指标而未选中时，返回 `POST_AGGREGATE_MEASURE_NOT_FOUND`。
例如选中 `n = SUM(orderPieces)` 并将其输出改名为 `z`，请求仍用 `n` 指定指标，
主查询和合计在后聚合层读取前级实际输出 `z`。仅含窗口的查询继续使用 CTE 投影名。

形如 `n / NULLIF(CALCULATE(SUM(n), REMOVE(id)), 0)` 的已选聚合别名占比，按表达式树识别。
转换时保留移除的键，等实际分组投影确定后，再与直接展开的 CALCULATE 共用移除资格、
来源去重和系统过滤校验。保留键使用前级输出名构造 PARTITION BY。移除所有键时使用全局分母。

文本中的 `SUM(n) OVER (ORDER BY n DESC)` 使用方言默认边界。同一排序值的行共享累计结果。
显式 `ROWS BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW` 和原有累计简写按行递增。
累计占比的分子应用相同规则。只按一个有重复值的指标排序时，逐行模式不承诺组内顺序。
对占比整体或分子乘以 100 的写法都保留该因子。单独对窗口累计和乘以 100 时保留数值格式和乘数。

`RANK() OVER (ORDER BY n DESC) * 100` 与把 100 写在左边等价。引擎先按原指标排名，
再对名次乘以 100，保留并列名次和跳号。省略 OVER 的 `RANK()` 仍使用第一个已选聚合指标。
乘数记录在内部的 `windowMultiplier`，输出格式仍为 `value`。结果过滤、分页和缓存读取缩放后的值。
例如原名次为 1、1、3、3 时，按缩放结果大于 150 过滤会保留两个 300。

## 聚合空值与结果过滤参数

聚合实参直接写 `NULL` 时，绑定器按函数处理该字面量。SUM、AVG、统计函数与
COUNT、COUNTD、COUNT_DISTINCT 使用同一个显式数值空值，主查询和合计均保留 SQL 的空值语义。
空输入的全局聚合仍输出一行，计数为 0、求和与平均为 NULL。分组查询没有分组时返回零行。
仅凭 `MIN(NULL)` 或 `MAX(NULL)` 无法确定输出类型，绑定器会在执行前返回
`UNTYPED_NULL_AGGREGATE`。需要保留输入类型时可以使用 `MIN(NULLIF(id,id))`。
直接指向无类型 NULL 的别名沿引用链保留这一属性，聚合时适用相同规则。
例如定义 `nil = NULL` 后，`COUNT(nil)` 和 `COUNT(NULL)` 都为 0。
类型转换仅作用于当前聚合的输入，保留引用和依赖关系。字符串 `'NULL'` 是普通文本。
有类型的全空列仍保留原类型，例如 `MIN(NULLIF(warehouse,warehouse))` 可正常执行。

先绑定内部调用的所有参数，包括 IF 的条件。若 IF 两个结果分支或 COALESCE 的全部参数
都是无类型 NULL，或 NULLIF 的第一实参为无类型 NULL，绑定器返回
`UNTYPED_NULL_EXPRESSION`。数值算术可用另一侧的已知数值确定类型，例如 `NULL+0`。
单独对无类型 NULL 取负或与它直接比较会返回同一诊断。判空时使用 IS_NULL 或 IS_NOT_NULL。

表达式推断区分无类型 NULL 字面量和类型未知的表达式。合并 COALESCE、IF 等返回分支时，
只跳过前者。整数与小数合并为数值类型，不能确定共同类型时保留 UNKNOWN。
NULLIF 继承首参类型。SQL Server 双参数 ISNULL 仅在首参为无类型 NULL 时继承替代值的类型。
这样 `AVG(NULLIF(id,0))` 和 `AVG(COALESCE(NULL,id))` 的整数实参在 SQL Server 上与
`AVG(id)` 一样先扩宽再聚合，主查询与 HAVING 均保留小数。文本分支的类型也传给结果过滤。

`postSlice` 按结果列的类型绑定参数。TEXT、STRING 列的比较值、IN 列表各项和范围的两个端点
均需使用字符串。例如 `LAG(warehouse)` 返回仓库名时，比较值 `"1"` 按文本处理，
数值 `1` 返回 `POST_AGGREGATE_SLICE_TYPE_MISMATCH`。可见列与隐藏列共用该规则。
数值列继续接受合法的数字字符串。判空使用 `is null` 和 `is not null`，列表和范围不接受空值。
标量别名与窗口结果沿用表达式的输出类型。例如 `LAG(COALESCE(NULL,warehouse))`
按仓库名的文本类型过滤。如果分支没有确定的共同类型，需要绑定比较参数的 `postSlice`
会返回 `POST_AGGREGATE_SLICE_TYPE_UNKNOWN`。判空操作不需要绑定比较参数。

## 编译与复用边界

L1 命中会直接复用已物化的行，公开投影顺序属于结果契约。查询指纹先按请求顺序记录公开列，
再追加计算定义签名，用 `calculatedFieldCount` 区分二者。普通定义保留声明顺序，后聚合输出
按引擎的规范化规则排列，显式声明在前，简写转换的输出按原顺序追加。这样同一查询编译前后
可以命中，交换输出列的请求则各自缓存。分组、条件、排序和授权身份仍使用各自的编码规则。
后聚合签名保留移除键、窗口边界和乘数。L2 仍以 SQL、参数和执行上下文识别请求。
缓存键版本同时作用于 L1 和 L2。v25 隔离聚合空值规则变更前的结果，v26 进一步隔离
未按文本输出类型校验过滤参数的缓存页，防止命中旧缓存后绕过新规则。
v27 隔离分支类型推断修正前的结果，v28 隔离遗漏排名乘数的结果。普通排名与乘以 100 的排名
分别缓存，乘数位于左侧和右侧的等价写法可以共用缓存。
v29 隔离结果类型未知时曾放行的过滤，v30 隔离空值别名和复合空值表达式规则变更前的结果。

Compose JOIN 的 on 左右键必须绑定到各输入计划的输出名，包含显式 alias、聚合输出和派生投影；
源 QM 字段存在不代表该阶段暴露了它。该检查是默认编译路径的不变量，与 G10 权限/同名列开关独立，
复用 `SchemaDerivation.validateJoinKeys` 的错误码和诊断。Runtime 保留阶段错误封装，额外通过
diagnostics.attributes 的 `composeErrorCode` / `composeErrorPhase` 暴露编译错误身份。

基础计划的显式 limit/start 由 Compose lowering 拥有：per-base planning 请求无分页，在权限、
过滤（含子查询条件注入）、聚合及结果阶段完成后，对最后的基础关系应用一次；之后才被 JOIN、
UNION 或 derived 消费。未声明分页的输入无默认上限。limit=0 为空集，仅 start 取余下行；
不同方言分别生成 LIMIT/OFFSET 或 TOP/OFFSET FETCH。普通 QueryFacade 执行分页流程不变。
这不赋予中间关系的 ORDER BY 最终输出顺序保证，最终顺序仍由消费者显式声明。

UNION 的每个操作数保留独立关系边界，不能把右侧嵌套 UNION/UNION ALL 平铺而改变去重。
两侧实际投影列数在 lowering 强制校验，与 G10 开关独立；仍按位置对齐，沿用左侧输出名。
省略 columns 的 derived 是 SELECT *，schema 继承输入，包含已经绑定的来源和歧义信息。
G10 嵌套 JOIN 保留既有字段来源，不把已绑定的基础来源覆盖为没有独立权限绑定的中间 JOIN。
这些修复不开放未知来源权限，也不扩大 name/alias 的查询输入合同。

派生阶段仅 start 在 SQLite/MySQL 使用各自的无上限 LIMIT 语法；SQL Server 无界排序通过
OFFSET 0 保持关系可嵌套，limit=0 使用 TOP (0)，避免非法 FETCH NEXT 0。权限仍先于空集生成校验。
SQL Server 窗口结果阶段的 CTE 提升仍未支持，维持明确拒绝；不能由本次分页修复推断支持。

`QueryFieldBindings.Projection` 在一次投影入口编译不可变绑定列表，保存查询表达式、输出键和
实际来源列；结果映射不再逐行查找模型。编译产物只用于该投影，不跨模型共享。

`CalculatedDependencyGraph` 在模型加载时编译直接依赖、基础依赖闭包与拓扑顺序。
`QueryModelSupport` 持有所属实例的图，按表达式及窗口字段的语义快照检测现有可变 DTO 的变化；
变化时先成功构建新图再替换。旧图不随 DTO 修改而变化，失败时不会返回旧图冒充新定义。
新模型实例具有独立图，不引入按名称缓存，也不改变 namespace/generation/refresh 的身份体系。

请求定义创建独立覆盖图，模型预定义公式继续优先。覆盖基础字段时重新计算传递闭包；
不能直接复用模型原有的闭包结果。模型循环在加载时拒绝；请求内临时 AS 自引用在注入阶段
只收集边，在实际权限依赖展开或后续 SQL 阶段按既有规则校验，避免拒绝合法聚合投影。
该图不保存 fieldAccess/deniedColumns 的权限决定；权限仍对每次请求独立求值。

SQLite/四数据库合同及实际 Launcher 冒烟入口见
[字段绑定门禁](../../scripts/field-binding/README.md)。正式发布脚本在创建 tag/release 之前执行
制品检查；失败、缺失报告或不匹配的 JAR 摘要均阻止发布。
