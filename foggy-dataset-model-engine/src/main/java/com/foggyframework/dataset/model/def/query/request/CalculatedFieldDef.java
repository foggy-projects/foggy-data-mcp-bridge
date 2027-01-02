package com.foggyframework.dataset.model.def.query.request;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.foggyframework.fsscript.parser.spi.Exp;
import io.swagger.annotations.ApiModel;
import io.swagger.annotations.ApiModelProperty;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;
import java.util.Map;

/**
 * 动态计算字段定义
 * <p>
 * 允许在查询请求中定义计算字段，通过表达式计算得到新的列值。
 * 表达式支持引用模型中的列（包括 formulaDef 列）和其他计算字段。
 * </p>
 *
 * <h3>示例</h3>
 * <pre>
 * {
 *     "name": "salesVsQuota",
 *     "caption": "销售额与配额差异",
 *     "expression": "totaldue - salesquota",
 *     "description": "年度总销售额减去年度销售配额"
 * }
 * </pre>
 *
 * <h3>支持的表达式</h3>
 * <ul>
 *     <li>算术运算: +, -, *, /, %</li>
 *     <li>比较运算: ==, !=, &gt;, &lt;, &gt;=, &lt;=</li>
 *     <li>数学函数: ABS, ROUND, CEIL, FLOOR, MOD, POWER, SQRT</li>
 *     <li>日期函数: YEAR, MONTH, DAY, DATE, NOW, DATE_ADD, DATE_SUB, DATEDIFF</li>
 *     <li>字符串函数: CONCAT, SUBSTRING, UPPER, LOWER, TRIM, LENGTH</li>
 *     <li>其他函数: COALESCE, NULLIF, IFNULL</li>
 * </ul>
 *
 * @author Foggy
 * @since 1.0
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@ApiModel("计算字段定义")
public class CalculatedFieldDef {

    /**
     * 字段名，在 columns/groupBy 中引用
     */
    @ApiModelProperty(value = "字段名", notes = "在 columns、groupBy 中引用此计算字段的名称", required = true, example = "salesVsQuota")
    private String name;

    /** Output key; defaults to the query name. */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private String alias;

    /**
     * 显示名称
     */
    @ApiModelProperty(value = "显示名称", notes = "计算字段的中文名称，用于结果展示", example = "销售额与配额差异")
    private String caption;

    /**
     * 计算表达式
     * <p>
     * 表达式中可以引用:
     * <ul>
     *     <li>模型中的普通列名</li>
     *     <li>带 formulaDef 的列名</li>
     *     <li>维度列: dimension$caption, dimension$id</li>
     *     <li>其他计算字段名（需在当前字段之前定义）</li>
     * </ul>
     * </p>
     */
    @ApiModelProperty(value = "计算表达式", notes = "支持算术运算、函数调用、列引用", required = true, example = "totaldue - salesquota")
    private String expression;

    /** A compiled tree belongs to exactly one expression, even when a request DTO is reused. */
    public void setExpression(String expression) {
        if (!java.util.Objects.equals(this.expression, expression)) {
            compiledExp = null;
        }
        this.expression = expression;
    }

    /**
     * 描述
     */
    @ApiModelProperty(value = "描述", notes = "计算字段的详细说明", example = "年度总销售额减去年度销售配额")
    private String description;

    /**
     * 聚合类型
     * <p>
     * 当计算字段表达式包含聚合函数时，可以指定聚合类型。
     * 支持的值: SUM, AVG, COUNT, MAX, MIN
     * </p>
     */
    @ApiModelProperty(value = "聚合类型", notes = "如 SUM, AVG, COUNT, MAX, MIN，用于autoGroupBy场景")
    private String agg;

    /**
     * Model-owned aggregation of a scalar row formula. Unlike {@link #agg}, this
     * does not make the expression an explicit aggregate or prevent callers from
     * choosing SUM/COUNT/AVG themselves. Not accepted from request JSON.
     * @since 9.5.5
     */
    @JsonIgnore
    private transient String defaultAggregation;

    /**
     * 窗口函数 PARTITION BY 字段列表
     * <p>
     * 如果设置，表达式会被窗口函数包装：expression OVER (PARTITION BY ... ORDER BY ...)
     * </p>
     */
    @ApiModelProperty(value = "窗口 PARTITION BY", notes = "窗口函数分区字段列表")
    private List<String> partitionBy;

    /**
     * 窗口函数 ORDER BY 定义
     */
    @ApiModelProperty(value = "窗口 ORDER BY", notes = "窗口函数排序定义列表")
    private List<WindowOrderDef> windowOrderBy;

    /**
     * 窗口帧子句
     * <p>
     * 如 "ROWS BETWEEN 6 PRECEDING AND CURRENT ROW"
     * </p>
     */
    @ApiModelProperty(value = "窗口帧", notes = "如 ROWS BETWEEN 6 PRECEDING AND CURRENT ROW")
    private String windowFrame;

    /**
     * 返回类型（QM 预定义字段使用）
     * <p>
     * 如 "NUMBER", "INTEGER" 等
     * </p>
     */
    @ApiModelProperty(value = "返回类型", notes = "如 NUMBER, INTEGER, TEXT")
    private String type;

    /**
     * 空结果默认值
     * <p>
     * 设置后，计算字段 SQL 会被包装为 {@code COALESCE(expression, emptyDefault)}。
     * 如果同时设置 {@link #agg}，会先对表达式应用聚合，再包裹默认值，
     * 如 {@code COALESCE(SUM(amount), 0)}。
     * </p>
     */
    @ApiModelProperty(value = "空值默认值", notes = "如 0，用于 COALESCE 包裹聚合或表达式结果")
    private Object emptyDefault;

    /**
     * 编译后的 AST，运行时使用
     */
    @JsonIgnore
    private transient Exp compiledExp;

    /**
     * 计算字段来源（请求级 transient，不参与序列化）。
     * <p>
     * 用于区分 calc field 的合成路径，便于 metadata 输出 / 审计日志 / DEBUG 日志按 origin 分流。
     * 默认值 {@link Origin#USER_DECLARED}（含 QM 声明态与请求显式 calc field）。
     * </p>
     *
     * <ul>
     *     <li>{@link Origin#USER_DECLARED} — QM 声明态 / 请求显式提交的 calc field</li>
     *     <li>{@link Origin#INLINE_EXPRESSION} — `"SUM(x) AS y"` 等内联表达式合成</li>
     *     <li>{@link Origin#PLAIN_ALIAS} — F4 plain alias `{field, as}` 合成（G5 v2-patch-2）</li>
     * </ul>
     *
     * @since 8.3.0.beta
     */
    @JsonIgnore
    private transient Origin origin = Origin.USER_DECLARED;

    /** Original payload location, retained through normalization/topological ordering. */
    @JsonIgnore
    private transient String sourcePath;

    /** Model-owned presentation metadata; request JSON cannot supply or override it. @since 9.5.5 */
    @JsonIgnore
    private transient Map<String, Object> modelExtData;

    /** Retain the constructor predating model-owned presentation metadata. @since 9.5.5 */
    public CalculatedFieldDef(String name, String alias, String caption, String expression, String description,
                              String agg, String defaultAggregation, List<String> partitionBy, List<WindowOrderDef> windowOrderBy,
                              String windowFrame, String type, Object emptyDefault, Exp compiledExp,
                              Origin origin, String sourcePath) {
        this(name, alias, caption, expression, description, agg, defaultAggregation, partitionBy, windowOrderBy,
                windowFrame, type, emptyDefault, compiledExp, origin, sourcePath, null);
    }

    /** Retain the pre-alias constructor for existing Java callers. */
    public CalculatedFieldDef(String name, String caption, String expression, String description,
                              String agg, List<String> partitionBy, List<WindowOrderDef> windowOrderBy,
                              String windowFrame, String type, Object emptyDefault, Exp compiledExp,
                              Origin origin, String sourcePath) {
        this(name, null, caption, expression, description, agg, partitionBy, windowOrderBy,
                windowFrame, type, emptyDefault, compiledExp, origin, sourcePath);
    }

    /** Retain the constructor predating model-owned default aggregation. @since 9.5.5 */
    public CalculatedFieldDef(String name, String alias, String caption, String expression, String description,
                              String agg, List<String> partitionBy, List<WindowOrderDef> windowOrderBy,
                              String windowFrame, String type, Object emptyDefault, Exp compiledExp,
                              Origin origin, String sourcePath) {
        this(name, alias, caption, expression, description, agg, null, partitionBy, windowOrderBy,
                windowFrame, type, emptyDefault, compiledExp, origin, sourcePath);
    }

    /**
     * 便捷构造方法
     */
    public CalculatedFieldDef(String name, String expression) {
        this.name = name;
        this.expression = expression;
    }

    /**
     * 便捷构造方法
     */
    public CalculatedFieldDef(String name, String caption, String expression) {
        this.name = name;
        this.caption = caption;
        this.expression = expression;
    }

    /**
     * 计算字段来源枚举。
     *
     * @since 8.3.0.beta
     */
    public enum Origin {
        /** QM 声明态或请求显式提交的 calc field（默认） */
        USER_DECLARED,
        /** {@code InlineExpressionPreprocessStep} 从 {@code "SUM(x) AS y"} 等内联表达式合成 */
        INLINE_EXPRESSION,
        /** {@code InlineExpressionPreprocessStep} 从 F4 plain alias {@code {field, as}} 合成 */
        PLAIN_ALIAS,
        /** Engine-created calendar key. JSON cannot set origin; underlying field permissions still apply. */
        TIME_WINDOW_INTERNAL
    }
}
