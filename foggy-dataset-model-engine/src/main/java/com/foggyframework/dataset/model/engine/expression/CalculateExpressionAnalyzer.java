package com.foggyframework.dataset.model.engine.expression;

import com.foggyframework.dataset.model.engine.expression.sql.*;
import com.foggyframework.dataset.model.spi.support.CalculatedDbColumn;
import com.foggyframework.fsscript.parser.spi.Exp;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** Structural validation of CALCULATE, including already bound aliases at the same stage. */
public final class CalculateExpressionAnalyzer {
    public enum Value { NONE, DIRECT, GUARDED, DERIVED }

    private final Map<String, CalculatedDbColumn> columns;

    private CalculateExpressionAnalyzer(Map<String, CalculatedDbColumn> columns) {
        this.columns = columns;
    }

    public record AliasRatio(String measure, String format, List<String> removed) {}

    /** Only the selected alias divided by a CALCULATE of that same alias is post-aggregate sugar. */
    public static AliasRatio aliasRatio(Exp expression, Set<String> aliases, String name) {
        Exp root = SqlExpressionAnalysis.unwrap(expression);
        Exp scaledRatio = percentOperand(root);
        if (scaledRatio != null) root = scaledRatio;
        if (!(root instanceof SqlBinaryExp division) || !"/".equals(division.getOperator())) return null;
        // 100 * n / denominator binds the multiplication to the numerator.
        Exp numerator = SqlExpressionAnalysis.unwrap(division.getLeft());
        Exp scaledNumerator = scaledRatio == null ? percentOperand(numerator) : null;
        if (scaledNumerator != null) numerator = scaledNumerator;
        String format = scaledRatio != null || scaledNumerator != null ? "percent" : "ratio";
        if (!(numerator instanceof SqlColumnRefExp field)
                || !aliases.contains(field.getColumnName())) return null;

        Exp denominator = SqlExpressionAnalysis.unwrap(division.getRight());
        if (denominator instanceof SqlFunctionExp guard && "NULLIF".equalsIgnoreCase(guard.getFunctionName())
                && guard.getArgs().size() == 2) {
            denominator = SqlExpressionAnalysis.unwrap(guard.getArgs().get(0));
        }
        if (!(denominator instanceof SqlCalculateExp calculate) || calculate.getArgs().size() != 2
                || !(SqlExpressionAnalysis.unwrap(calculate.getArgs().get(0)) instanceof SqlFunctionExp sum)
                || !"SUM".equalsIgnoreCase(sum.getFunctionName()) || sum.getArgs().size() != 1
                || !(SqlExpressionAnalysis.unwrap(sum.getArgs().get(0)) instanceof SqlColumnRefExp measure)
                || !field.getColumnName().equals(measure.getColumnName())
                || !(SqlExpressionAnalysis.unwrap(calculate.getArgs().get(1)) instanceof SqlRemoveExp remove)) {
            return null;
        }
        try {
            validate(root);
        } catch (ExpressionBindingException failure) {
            throw failure.at(name, "calculatedFields[" + name + "]");
        }
        List<String> keys = remove.getFieldNames();
        if (keys.isEmpty()) throw new IllegalArgumentException("CALCULATE_REMOVE_FIELD_NOT_GROUPED");
        return new AliasRatio(field.getColumnName(), format, List.copyOf(keys));
    }

    private static Exp percentOperand(Exp exp) {
        if (!(exp instanceof SqlBinaryExp product) || !"*".equals(product.getOperator())) return null;
        if (isHundred(product.getLeft())) return SqlExpressionAnalysis.unwrap(product.getRight());
        if (isHundred(product.getRight())) return SqlExpressionAnalysis.unwrap(product.getLeft());
        return null;
    }

    private static boolean isHundred(Exp exp) {
        return SqlExpressionAnalysis.unwrap(exp) instanceof SqlLiteralExp literal && "100".equals(literal.getLiteral());
    }

