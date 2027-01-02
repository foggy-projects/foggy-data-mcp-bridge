package com.foggyframework.dataset.model.engine.expression;

import com.foggyframework.dataset.db.dialect.FDialect;
import com.foggyframework.dataset.model.spi.DbColumnType;
import com.foggyframework.dataset.model.spi.DbQueryColumn;
import com.foggyframework.dataset.model.spi.support.CalculatedDbColumn;
import lombok.AccessLevel;
import lombok.Data;
import lombok.Setter;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * SQL 片段
 * <p>
 * 封装生成的 SQL 表达式及其引用的列信息。
 * 通过 referencedColumns 追踪依赖，用于自动 JOIN 分析和计算字段链式依赖。
 * </p>
 *
 * @author Foggy
 * @since 1.0
 */
@Data
public class SqlFragment {

    /**
     * SQL 片段字符串
     */
    private String sql;

    /** A pure column reference. Expression constructors never inherit this identity. */
    private DbQueryColumn directColumn;

    /** Direct uses outside aggregate arguments and implicit lifts. JOIN dependencies stay transitive. */
    private List<DbQueryColumn> scalarInputs = List.of();
    private String sourcePath;
    private boolean constant;
    /** A bare NULL or its direct aliases. UNKNOWN alone does not prove a null value. */
    @Setter(AccessLevel.NONE)
    private boolean untypedNull;
    private CalculateExpressionAnalyzer.Value calculateValue = CalculateExpressionAnalyzer.Value.NONE;

    /** Includes a named CALCULATE expanded into a scalar at the same query level. */
    public boolean isHasWindow() {
        return hasWindow || calculateValue != CalculateExpressionAnalyzer.Value.NONE;
    }

    public void setSql(String sql) {
        this.sql = sql;
        this.directColumn = null;
        this.untypedNull = false;
    }


    /**
     * 引用的列（包括普通列、formulaDef 列、计算字段）
     * 使用 LinkedHashSet 保持插入顺序
     */
    private Set<DbQueryColumn> referencedColumns = new LinkedHashSet<>();

    /**
     * 推断的列类型
     */
    private DbColumnType inferredType = DbColumnType.UNKNOWN;

    /**
     * 是否包含聚合函数
     * <p>
     * 当表达式中包含 SUM, AVG, COUNT, MAX, MIN 等聚合函数时为 true。
     * 用于 autoGroupBy 判断。
     * </p>
     */
    private boolean hasAggregate = false;

    /**
     * 是否包含窗口函数
     * <p>
     * 当表达式中包含 ROW_NUMBER, RANK, DENSE_RANK, NTILE, LAG, LEAD 等窗口函数时为 true。
     * hasWindow=true 时不触发 autoGroupBy，不被 AggSqlOptimizer 处理。
     * </p>
     */
    private boolean hasWindow = false;

    /**
     * 聚合函数类型（如果是单一顶层聚合）
     * <p>
     * 例如 "sum(a)" → "SUM"
     * 复合表达式如 "sum(a) + count(*)" 时为 null
     * </p>
     */
    private String aggregationType;

    /** Structured form used only by the totalData algebraic planner. */
    private TotalExpressionNode totalExpression;

    /**
     * 创建字面量片段（数字、字符串等）
     */
    public static SqlFragment ofLiteral(String literal) {
        return ofLiteral(literal, inferLiteralType(literal));
    }

    /**
     * 创建带类型的字面量片段
     */
    public static SqlFragment ofLiteral(String literal, DbColumnType type) {
        SqlFragment f = new SqlFragment();
        f.sql = literal;
        f.totalExpression = TotalExpressionNode.raw(literal);
        f.inferredType = type;
        f.untypedNull = type == DbColumnType.UNKNOWN && "NULL".equalsIgnoreCase(literal);
        return f;
    }

    /**
     * 从列创建片段
     *
     * @param column     列对象
     * @param sqlDeclare 列的 SQL 声明（通过 getDeclare() 获取）
     */
    public static SqlFragment ofColumn(DbQueryColumn column, String sqlDeclare) {
        SqlFragment f = new SqlFragment();
        f.sql = sqlDeclare;
        f.totalExpression = TotalExpressionNode.reference(column.getAlias(), sqlDeclare);
        f.referencedColumns.add(column);
        f.directColumn = column;
        // 从列继承类型
        f.inferredType = inferColumnType(column);
        if (column instanceof CalculatedDbColumn calculated && calculated.getSqlFragment() != null) {
            f.untypedNull = calculated.getSqlFragment().isUntypedNull();
        }
        return f;
    }

