package com.foggyframework.dataset.model.engine.expression;

import com.foggyframework.dataset.model.engine.expression.sql.*;
import com.foggyframework.dataset.model.spi.support.CalculatedDbColumn;
import com.foggyframework.fsscript.exp.NullExp;
import com.foggyframework.fsscript.parser.spi.Exp;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Structural facts about one SQL expression, before binding names to a model or a query stage.
 * Occurrences stay in traversal order, so SUM(x) / x retains both uses of x.
 */
public final class SqlExpressionAnalysis {
    private static final Set<String> CONSTANT_FUNCTIONS = Set.of(
            "ABS", "ROUND", "FLOOR", "CEIL", "CEILING", "COALESCE", "NULLIF", "LOWER", "UPPER", "TRIM");

    /** Prove invariance without evaluating or rewriting SQL. Zero references alone also describes NOW(). */
    static boolean isConstant(Exp exp, Map<String, CalculatedDbColumn> columns) {
        Exp node = unwrap(exp);
        if (node instanceof SqlLiteralExp || node instanceof NullExp) return true;
        if (node instanceof SqlColumnRefExp ref) {
            var bound = columns.get(ref.getColumnName());
            return bound != null && bound.getSqlFragment().isConstant();
        }
        if (node instanceof SqlUnaryExp unary) return isConstant(unary.getOperand(), columns);
        if (node instanceof SqlBinaryExp binary) {
            return isConstant(binary.getLeft(), columns) && isConstant(binary.getRight(), columns);
        }
        return node instanceof SqlFunctionExp call && CONSTANT_FUNCTIONS.contains(call.getFunctionName().toUpperCase(Locale.ROOT))
                && !call.getArgs().isEmpty() && call.getArgs().stream().allMatch(arg -> isConstant(arg, columns));
    }

    public record ColumnUse(String name, boolean aggregateArgument) {}

    private final List<ColumnUse> uses = new ArrayList<>();
    private int aggregateCount;
    private String aggregateType;
    private boolean window;
    private boolean calculate;

    private SqlExpressionAnalysis(Exp expression) {
        visit(expression, false, false);
    }

    public static SqlExpressionAnalysis analyze(Exp expression) {
        return new SqlExpressionAnalysis(expression);
    }

    public static Exp unwrap(Exp expression) {
        while (expression instanceof SqlExpHolder holder) {
            Exp inner = holder.getInnerSqlExp();
            if (inner == expression) throw new IllegalArgumentException("Cyclic SQL expression wrapper");
            expression = inner;
        }
        return expression;
    }

    /** A scalar wrapper or arithmetic around SUM is not itself a SUM projection. */
    public static boolean isRootAggregate(Exp expression) {
        return unwrap(expression) instanceof SqlFunctionExp call
                && AllowedFunctions.isAggregateFunction(call.getFunctionName());
    }

    public boolean hasAggregate() {
        return aggregateCount > 0;
    }

    /** Existing auto-grouping policy can infer a type from one call inside a larger formula. */
    public String singleAggregateType() {
        return aggregateCount == 1 ? aggregateType : null;
    }

    public boolean hasWindowFunction() {
        return window;
    }

    public boolean hasCalculate() {
        return calculate;
    }

    public List<ColumnUse> columnUses() {
        return List.copyOf(uses);
    }

    public Set<String> columns() {
        Set<String> names = new LinkedHashSet<>();
        for (ColumnUse use : uses) names.add(use.name());
        return names;
    }

    private void visit(Exp expression, boolean aggregateArgument, boolean insideCalculate) {
        Exp node = unwrap(expression);
        if (node instanceof SqlColumnRefExp column) {
            uses.add(new ColumnUse(column.getColumnName(), aggregateArgument));
        } else if (node instanceof SqlBinaryExp binary) {
            visit(binary.getLeft(), aggregateArgument, insideCalculate);
            visit(binary.getRight(), aggregateArgument, insideCalculate);
        } else if (node instanceof SqlUnaryExp unary) {
            visit(unary.getOperand(), aggregateArgument, insideCalculate);
        } else if (node instanceof SqlFunctionExp call) {
            String name = call.getFunctionName();
            boolean aggregate = AllowedFunctions.isAggregateFunction(name);
            if (aggregate && !insideCalculate) {
                aggregateCount++;
                aggregateType = name.toUpperCase(Locale.ROOT);
            }
            if (AllowedFunctions.isWindowFunction(name)) window = true;
            for (Exp arg : call.getArgs()) visit(arg, aggregateArgument || aggregate, insideCalculate);
        } else if (node instanceof CapabilitySqlFunctionExp scalar) {
            for (Exp arg : scalar.getArgs()) visit(arg, aggregateArgument, insideCalculate);
        } else if (node instanceof SqlListExp list) {
            for (Exp item : list.getItems()) visit(item, aggregateArgument, insideCalculate);
        } else if (node instanceof SqlCalculateExp calculation) {
            // CALCULATE owns the aggregation of its input. Still collect all permission dependencies.
            calculate = true;
            for (Exp arg : calculation.getArgs()) visit(arg, aggregateArgument, true);
        } else if (node instanceof SqlRemoveExp remove) {
            for (String field : remove.getFieldNames()) uses.add(new ColumnUse(field, false));
        }
    }
}
