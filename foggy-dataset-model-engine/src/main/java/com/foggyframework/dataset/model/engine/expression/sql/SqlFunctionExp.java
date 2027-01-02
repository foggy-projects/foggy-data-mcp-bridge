package com.foggyframework.dataset.model.engine.expression.sql;

import com.foggyframework.dataset.model.engine.expression.AllowedFunctions;
import com.foggyframework.dataset.model.engine.expression.ExpressionBindingException;
import com.foggyframework.dataset.model.engine.expression.SqlExpContext;
import com.foggyframework.dataset.model.engine.expression.SqlFragment;
import com.foggyframework.dataset.model.engine.expression.BoundSqlExpression;
import com.foggyframework.dataset.model.engine.expression.TotalExpressionNode;
import com.foggyframework.dataset.model.engine.total.TotalDataSqlDialect;
import com.foggyframework.dataset.model.spi.DbColumnType;
import com.foggyframework.fsscript.exp.AbstractExp;
import com.foggyframework.fsscript.exp.DefaultArgExp;
import com.foggyframework.fsscript.exp.EmptyExp;
import com.foggyframework.fsscript.parser.spi.Exp;
import com.foggyframework.fsscript.parser.spi.ExpEvaluator;

import java.util.List;
import java.util.ArrayList;
import java.util.stream.Collectors;

/**
 * SQL 函数调用表达式
 * <p>
 * 表示 SQL 函数调用：YEAR(), MONTH(), ABS(), ROUND(), CONCAT() 等。
 * 根据数据库方言转换函数名。
 * </p>
 *
 * @author Foggy
 * @since 1.0
 */
public class SqlFunctionExp extends AbstractExp<String> {

    private static final long serialVersionUID = 1L;

    private final String functionName;
    private final List<Exp> args;

    public SqlFunctionExp(String functionName, List<Exp> args) {
        super(functionName);
        this.functionName = functionName;
        this.args = new ArrayList<>(args);
        // A timestamp unit is syntax, not a model field or permission dependency.
        if ("TIMESTAMPDIFF".equalsIgnoreCase(functionName) && !args.isEmpty()
                && args.get(0) instanceof SqlColumnRefExp unit) {
            this.args.set(0, new SqlLiteralExp("'" + unit.getColumnName().replace("'", "''") + "'"));
        }
    }

    private static SqlFragment aggregateNull(String function, SqlFragment input) {
        return switch (function) {
            case "COUNT", "COUNTD", "COUNT_DISTINCT", "SUM", "AVG",
                    "STDDEV_POP", "STDDEV_SAMP", "VAR_POP", "VAR_SAMP" -> {
                var typed = SqlFragment.template("CAST({0} AS DECIMAL(38,12))", List.of(input));
                typed.setInferredType(DbColumnType.NUMBER);
                yield typed;
            }
            default -> throw new ExpressionBindingException("UNTYPED_NULL_AGGREGATE",
                    function + "(NULL) requires an input with a known type.");
        };
    }

    // Validate the inner call after resolving every argument, including the IF
    // condition. An outer cast cannot give an invalid CASE or NULLIF a type.
    private static void validateNullArguments(String function, List<SqlFragment> args) {
        boolean invalid = switch (function) {
            case "IF", "IIF" -> args.size() == 3 && args.get(1).isUntypedNull() && args.get(2).isUntypedNull();
            case "COALESCE", "NVL", "IFNULL", "ISNULL" ->
                    args.size() >= 2 && args.stream().allMatch(SqlFragment::isUntypedNull);
            case "NULLIF" -> args.size() == 2 && args.get(0).isUntypedNull();
            default -> false;
        };
        if (invalid) {
            throw new ExpressionBindingException("UNTYPED_NULL_EXPRESSION",
                    function + " requires a typed " + ("NULLIF".equals(function) ? "first argument." : "result argument."));
        }
    }