    /**
     * 创建二元运算片段
     *
     * @param left     左操作数
     * @param operator 运算符 (+, -, *, /, %, =, <>, etc.)
     * @param right    右操作数
     */
    public static SqlFragment binary(SqlFragment left, String operator, SqlFragment right) {
        return binary(left, operator, right, null);
    }

    public static SqlFragment binary(SqlFragment left, String operator, SqlFragment right, FDialect dialect) {
        if (left.isUntypedNull() || right.isUntypedNull()) {
            if (isComparisonOperator(operator)) {
                throw new ExpressionBindingException("UNTYPED_NULL_EXPRESSION",
                        "Use IS_NULL or IS_NOT_NULL instead of comparing a value with NULL.");
            }
            SqlFragment other = left.isUntypedNull() ? right : left;
            if (!isArithmeticOperator(operator) || !numeric(other.inferredType)) {
                throw new ExpressionBindingException("UNTYPED_NULL_EXPRESSION",
                        "Binary " + operator + " with NULL requires a numeric operation and operand.");
            }
        }
        SqlFragment f = new SqlFragment();
        f.sql = TotalExpressionNode.renderBinarySql(dialect, left.sql, operator, right.sql);
        f.totalExpression = TotalExpressionNode.binary(
                left.totalExpression, operator, right.totalExpression);
        f.referencedColumns.addAll(left.referencedColumns);
        f.referencedColumns.addAll(right.referencedColumns);
        // 推断二元运算结果类型
        f.inferredType = inferBinaryType(left.inferredType, operator, right.inferredType);
        // 继承聚合状态
        f.hasAggregate = left.hasAggregate || right.hasAggregate;
        f.hasWindow = left.hasWindow || right.hasWindow;
        // 复合聚合表达式不设置单一聚合类型
        return f;
    }

    /**
     * 创建一元运算片段
     *
     * @param operator 运算符 (-, NOT, etc.)
     * @param operand  操作数
     */
    public static SqlFragment unary(String operator, SqlFragment operand) {
        if (operand.isUntypedNull()) {
            throw new ExpressionBindingException("UNTYPED_NULL_EXPRESSION",
                    "Unary " + operator + " requires a typed operand.");
        }
        SqlFragment f = new SqlFragment();
        f.sql = "(" + operator + " " + operand.sql + ")";
        f.totalExpression = TotalExpressionNode.unary(operator, operand.totalExpression);
        f.referencedColumns.addAll(operand.referencedColumns);
        // 一元运算通常保持操作数类型，NOT 除外返回布尔
        f.inferredType = "NOT".equalsIgnoreCase(operator) ? DbColumnType.BOOL : operand.inferredType;
        // 继承聚合状态
        f.hasAggregate = operand.hasAggregate;
        f.hasWindow = operand.hasWindow;
        f.aggregationType = operand.aggregationType;
        return f;
    }

    /**
     * 创建函数调用片段
     *
     * @param funcName 函数名
     * @param args     参数列表
     */
    public static SqlFragment function(String funcName, List<SqlFragment> args) {
        SqlFragment f = new SqlFragment();
        String argsStr = args.stream()
                .map(SqlFragment::getSql)
                .collect(Collectors.joining(", "));
        f.sql = funcName + "(" + argsStr + ")";
        args.forEach(arg -> f.referencedColumns.addAll(arg.referencedColumns));
        // 推断函数返回类型
        f.inferredType = inferFunctionType(funcName, args);

        // 检测窗口函数
        String upperFuncName = funcName.toUpperCase();
        if (AllowedFunctions.isWindowFunction(upperFuncName)) {
            f.hasWindow = true;
            // 窗口函数不标记为聚合
        } else if (AllowedFunctions.isAggregateFunction(upperFuncName)) {
            // 检测聚合函数
            f.hasAggregate = true;
            f.aggregationType = upperFuncName;
            String argumentSql = args.isEmpty() ? "*" : argsStr;
            f.totalExpression = TotalExpressionNode.aggregate(
                    upperFuncName, BoundSqlExpression.of(argumentSql));
        } else {
            // 继承子表达式的聚合状态和窗口状态
            f.hasAggregate = args.stream().anyMatch(SqlFragment::isHasAggregate);
            f.hasWindow = args.stream().anyMatch(SqlFragment::isHasWindow);
            // 复合聚合时不设置单一类型
            f.totalExpression = TotalExpressionNode.function(funcName,
                    args.stream().map(SqlFragment::getTotalExpression).toList());
        }

        if (f.totalExpression == null) {
            f.totalExpression = TotalExpressionNode.raw(f.sql);
        }

        return f;
    }

