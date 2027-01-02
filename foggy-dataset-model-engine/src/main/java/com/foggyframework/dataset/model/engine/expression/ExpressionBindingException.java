package com.foggyframework.dataset.model.engine.expression;

/** A binding rule failed before the enclosing calculated field supplies its public path. */
public final class ExpressionBindingException extends IllegalArgumentException {
    private final String code;
    private final String reason;

    public ExpressionBindingException(String code, String reason) {
        super(code + ": " + reason);
        this.code = code;
        this.reason = reason;
    }

    QueryCalculationException at(String name, String path) {
        String suggestion = "CALCULATE_RATIO_REQUIRES_NULLIF".equals(code)
                ? "Use NULLIF(denominator, 0)." : "Aggregate row values only once at this stage.";
        var error = new QueryCalculationException(code, name, path + ".expression",
                reason, suggestion,
                java.util.Map.of("consumerStage", "group", "field", name, "safeToAutoRepair", false));
        error.initCause(this);
        return error;
    }
}