    public static void validate(Exp exp) {
        validateBound(exp, Map.of());
    }

    static Value validateBound(Exp exp, Map<String, CalculatedDbColumn> columns) {
        return new CalculateExpressionAnalyzer(columns).visit(exp, false);
    }

    public static boolean containsCalculate(Exp exp) {
        return SqlExpressionAnalysis.analyze(exp).hasCalculate();
    }

    // Resolve each dependency once from its bound output. Expanding alias ASTs recursively
    // would duplicate work on shared subexpressions and could rebind same-name sources.
    private Value visit(Exp exp, boolean insideCalculate) {
        Exp node = SqlExpressionAnalysis.unwrap(exp);
        if (node instanceof SqlColumnRefExp ref) {
            CalculatedDbColumn column = columns.get(ref.getColumnName());
            if (column == null) return Value.NONE;
            Value value = column.getSqlFragment().getCalculateValue();
            if (insideCalculate && value != Value.NONE) throw nested();
            return value;
        }
        if (node instanceof SqlCalculateExp calculate) {
            if (insideCalculate) throw nested();
            visitAll(calculate.getArgs(), true);
            return Value.DIRECT;
        }
        if (node instanceof SqlBinaryExp binary) {
            Value left = visit(binary.getLeft(), insideCalculate);
            Value right = visit(binary.getRight(), insideCalculate);
            if ("/".equals(binary.getOperator()) && right != Value.NONE && right != Value.GUARDED) {
                throw new ExpressionBindingException("CALCULATE_RATIO_REQUIRES_NULLIF",
                        "A CALCULATE denominator requires a zero guard.");
            }
            return left == Value.NONE && right == Value.NONE ? Value.NONE : Value.DERIVED;
        }
        if (node instanceof SqlUnaryExp unary) {
            return visit(unary.getOperand(), insideCalculate) == Value.NONE ? Value.NONE : Value.DERIVED;
        }
        if (node instanceof SqlFunctionExp function) {
            List<Exp> args = function.getArgs();
            String name = function.getFunctionName();
            if ("NULLIF".equalsIgnoreCase(name) && args.size() == 2 && isZeroLiteral(args.get(1))) {
                Value first = visit(args.get(0), insideCalculate);
                if (first == Value.DIRECT) return Value.GUARDED;
                return first == Value.NONE ? Value.NONE : Value.DERIVED;
            }
            Value value = visitAll(args, insideCalculate);
            if (value != Value.NONE && (AllowedFunctions.isAggregateFunction(name)
                    || AllowedFunctions.isWindowFunction(name))) {
                throw new ExpressionBindingException("CALCULATE_EXPR_UNSUPPORTED",
                        "An aggregate or window cannot consume CALCULATE at the same stage.");
            }
            return value;
        }
        if (node instanceof CapabilitySqlFunctionExp scalar) return visitAll(scalar.getArgs(), insideCalculate);
        if (node instanceof SqlListExp list) return visitAll(list.getItems(), insideCalculate);
        if (node instanceof SqlRemoveExp remove) return visitAll(remove.getArgs(), insideCalculate);
        return Value.NONE;
    }

    private static ExpressionBindingException nested() {
        return new ExpressionBindingException("CALCULATE_NESTED_UNSUPPORTED", "CALCULATE cannot be nested.");
    }

    private Value visitAll(List<Exp> args, boolean insideCalculate) {
        Value result = Value.NONE;
        for (Exp arg : args) {
            if (visit(arg, insideCalculate) != Value.NONE) result = Value.DERIVED;
        }
        return result;
    }

    private static boolean isZeroLiteral(Exp exp) {
        if (!(SqlExpressionAnalysis.unwrap(exp) instanceof SqlLiteralExp literal)) return false;
        String value = literal.getLiteral();
        return value != null && ("0".equals(value.trim()) || "0.0".equals(value.trim()));
    }
}