    /**
     * 创建窗口函数片段
     *
     * @param baseSql    基础 SQL（如 "RANK()" 或 "AVG(tx.amount)"）
     * @param overClause OVER 子句（如 "PARTITION BY x ORDER BY y"）
     * @param refs       引用的列
     * @param type       返回类型
     */
    public static SqlFragment windowFunction(String baseSql, String overClause, Set<DbQueryColumn> refs, DbColumnType type) {
        SqlFragment f = new SqlFragment();
        f.sql = baseSql + " OVER (" + overClause + ")";
        f.totalExpression = TotalExpressionNode.raw(f.sql);
        f.hasWindow = true;
        f.hasAggregate = false;
        f.inferredType = type != null ? type : DbColumnType.NUMBER;
        if (refs != null) {
            f.referencedColumns.addAll(refs);
        }
        return f;
    }

    /**
     * 创建方言自定义的函数调用片段
     * <p>
     * 用于方言需要完全重写函数语法的场景（如 YEAR(col) → EXTRACT(YEAR FROM col)）。
     * 使用原始函数名进行类型推断和聚合/窗口检测。
     * </p>
     *
     * @param customSql     方言生成的自定义 SQL
     * @param origFuncName  原始函数名（用于类型推断）
     * @param args          原始参数片段列表（用于引用追踪）
     */
    public static SqlFragment customFunction(String customSql, String origFuncName, List<SqlFragment> args) {
        SqlFragment f = new SqlFragment();
        f.sql = customSql;
        args.forEach(arg -> f.referencedColumns.addAll(arg.referencedColumns));
        f.inferredType = inferFunctionType(origFuncName, args);

        String upperFuncName = origFuncName.toUpperCase();
        if (AllowedFunctions.isWindowFunction(upperFuncName)) {
            f.hasWindow = true;
        } else if (AllowedFunctions.isAggregateFunction(upperFuncName)) {
            f.hasAggregate = true;
            f.aggregationType = upperFuncName;
            String argumentSql = args.isEmpty() ? "*" : args.stream()
                    .map(SqlFragment::getSql).collect(Collectors.joining(", "));
            f.totalExpression = TotalExpressionNode.aggregate(
                    upperFuncName, BoundSqlExpression.of(argumentSql));
        } else {
            f.hasAggregate = args.stream().anyMatch(SqlFragment::isHasAggregate);
            f.hasWindow = args.stream().anyMatch(SqlFragment::isHasWindow);
            f.totalExpression = TotalExpressionNode.customFunction(origFuncName,
                    args.stream().map(SqlFragment::getTotalExpression).toList());
        }

        if (f.totalExpression == null) {
            f.totalExpression = TotalExpressionNode.raw(f.sql);
        }

        return f;
    }

    /**
     * 创建带格式的函数调用片段（用于特殊函数如 CAST）
     *
     * @param template SQL 模板，使用 {0}, {1} 作为占位符
     * @param args     参数列表
     */
    public static SqlFragment template(String template, List<SqlFragment> args) {
        SqlFragment f = new SqlFragment();
        String result = template;
        for (int i = 0; i < args.size(); i++) {
            result = result.replace("{" + i + "}", args.get(i).getSql());
        }
        f.sql = result;
        f.totalExpression = TotalExpressionNode.template(template,
                args.stream().map(SqlFragment::getTotalExpression).toList());
        args.forEach(arg -> f.referencedColumns.addAll(arg.referencedColumns));
        // 模板类型默认继承第一个参数的类型
        f.inferredType = args.isEmpty() ? DbColumnType.UNKNOWN : args.get(0).inferredType;
        // 继承聚合状态
        f.hasAggregate = args.stream().anyMatch(SqlFragment::isHasAggregate);
        f.hasWindow = args.stream().anyMatch(SqlFragment::isHasWindow);
        return f;
    }

    /**
     * 合并另一个片段的引用
     */
    public void mergeReferences(SqlFragment other) {
        if (other != null && other.referencedColumns != null) {
            this.referencedColumns.addAll(other.referencedColumns);
        }
    }

    /**
     * 添加列引用
     */
    public void addReference(DbQueryColumn column) {
        if (column != null) {
            this.referencedColumns.add(column);
        }
    }

    // ==========================================
    // 类型推断辅助方法
    // ==========================================

