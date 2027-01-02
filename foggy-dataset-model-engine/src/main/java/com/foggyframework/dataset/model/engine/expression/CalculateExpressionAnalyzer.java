package com.foggyframework.dataset.model.engine.expression;

import com.foggyframework.dataset.model.engine.expression.sql.*;
import com.foggyframework.dataset.model.spi.support.CalculatedDbColumn;
import com.foggyframework.fsscript.parser.spi.Exp;

import java.util.List;
import java.util.Map;

/** Structural validation of CALCULATE, including already bound aliases at the same stage. */
public final class CalculateExpressionAnalyzer {
    public enum Value { NONE, DIRECT, GUARDED, DERIVED }

    private final Map<String, CalculatedDbColumn> columns;

    private CalculateExpressionAnalyzer(Map<String, CalculatedDbColumn> columns) {
        this.columns = columns;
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