    @Override
    public Object evalValue(ExpEvaluator evaluator) {
        SqlExpContext ctx = (SqlExpContext) evaluator.getVar(SqlExpContext.CONTEXT_KEY);
        String upper = functionName.toUpperCase(java.util.Locale.ROOT);
        // FSScript parses IF(field=value, ...) as a default argument whose value is just the RHS.
        if (("IF".equals(upper) || "IIF".equals(upper)) && !args.isEmpty()
                && args.get(0) instanceof DefaultArgExp) {
            throw new IllegalArgumentException("Use == for equality in IF/IIF conditions instead of =.");
        }

        // 执行所有参数（过滤掉 EmptyExp，它代表零参数函数调用如 ROW_NUMBER()）
        // Resolve aliases before deciding whether an aggregate input needs an explicit type.
        List<SqlFragment> argFragments = new ArrayList<>(args.size());
        boolean aggregateFunction = AllowedFunctions.isAggregateFunction(upper);
        if (aggregateFunction && ctx != null) {
            if (ctx.isInsideAggregateFunctionArgument()) {
                throw new ExpressionBindingException("ILLEGAL_DOUBLE_AGGREGATION", "Nested aggregate " + upper);
            }
            ctx.enterAggregateFunctionArgument();
        }
        try {
            for (Exp arg : args) {
                if (arg instanceof EmptyExp) {
                    continue;
                }
                SqlFragment fragment = SqlLiteralExp.operand(arg, evaluator);
                if (fragment != null) {
                    argFragments.add(aggregateFunction && fragment.isUntypedNull()
                            ? aggregateNull(upper, fragment) : fragment);
                }
            }
        } finally {
            if (aggregateFunction && ctx != null) {
                ctx.exitAggregateFunctionArgument();
            }
        }

        validateNullArguments(upper, argFragments);
        if (com.foggyframework.dataset.db.dialect.DateDifferenceSql.supports(upper)) {
            String sql = com.foggyframework.dataset.db.dialect.DateDifferenceSql.render(
                    ctx == null ? null : ctx.getDialect(), upper,
                    argFragments.stream().map(SqlFragment::getSql).collect(Collectors.toList()));
            SqlFragment result = SqlFragment.customFunction(sql, upper, argFragments);
            result.setInferredType(DbColumnType.BIGINT);
            return result;
        }
        if ("DATE".equals(upper) && ctx != null && ctx.getDialect() != null) {
            if (argFragments.size() != 1) throw new IllegalArgumentException("DATE requires one expression");
            SqlFragment result = SqlFragment.customFunction(ctx.getDialect().buildDateCastExpression(argFragments.get(0).getSql()), "DATE", argFragments);
            result.setInferredType(DbColumnType.DAY);
            return result;
        }
        if ("PERIOD_START".equals(upper) || "PERIOD_KEY".equals(upper)) {
            int required = "PERIOD_START".equals(upper) ? 2 : 3;
            if (argFragments.size() != required || ctx == null || ctx.getDialect() == null) {
                throw new IllegalArgumentException("TIMEWINDOW_PERIOD_EXPRESSION_INVALID");
            }
            String grain = argFragments.get(1).getSql();
            if (!java.util.Set.of("'day'", "'week'", "'month'", "'quarter'", "'year'").contains(grain)) {
                throw new IllegalArgumentException("TIMEWINDOW_GRAIN_INCOMPATIBLE: expected literal grain");
            }
            grain = grain.substring(1, grain.length() - 1);
            String date = argFragments.get(0).getSql();
            String sql = "PERIOD_START".equals(upper)
                    ? com.foggyframework.dataset.db.dialect.CalendarPeriodSql.start(ctx.getDialect(), date, grain)
                    : com.foggyframework.dataset.db.dialect.CalendarPeriodSql.key(ctx.getDialect(), date, grain,
                        "'yoy'".equals(argFragments.get(2).getSql()));
            SqlFragment result = SqlFragment.customFunction(sql, upper, argFragments);
            // Calendar starts are civil dates. DATETIME adds presentation formatting to
            // SELECT but not GROUP BY, which violates MySQL ONLY_FULL_GROUP_BY.
            result.setInferredType("PERIOD_START".equals(upper) ? DbColumnType.DAY : DbColumnType.INTEGER);
            return result;
        }

        // IF/IIF(cond, thenExpr, elseExpr) 在 JDBC 侧降级为标准 CASE WHEN，便于复用现有 DSL 语法支持条件聚合
        if ("IF".equals(upper) || "IIF".equals(upper)) {
            if (argFragments.size() != 3) {
                throw new IllegalArgumentException("IF/IIF function requires exactly 3 arguments");
            }
            SqlFragment condition = argFragments.get(0);
            SqlFragment thenExpr = argFragments.get(1);
            SqlFragment elseExpr = argFragments.get(2);
            String caseSql = "CASE WHEN " + condition.getSql()
                    + " THEN " + thenExpr.getSql()
                    + " ELSE " + elseExpr.getSql()
                    + " END";
            return SqlFragment.customFunction(caseSql, "IF", argFragments);
        }

        // v1.4 Step 3.4 · Spec v1 方言分派函数 · 路由到 DialectAwareFunctionExp
        // B-5 核实结论 B：date_diff / date_add / now 走 ctx.getDialect() 分派
        if ("DATE_DIFF".equals(upper)) {
            return DialectAwareFunctionExp.renderDateDiff(ctx, argFragments);
        }
        if ("HOURS_BETWEEN".equals(upper)) {
            return DialectAwareFunctionExp.renderHoursBetween(ctx, argFragments);
        }
        if ("DATE_ADD".equals(upper)) {
            return DialectAwareFunctionExp.renderDateAdd(ctx, argFragments);
        }
        if ("NOW".equals(upper)) {
            return DialectAwareFunctionExp.renderNow(ctx, argFragments);
        }

        // v1.4 Step 3.2 · Spec v1 MUST 函数（ANSI 方言无关 lowering）
        // R-2 括号规则：二元/一元运算外包一层括号，便于嵌套组合
        if ("IS_NULL".equals(upper)) {
            if (argFragments.size() != 1) {
                throw new IllegalArgumentException("is_null function requires exactly 1 argument, got " + argFragments.size());
            }
            String sql = "(" + argFragments.get(0).getSql() + " IS NULL)";
            return SqlFragment.customFunction(sql, "IS_NULL", argFragments);
        }
        if ("IS_NOT_NULL".equals(upper)) {
            if (argFragments.size() != 1) {
                throw new IllegalArgumentException("is_not_null function requires exactly 1 argument, got " + argFragments.size());
            }
            String sql = "(" + argFragments.get(0).getSql() + " IS NOT NULL)";
            return SqlFragment.customFunction(sql, "IS_NOT_NULL", argFragments);
        }
        if ("BETWEEN".equals(upper)) {
            if (argFragments.size() != 3) {
                throw new IllegalArgumentException("between function requires exactly 3 arguments (value, lo, hi), got " + argFragments.size());
            }
            String sql = "(" + argFragments.get(0).getSql()
                    + " BETWEEN " + argFragments.get(1).getSql()
                    + " AND " + argFragments.get(2).getSql() + ")";
            return SqlFragment.customFunction(sql, "BETWEEN", argFragments);
        }

        // COUNT(DISTINCT) 特殊处理
        if ("COUNTD".equals(upper) || "COUNT_DISTINCT".equals(upper)) {
            String argsStr = argFragments.stream().map(SqlFragment::getSql).collect(Collectors.joining(", "));
            SqlFragment f = new SqlFragment();
            f.setSql("COUNT(DISTINCT " + argsStr + ")");
            f.setHasAggregate(true);
            f.setAggregationType("COUNT_DISTINCT");
            f.setInferredType(DbColumnType.INTEGER);
            f.setTotalExpression(TotalExpressionNode.aggregate(
                    "COUNT_DISTINCT", BoundSqlExpression.of(argsStr)));
            argFragments.forEach(arg -> f.getReferencedColumns().addAll(arg.getReferencedColumns()));
            return f;
        }

        // 统计函数方言适配
        if ("STDDEV_POP".equals(upper) || "STDDEV_SAMP".equals(upper)
                || "VAR_POP".equals(upper) || "VAR_SAMP".equals(upper)) {
            String dialectFunc = translateStatFunction(ctx, upper);
            String argsStr = argFragments.stream().map(SqlFragment::getSql).collect(Collectors.joining(", "));
            SqlFragment f = new SqlFragment();
            f.setSql(dialectFunc + "(" + argsStr + ")");
            f.setHasAggregate(true);
            f.setAggregationType(upper);
            f.setInferredType(DbColumnType.NUMBER);
            f.setTotalExpression(TotalExpressionNode.aggregate(
                    upper, BoundSqlExpression.of(argsStr)));
            argFragments.forEach(arg -> f.getReferencedColumns().addAll(arg.getReferencedColumns()));
            return f;
        }

        // 窗口函数标记
        if (AllowedFunctions.isWindowFunction(upper)) {
            SqlFragment f = SqlFragment.function(upper, argFragments);
            f.setHasWindow(true);
            f.setHasAggregate(false);
            return f;
        }

        if ("AVG".equals(upper) && ctx != null && argFragments.size() == 1) {
            SqlFragment input = argFragments.get(0);
            String widened = TotalDataSqlDialect.averageInput(ctx.getDialect(), input.getSql(), input.getInferredType());
            if (!widened.equals(input.getSql())) {
                SqlFragment avg = SqlFragment.function(upper, argFragments);
                avg.setSql("AVG(" + widened + ")");
                avg.setTotalExpression(TotalExpressionNode.aggregate(upper, BoundSqlExpression.of(widened)));
                return avg;
            }
        }

        // 尝试方言特定的函数调用构建（处理需要语法重构的函数，如 YEAR→EXTRACT）
        if (ctx != null && ctx.getDialect() != null) {
            java.util.List<String> argsSql = argFragments.stream()
                    .map(SqlFragment::getSql)
                    .collect(Collectors.toList());
            String dialectSql = ctx.getDialect().buildFunctionCall(functionName, argsSql);
            if (dialectSql != null) {
                return SqlFragment.customFunction(dialectSql, functionName, argFragments);
            }
        }

        // 根据方言转换函数名
        String dialectFuncName = translateFunction(ctx, functionName);

        return SqlFragment.function(dialectFuncName, argFragments);
    }

    /**
     * 根据方言转换函数名
     */
    private String translateFunction(SqlExpContext ctx, String funcName) {
        if (ctx == null) {
            return funcName;
        }
        return ctx.translateFunction(funcName);
    }

    /**
     * 统计函数方言适配
     */
    private String translateStatFunction(SqlExpContext ctx, String funcName) {
        if (ctx == null || ctx.getDialect() == null) {
            return funcName;
        }
        return ctx.getDialect().buildStatFunction(funcName);
    }

    @Override
    public Class<?> getReturnType(ExpEvaluator evaluator) {
        return SqlFragment.class;
    }

    public String getFunctionName() {
        return functionName;
    }

    public List<Exp> getArgs() {
        return args;
    }

    @Override
    public String toString() {
        String argsStr = args.stream()
                .map(Object::toString)
                .collect(Collectors.joining(", "));
        return "[SqlFunction:" + functionName + "(" + argsStr + ")]";
    }
}