    /**
     * 推断字面量类型
     */
    private static DbColumnType inferLiteralType(String literal) {
        if (literal == null || literal.isEmpty()) {
            return DbColumnType.UNKNOWN;
        }
        // 字符串字面量
        if (literal.startsWith("'") && literal.endsWith("'")) {
            return DbColumnType.TEXT;
        }
        // 布尔字面量
        if ("true".equalsIgnoreCase(literal) || "false".equalsIgnoreCase(literal)) {
            return DbColumnType.BOOL;
        }
        // 数值字面量
        try {
            if (literal.contains(".")) {
                Double.parseDouble(literal);
                return DbColumnType.NUMBER;
            } else {
                Long.parseLong(literal);
                return DbColumnType.INTEGER;
            }
        } catch (NumberFormatException e) {
            return DbColumnType.UNKNOWN;
        }
    }

    /**
     * 从列推断类型
     */
    private static DbColumnType inferColumnType(DbQueryColumn column) {
        if (column == null) {
            return DbColumnType.UNKNOWN;
        }
        // 如果列有类型信息
        DbColumnType type = column.getSelectColumn() != null ? column.getSelectColumn().getType() : null;
        if (type != null) {
            return type;
        }
        // 如果有 SqlColumn，从 jdbcType 推断
        if (column.getSelectColumn() != null && column.getSelectColumn().getSqlColumn() != null) {
            int jdbcType = column.getSelectColumn().getSqlColumn().getJdbcType();
            return DbColumnType.fromJdbcType(jdbcType);
        }
        return DbColumnType.UNKNOWN;
    }

    /**
     * 推断二元运算结果类型
     */
    private static DbColumnType inferBinaryType(DbColumnType left, String operator, DbColumnType right) {
        // 比较运算符返回布尔
        if (isComparisonOperator(operator)) {
            return DbColumnType.BOOL;
        }
        // 逻辑运算符返回布尔
        if (isLogicalOperator(operator)) {
            return DbColumnType.BOOL;
        }
        // 算术运算符：如果任一操作数是 NUMBER，结果是 NUMBER
        if (isArithmeticOperator(operator)) {
            if (left == DbColumnType.NUMBER || right == DbColumnType.NUMBER ||
                left == DbColumnType.MONEY || right == DbColumnType.MONEY) {
                return DbColumnType.NUMBER;
            }
            if (left == DbColumnType.INTEGER && right == DbColumnType.INTEGER) {
                // 除法结果可能是小数
                return "/".equals(operator) ? DbColumnType.NUMBER : DbColumnType.INTEGER;
            }
            // 默认算术结果为数值
            return DbColumnType.NUMBER;
        }
        // 字符串连接 (|| 在某些数据库中)
        if ("||".equals(operator)) {
            return DbColumnType.TEXT;
        }
        return DbColumnType.UNKNOWN;
    }

