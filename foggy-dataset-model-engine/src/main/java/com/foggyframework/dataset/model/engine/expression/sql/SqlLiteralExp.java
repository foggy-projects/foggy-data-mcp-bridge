package com.foggyframework.dataset.model.engine.expression.sql;

import com.foggyframework.dataset.model.engine.expression.SqlExpressionAnalysis;
import com.foggyframework.dataset.model.engine.expression.SqlFragment;
import com.foggyframework.fsscript.exp.AbstractExp;
import com.foggyframework.fsscript.exp.NullExp;
import com.foggyframework.fsscript.parser.spi.Exp;
import com.foggyframework.fsscript.parser.spi.ExpEvaluator;

/**
 * SQL 字面量表达式
 * <p>
 * 表示数字、字符串等字面量值，执行时直接返回 SQL 字面量。
 * </p>
 *
 * @author Foggy
 * @since 1.0
 */
public class SqlLiteralExp extends AbstractExp<String> {

    private static final long serialVersionUID = 1L;

    public SqlLiteralExp(String literal) {
        super(literal);
    }

    public String getLiteral() {
        return value;
    }

    // FSScript evaluates NullExp to Java null. SQL needs an operand with provenance.
    static SqlFragment operand(Exp expression, ExpEvaluator evaluator) {
        return SqlExpressionAnalysis.unwrap(expression) instanceof NullExp
                ? SqlFragment.ofLiteral("NULL") : (SqlFragment) expression.evalResult(evaluator);
    }

    @Override
    public Object evalValue(ExpEvaluator evaluator) {
        return SqlFragment.ofLiteral(value);
    }

    @Override
    public Class<?> getReturnType(ExpEvaluator evaluator) {
        return SqlFragment.class;
    }

    @Override
    public String toString() {
        return "[SqlLiteral:" + value + "]";
    }
}
