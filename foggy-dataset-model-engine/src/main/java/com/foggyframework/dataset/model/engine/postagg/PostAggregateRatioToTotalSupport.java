package com.foggyframework.dataset.model.engine.postagg;

import com.foggyframework.core.utils.StringUtils;
import com.foggyframework.dataset.model.def.query.request.CalculatedFieldDef;
import com.foggyframework.dataset.model.def.query.request.DbQueryRequestDef;
import com.foggyframework.dataset.model.def.query.request.PostAggregateCalculationDef;
import com.foggyframework.dataset.model.engine.expression.CalculateExpressionAnalyzer;
import com.foggyframework.dataset.model.engine.expression.CalculatedFieldService;
import com.foggyframework.dataset.model.engine.expression.InlineExpressionParser;
import com.foggyframework.dataset.model.engine.expression.SqlExpressionAnalysis;
import com.foggyframework.fsscript.parser.spi.Exp;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class PostAggregateRatioToTotalSupport {

    private static final Pattern RATIO_TO_TOTAL_SUGAR_PATTERN = Pattern.compile(
            "(?i)^\\s*(?:ratio_to_total|ratioToTotal)\\s*\\(\\s*([A-Za-z_][A-Za-z0-9_$]*)\\s*\\)\\s*$");
    private static final Pattern CUMULATIVE_RATIO_TO_TOTAL_SUGAR_PATTERN = Pattern.compile(
            "(?i)^\\s*(?:cumulative_ratio_to_total|cumulativeRatioToTotal)\\s*\\(\\s*([A-Za-z_][A-Za-z0-9_$]*)\\s*(?:,\\s*desc\\s*)?\\)\\s*$");
    private static final Pattern CUMULATIVE_SUM_SUGAR_PATTERN = Pattern.compile(
            "(?i)^\\s*(?:cumulative_sum|cumulativeSum)\\s*\\(\\s*([A-Za-z_][A-Za-z0-9_$]*)\\s*(?:,\\s*desc\\s*)?\\)\\s*$");
    private static final Pattern RANK_BY_MEASURE_SUGAR_PATTERN = Pattern.compile(
            "(?i)^\\s*(?:rank_by|rankBy|rank_desc|rankDesc)\\s*\\(\\s*([A-Za-z_][A-Za-z0-9_$]*)\\s*(?:,\\s*desc\\s*)?\\)\\s*$");

    private PostAggregateRatioToTotalSupport() {
    }

    // Diagnostic only, after both the special grammar and the scalar compiler have rejected the input.
    private static final Pattern UNSUPPORTED_RESULT_SYNTAX = Pattern.compile(
            "(?i)\\b(?:over|rank_by|rankBy|rank_desc|rankDesc|ratio_to_total|ratioToTotal|cumulative_sum|"
                    + "cumulativeSum|cumulative_ratio_to_total|cumulativeRatioToTotal)\\s*\\(");

    public static String invalidExpressionCode(String expression) {
        return UNSUPPORTED_RESULT_SYNTAX.matcher(expression).find()
                ? "POST_AGGREGATE_CALCULATED_FIELD_UNSUPPORTED" : "CALCULATED_FIELD_EXPRESSION_INVALID";
    }

    /** Resolve the outer call, including expressions such as SUM(IF(...)). */
    public static Set<String> selectedAggregateAliases(List<String> columns) {
        Set<String> aliases = new LinkedHashSet<>();
        if (columns == null) return aliases;
        for (String column : columns) {
            var parsed = InlineExpressionParser.parse(column);
            if (parsed != null && parsed.hasAlias() && isAggregateExpression(parsed.getExpression(), null)) {
                aliases.add(parsed.getAlias());
            }
        }
        return aliases;
    }

    public static Set<String> selectedAggregateAliases(DbQueryRequestDef queryRequest) {
        Set<String> aliases = selectedAggregateAliases(queryRequest.getColumns());
        if (queryRequest.getCalculatedFields() != null) {
            for (CalculatedFieldDef field : queryRequest.getCalculatedFields()) {
                if (field != null && StringUtils.isNotEmpty(field.getName())
                        && !hasWindowClause(field)
                        && isAggregateExpression(field.getExpression(), field.getCompiledExp())) {
                    aliases.add(field.getName());
                }
            }
        }
        return aliases;
    }

    private static boolean isAggregateExpression(String expression, Exp compiled) {
        if (StringUtils.isEmpty(expression)) return false;
        if (compiled == null) {
            try {
                compiled = CalculatedFieldService.compileExpression(expression);
            } catch (RuntimeException deferred) {
                // This discovery pass also sees post-aggregate sugar and unvalidated request fields.
                // Leave normalization and typed failures to the corresponding processor.
                return false;
            }
        }
        return SqlExpressionAnalysis.isRootAggregate(compiled);
    }

    private static boolean hasWindowClause(CalculatedFieldDef field) {
        return field.getPartitionBy() != null || field.getWindowOrderBy() != null
                || StringUtils.isNotEmpty(field.getWindowFrame());
    }

    public static PostAggregateCalculationDef toCalculation(CalculatedFieldDef field, Set<String> aggregateAliases) {
        // RANK() with an explicit window has its own partition and ordering semantics.
        if (hasWindowClause(field)) return null;
        return toCalculation(field.getName(), field.getExpression(), aggregateAliases);
    }

    public static PostAggregateCalculationDef toCalculation(String name,
                                                            String expression,
                                                            Set<String> selectedAggregateAliases) {
        if (StringUtils.isEmpty(expression)) {
            return null;
        }
        Matcher sugar = RATIO_TO_TOTAL_SUGAR_PATTERN.matcher(expression);
        if (sugar.matches()) {
            return new PostAggregateCalculationDef(name, "ratioToTotal", sugar.group(1), "grandTotal", "ratio");
        }
        Matcher cumulativeRatioSugar = CUMULATIVE_RATIO_TO_TOTAL_SUGAR_PATTERN.matcher(expression);
        if (cumulativeRatioSugar.matches()) {
            return new PostAggregateCalculationDef(name, "cumulativeRatioToTotal", cumulativeRatioSugar.group(1), "grandTotal", "ratio");
        }
        Matcher cumulativeSumSugar = CUMULATIVE_SUM_SUGAR_PATTERN.matcher(expression);
        if (cumulativeSumSugar.matches()) {
            return new PostAggregateCalculationDef(name, "cumulativeSum", cumulativeSumSugar.group(1), "grandTotal", "value");
        }
        Matcher rankSugar = RANK_BY_MEASURE_SUGAR_PATTERN.matcher(expression);
        if (rankSugar.matches()) {
            return new PostAggregateCalculationDef(name, "rankByMeasure", rankSugar.group(1), "grandTotal", "value");
        }
        if (selectedAggregateAliases == null || selectedAggregateAliases.isEmpty()) {
            return null;
        }
        if (expression.toLowerCase(Locale.ROOT).contains("calculate")) {
            Exp root;
            try {
                root = CalculatedFieldService.compileExpression(expression);
            } catch (RuntimeException invalid) {
                return null; // Let normal expression validation report the syntax error.
            }
            var ratio = CalculateExpressionAnalyzer.aliasRatio(root, selectedAggregateAliases, name);
            if (ratio != null) {
                return PostAggregateCalculationDef.calculatedRatio(name, ratio.measure(), ratio.format(), ratio.removed());
            }
        }
        String normalized = stripOuterParentheses(expression.toLowerCase(Locale.ROOT)
                .replaceAll("\\s+", "")
                .replace("\"", "")
                .replace("`", ""));
        String format = "ratio";
        if (normalized.endsWith("*100")) {
            normalized = stripOuterParentheses(normalized.substring(0, normalized.length() - 4));
            format = "percent";
        } else if (normalized.startsWith("100*")) {
            normalized = stripOuterParentheses(normalized.substring(4));
            format = "percent";
        }
        for (String alias : selectedAggregateAliases) {
            if (StringUtils.isEmpty(alias)) {
                continue;
            }
            String lowerAlias = alias.toLowerCase(Locale.ROOT);
            if (matchesRatioToGrandTotal(normalized, lowerAlias)) {
                return new PostAggregateCalculationDef(name, "ratioToTotal", alias, "grandTotal", format);
            }
            if (matchesCumulativeRatioToGrandTotal(normalized, lowerAlias)) {
                return new PostAggregateCalculationDef(name, "cumulativeRatioToTotal", alias, "grandTotal", format);
            }
            if (matchesCumulativeSum(normalized, lowerAlias)) {
                return new PostAggregateCalculationDef(name, "cumulativeSum", alias, "grandTotal", "value");
            }
            if (matchesRankByMeasure(normalized, lowerAlias)) {
                return new PostAggregateCalculationDef(name, "rankByMeasure", alias, "grandTotal", "value");
            }
        }
        if ("rank()".equals(normalized)) {
            return new PostAggregateCalculationDef(name, "rankByMeasure",
                    selectedAggregateAliases.iterator().next(), "grandTotal", "value");
        }
        return null;
    }

    private static boolean matchesRatioToGrandTotal(String normalized, String alias) {
        return (alias + "/sum(" + alias + ")over()").equals(normalized)
                || (alias + "/nullif(sum(" + alias + ")over(),0)").equals(normalized)
                || (alias + "/sum(" + alias + ")").equals(normalized)
                || (alias + "/nullif(sum(" + alias + "),0)").equals(normalized);
    }

    private static boolean matchesCumulativeRatioToGrandTotal(String normalized, String alias) {
        String cumulativeSum = cumulativeSumExpression(alias);
        String cumulativeSumWithoutFrame = cumulativeSumExpressionWithoutFrame(alias);
        return (cumulativeSum + "/sum(" + alias + ")over()").equals(normalized)
                || (cumulativeSum + "/nullif(sum(" + alias + ")over(),0)").equals(normalized)
                || (cumulativeSumWithoutFrame + "/sum(" + alias + ")over()").equals(normalized)
                || (cumulativeSumWithoutFrame + "/nullif(sum(" + alias + ")over(),0)").equals(normalized);
    }

    private static boolean matchesCumulativeSum(String normalized, String alias) {
        return cumulativeSumExpression(alias).equals(normalized)
                || cumulativeSumExpressionWithoutFrame(alias).equals(normalized);
    }

    private static boolean matchesRankByMeasure(String normalized, String alias) {
        return ("rank()over(orderby" + alias + "desc)").equals(normalized);
    }

    private static String cumulativeSumExpression(String alias) {
        return "sum(" + alias + ")over(orderby" + alias + "descrowsbetweenunboundedprecedingandcurrentrow)";
    }

    private static String cumulativeSumExpressionWithoutFrame(String alias) {
        return "sum(" + alias + ")over(orderby" + alias + "desc)";
    }

    private static String stripOuterParentheses(String expression) {
        String current = expression == null ? "" : expression;
        while (current.length() >= 2 && current.charAt(0) == '(' && current.charAt(current.length() - 1) == ')'
                && wrapsWholeExpression(current)) {
            current = current.substring(1, current.length() - 1);
        }
        return current;
    }

    private static boolean wrapsWholeExpression(String expression) {
        int depth = 0;
        for (int i = 0; i < expression.length(); i++) {
            char ch = expression.charAt(i);
            if (ch == '(') {
                depth++;
            } else if (ch == ')') {
                depth--;
                if (depth == 0 && i < expression.length() - 1) {
                    return false;
                }
                if (depth < 0) {
                    return false;
                }
            }
        }
        return depth == 0;
    }
}