    /**
     * 推断函数返回类型
     */
    private static DbColumnType inferFunctionType(String funcName, List<SqlFragment> args) {
        String upperName = funcName.toUpperCase();

        if ("DATE_ADD".equals(upperName) && !args.isEmpty()) {
            DbColumnType source = args.get(0).inferredType;
            return source == DbColumnType.DAY || source == DbColumnType.DATETIME ? DbColumnType.DATETIME : DbColumnType.UNKNOWN;
        }

        // ABS preserves an integer argument. SQL Server's AVG needs this information
        // before evaluating the average, while decimal inputs retain their precision.
        if ("ABS".equals(upperName) && args.size() == 1) {
            DbColumnType input = args.get(0).inferredType;
            if (input == DbColumnType.INTEGER || input == DbColumnType.BIGINT) return input;
        }
        // 数学函数 -> NUMBER
        if (AllowedFunctions.MATH_FUNCTIONS.contains(upperName)) {
            return DbColumnType.NUMBER;
        }

        // 日期提取函数 -> INTEGER (YEAR, MONTH, DAY, etc.)
        if ("YEAR".equals(upperName) || "MONTH".equals(upperName) || "DAY".equals(upperName) ||
            "HOUR".equals(upperName) || "MINUTE".equals(upperName) || "SECOND".equals(upperName)) {
            return DbColumnType.INTEGER;
        }

        // 日期函数 -> DATETIME
        if ("DATE".equals(upperName) || "NOW".equals(upperName) ||
            "CURRENT_DATE".equals(upperName) || "CURRENT_TIMESTAMP".equals(upperName)) {
            return DbColumnType.DATETIME;
        }

        // 字符串函数 -> TEXT
        if (AllowedFunctions.STRING_FUNCTIONS.contains(upperName)) {
            // LENGTH 返回整数
            if ("LENGTH".equals(upperName) || "CHAR_LENGTH".equals(upperName) ||
                "INSTR".equals(upperName) || "LOCATE".equals(upperName)) {
                return DbColumnType.INTEGER;
            }
            return DbColumnType.TEXT;
        }

        // NULLIF returns its first operand or a null of that type. The comparison
        // operand does not determine whether SQL Server must widen an AVG input.
        if ("NULLIF".equals(upperName) && args.size() == 2) {
            return args.get(0).inferredType;
        }
        // SQL Server's two-argument ISNULL keeps the first argument's type
        // unless that argument is the untyped NULL literal.
        if ("ISNULL".equals(upperName) && args.size() == 2) {
            return args.get(0).isUntypedNull() ? args.get(1).inferredType : args.get(0).inferredType;
        }
        if ("COALESCE".equals(upperName) || "IFNULL".equals(upperName) ||
            "NVL".equals(upperName)) {
            return commonBranchType(args);
        }

        if (("IF".equals(upperName) || "IIF".equals(upperName)) && args.size() >= 2) {
            return commonBranchType(args.subList(1, args.size()));
        }

        // COUNT / COUNTD / COUNT_DISTINCT -> INTEGER
        if ("COUNT".equals(upperName) || "COUNTD".equals(upperName) || "COUNT_DISTINCT".equals(upperName)) {
            return DbColumnType.INTEGER;
        }

        // SUM/AVG -> NUMBER
        if ("SUM".equals(upperName) || "AVG".equals(upperName)) {
            return DbColumnType.NUMBER;
        }

        // MIN/MAX -> 继承参数类型
        if ("MIN".equals(upperName) || "MAX".equals(upperName)) {
            return args.isEmpty() ? DbColumnType.UNKNOWN : args.get(0).inferredType;
        }

        // 统计函数 -> NUMBER
        if ("STDDEV_POP".equals(upperName) || "STDDEV_SAMP".equals(upperName)
                || "VAR_POP".equals(upperName) || "VAR_SAMP".equals(upperName)) {
            return DbColumnType.NUMBER;
        }

        // 窗口函数类型推断
        if ("ROW_NUMBER".equals(upperName) || "RANK".equals(upperName)
                || "DENSE_RANK".equals(upperName) || "NTILE".equals(upperName)) {
            return DbColumnType.INTEGER;
        }
        if ("LAG".equals(upperName) || "LEAD".equals(upperName)
                || "FIRST_VALUE".equals(upperName) || "LAST_VALUE".equals(upperName)) {
            return args.isEmpty() ? DbColumnType.UNKNOWN : args.get(0).inferredType;
        }

        return DbColumnType.UNKNOWN;
    }

    /** Skip bare NULLs, but never guess the type of a nonliteral unknown branch. */
    private static DbColumnType commonBranchType(List<SqlFragment> branches) {
        DbColumnType result = null;
        for (SqlFragment branch : branches) {
            if (branch.isUntypedNull()) continue;
            DbColumnType type = branch.inferredType;
            if (type == null || type == DbColumnType.UNKNOWN) return DbColumnType.UNKNOWN;
            if (result == null || result == type) {
                result = type;
            } else if (numeric(result) && numeric(type)) {
                result = integral(result) && integral(type) ? DbColumnType.BIGINT : DbColumnType.NUMBER;
            } else if ((result == DbColumnType.DAY && type == DbColumnType.DATETIME)
                    || (result == DbColumnType.DATETIME && type == DbColumnType.DAY)) {
                result = DbColumnType.DATETIME;
            } else if ((result == DbColumnType.TEXT && type == DbColumnType.STRING)
                    || (result == DbColumnType.STRING && type == DbColumnType.TEXT)) {
                result = DbColumnType.TEXT;
            } else {
                return DbColumnType.UNKNOWN;
            }
        }
        return result == null ? DbColumnType.UNKNOWN : result;
    }

    private static boolean numeric(DbColumnType type) {
        return integral(type) || type == DbColumnType.MONEY || type == DbColumnType.NUMBER;
    }

    private static boolean integral(DbColumnType type) {
        return type == DbColumnType.INTEGER || type == DbColumnType.BIGINT;
    }

    private static boolean isComparisonOperator(String op) {
        return "=".equals(op) || "<>".equals(op) || "!=".equals(op) ||
               ">".equals(op) || "<".equals(op) || ">=".equals(op) || "<=".equals(op) ||
               "IN".equals(op) || "NOT IN".equals(op);
    }

    private static boolean isLogicalOperator(String op) {
        return "AND".equalsIgnoreCase(op) || "OR".equalsIgnoreCase(op);
    }

    private static boolean isArithmeticOperator(String op) {
        return "+".equals(op) || "-".equals(op) || "*".equals(op) || "/".equals(op) || "%".equals(op);
    }

    @Override
    public String toString() {
        return sql;
    }
}
