package com.foggyframework.dataset.model.cache.fingerprint;

import com.foggyframework.dataset.model.def.query.request.CondRequestDef;
import com.foggyframework.dataset.model.def.query.request.DbQueryRequestDef;
import com.foggyframework.dataset.model.def.query.request.PostAggregateCalculationDef;
import com.foggyframework.dataset.model.def.query.request.SliceRequestDef;
import com.foggyframework.dataset.model.engine.postagg.PostAggregateRatioToTotalSupport;
import com.foggyframework.dataset.model.engine.query.JdbcQuery;
import com.foggyframework.dataset.model.plugins.result_set_filter.ModelResultContext;
import com.foggyframework.dataset.model.spi.support.CalculatedDbColumn;

import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 查询指纹构建器
 * <p>
 * 从 {@link ModelResultContext} 构建 {@link QueryFingerprint}。
 * 支持从 JdbcQuery（包含权限条件）或 DbQueryRequestDef 构建。
 * </p>
 *
 * @author foggy-framework
 * @since 8.2.0
 */
public class QueryFingerprintBuilder {

    /**
     * 非确定性函数列表
     */
    private static final Pattern NON_DETERMINISTIC_FUNCTION = Pattern.compile(
            "(?i)\\b(?:(?:RAND|RANDOM|NOW|UUID|NEWID|GETDATE)\\s*\\(|CURRENT_TIMESTAMP\\b"
                    + "|CURRENT_DATE\\b|CURRENT_TIME\\b|SYSDATE\\b"
                    // SQLite reads the system clock when its time value is omitted or 'now'.
                    + "|(?:DATE|TIME|DATETIME|JULIANDAY|UNIXEPOCH)\\s*\\(\\s*(?:\\)|['\"]now['\"]\\s*[,)]))");

    /**
     * 从 ModelResultContext 构建指纹
     * <p>
     * 查询前后使用相同的请求条件。预先绑定的 JDBC 条件也参与键计算，
     * 执行阶段生成的 JDBC 条件仍须进行可缓存性校验。
     * </p>
     *
     * @param context 查询上下文
     * @return 查询指纹
     */
    public QueryFingerprint build(ModelResultContext context) {
        DbQueryRequestDef request = context.getRequest().getParam();
        JdbcQuery jdbcQuery = context.getQuery();

        QueryFingerprint.QueryFingerprintBuilder builder = QueryFingerprint.builder()
                .modelName(request.getQueryModel())
                .distinct(request.isDistinct())
                .returnTotal(request.isReturnTotal())
                .excludedColumns(request.getExColumns())
                .start(context.getRequest().getStart())
                .pageNo(context.getRequest().getPage())
                .pageSize(context.getRequest().getLimit() != null
                        ? context.getRequest().getLimit() : context.getRequest().getPageSize());

        if (context.getAuthorizationSignature() != null
                && context.getAuthorizationSignature().isUsableAt(java.time.Instant.now())) {
            String signature = context.getAuthorizationSignature().value();
            builder.fieldAccessHash(signature)
                    .deniedColumnsHash(signature)
                    .systemSliceHash(signature)
                    .securityContextHash(signature)
                    .securityPolicyHash(signature);
        } else {
            builder.hasIncompleteSecurityPolicy(true);
        }

        ConditionExtractResult result = extractConditionsFromRequest(request);
        // L1 reuses the complete ordered result. The count marks the boundary between
        // public projections and definition signatures, including duplicate occurrences.
        List<String> columns = new ArrayList<>();
        if (request.getColumns() != null) columns.addAll(request.getColumns());
        int selected = columns.size();
        addCalculationSignatures(request, context, columns, result);
        builder.columns(columns).calculatedFieldCount(columns.size() - selected);

        // 提取分组
        builder.groupBy(extractGroupBy(request));

        // 提取排序
        builder.orderBy(extractOrderBy(request));

        if (jdbcQuery != null) {
            ConditionExtractResult jdbc = extractConditionsFromJdbcQuery(jdbcQuery);
            // A generated WHERE/HAVING is a second representation of the request. It is
            // unavailable at L1 lookup. Keep the authorization signature and all JDBC vetoes.
            var executed = context.getQueryResult();
            if (executed == null || executed.getQueryEngine() == null
                    || executed.getQueryEngine().getJdbcQuery() != jdbcQuery) {
                result.signatures.addAll(jdbc.signatures);
            }
            result.hasRawSql |= jdbc.hasRawSql;
            result.hasNonDeterministic |= jdbc.hasNonDeterministic;
            result.hasUnsupportedValue |= jdbc.hasUnsupportedValue;
        }
        builder.conditionSignatures(result.signatures)
                .hasRawSql(result.hasRawSql)
                .hasNonDeterministic(result.hasNonDeterministic)
                .hasUnsupportedValue(result.hasUnsupportedValue);

        return builder.build();
    }

    /** Use the request definition on both sides of compilation. Bound SQL is not yet
     * available at lookup and must not become a second identity at write time. */
    private void addCalculationSignatures(DbQueryRequestDef request, ModelResultContext context,
                                          List<String> columns, ConditionExtractResult result) {
        Set<String> declared = new HashSet<>();
        List<PostAggregateCalculationDef> converted = new ArrayList<>();
        if (request.getCalculatedFields() != null && !request.getCalculatedFields().isEmpty()) {
            var aliases = PostAggregateRatioToTotalSupport.selectedAggregateAliases(request);
            for (var field : request.getCalculatedFields()) {
                declared.add(field.getName());
                var post = PostAggregateRatioToTotalSupport.toCalculation(field, aliases);
                if (post != null) {
                    converted.add(post);
                    continue;
                }
                var order = field.getWindowOrderBy() == null ? null : field.getWindowOrderBy().stream()
                        .map(item -> Arrays.asList(item.getField(), item.getDir())).toList();
                var definition = Arrays.asList(field.getName(), field.getAlias(), field.getExpression(),
                        field.getAgg(), field.getDefaultAggregation(), field.getPartitionBy(), order,
                        field.getWindowFrame(), field.getType(), field.getEmptyDefault(),
                        field.getOrigin() == null ? null : field.getOrigin().name(), field.getModelExtData());
                columns.add(nodeSignature("calculation", encodeCanonical(definition, result)));
                result.hasNonDeterministic |= containsNonDeterministicFunction(field.getExpression());
            }
        }
        // Match JdbcModelQueryEngine.normalizePostAggregateCalculations at both lookup
        // and write: explicit post-aggregate outputs precede converted shorthand.
        if (request.getPostAggregateCalculations() != null) {
            for (var post : request.getPostAggregateCalculations()) {
                columns.add(postAggregateSignature(post, result));
            }
        }
        for (var post : converted) columns.add(postAggregateSignature(post, result));
        if (context.getCalculatedColumns() != null) {
            for (CalculatedDbColumn bound : context.getCalculatedColumns()) {
                result.hasNonDeterministic |= containsNonDeterministicFunction(bound.getDeclare());
                // Pre-bound columns supplied without request definitions still need their SQL identity.
                if (!declared.contains(bound.getName())) {
                    columns.add(bound.getName() + ":" + StableCanonicalEncoder.sha256(bound.getDeclare()));
                }
            }
        }
    }

    private String postAggregateSignature(PostAggregateCalculationDef post, ConditionExtractResult result) {
        var definition = Arrays.asList(post.getName(), post.getKind(), post.getMeasure(),
                post.getScope(), post.getFormat(), post.getRemovedGroupKeys(), post.isDefaultWindowFrame(),
                post.getWindowMultiplier());
        return nodeSignature("post-aggregate", encodeCanonical(definition, result));
    }

    /**
     * 提取分组列
     */
    private List<String> extractGroupBy(DbQueryRequestDef request) {
        if (request.getGroupBy() == null || request.getGroupBy().isEmpty()) {
            return Collections.emptyList();
        }

        return request.getGroupBy().stream()
                .map(g -> (g.isInferred() ? "auto:" : "explicit:")
                        + g.getField() + (g.getAgg() != null ? ":" + g.getAgg() : ""))
                .sorted()
                .collect(Collectors.toList());
    }

    /**
     * 提取排序
     */
    private List<String> extractOrderBy(DbQueryRequestDef request) {
        if (request.getOrderBy() == null || request.getOrderBy().isEmpty()) {
            return Collections.emptyList();
        }

        return request.getOrderBy().stream()
                .map(o -> o.getField() + ":" + (o.getDir() != null ? o.getDir() : "asc")
                        + (o.isNullFirst() ? ":nullFirst" : "") + (o.isNullLast() ? ":nullLast" : ""))
                .collect(Collectors.toList()); // 保持原顺序，不排序
    }

    /**
     * 从 JdbcQuery 提取条件签名（包含权限注入的条件）
     */
    private ConditionExtractResult extractConditionsFromJdbcQuery(JdbcQuery query) {
        ConditionExtractResult result = new ConditionExtractResult();
        result.hasRawSql = query.isRawSqlConditionAdded();

        String where = canonicalizeJdbcList(query.getWhere(), result);
        if (where != null) {
            result.signatures.add(nodeSignature("where", where));
        }

        String having = canonicalizeJdbcList(query.getHaving(), result);
        if (having != null) {
            result.signatures.add(nodeSignature("having", having));
        }
        return result;
    }

    /**
     * Canonicalizes a JDBC condition list while preserving its tree and
     * sequence. JDBC links are stored on each child, so globally sorting leaf
     * signatures would erase parentheses and may also change link semantics.
     */
    private String canonicalizeJdbcList(JdbcQuery.JdbcListCond cond, ConditionExtractResult result) {
        if (cond == null || cond.getConds() == null || cond.getConds().isEmpty()) {
            return null;
        }

        List<String> children = new ArrayList<>(cond.getConds().size());
        for (JdbcQuery.JdbcCond c : cond.getConds()) {
            String child = canonicalizeJdbcCondition(c, result);
            if (child != null) {
                children.add(child);
            }
        }
        return encodeSignatures(children);
    }

    private String canonicalizeJdbcCondition(JdbcQuery.JdbcCond condition,
                                             ConditionExtractResult result) {
        if (condition == null) {
            result.hasUnsupportedValue = true;
            return nodeSignature("unsupported", encodeCanonical(null, result));
        }

        String link = StableCanonicalEncoder.segment("link",
                encodeCanonical(condition.getLink(), result));
        if (condition instanceof JdbcQuery.SqlFragmentCond sqlFragment) {
            result.hasRawSql = true;
            if (containsNonDeterministicFunction(sqlFragment.getSqlFragment())) {
                result.hasNonDeterministic = true;
            }
            return nodeSignature("raw-sql", link
                    + StableCanonicalEncoder.segment("sql",
                    encodeCanonical(sqlFragment.getSqlFragment(), result)));
        }
        if (condition instanceof JdbcQuery.QueryTypeValueCond queryTypeValue) {
            return nodeSignature("query-type-value", link
                    + StableCanonicalEncoder.segment("name",
                    encodeCanonical(queryTypeValue.getName(), result))
                    + StableCanonicalEncoder.segment("queryType",
                    encodeCanonical(queryTypeValue.getQueryType(), result))
                    + StableCanonicalEncoder.segment("value",
                    encodeCanonical(queryTypeValue.getValue(), result)));
        }
        if (condition instanceof JdbcQuery.ValueCond valueCondition) {
            if (containsNonDeterministicFunction(valueCondition.getSqlFragment())) {
                result.hasNonDeterministic = true;
            }
            return nodeSignature("sql-value", link
                    + StableCanonicalEncoder.segment("sql",
                    encodeCanonical(valueCondition.getSqlFragment(), result))
                    + StableCanonicalEncoder.segment("value",
                    encodeCanonical(valueCondition.getValue(), result)));
        }
        if (condition instanceof JdbcQuery.ListValueCond listValueCondition) {
            if (containsNonDeterministicFunction(listValueCondition.getSqlFragment())) {
                result.hasNonDeterministic = true;
            }
            return nodeSignature("sql-list-value", link
                    + StableCanonicalEncoder.segment("sql",
                    encodeCanonical(listValueCondition.getSqlFragment(), result))
                    + StableCanonicalEncoder.segment("value",
                    encodeCanonical(listValueCondition.getValue(), result)));
        }
        if (condition instanceof JdbcQuery.JdbcGroupCond group) {
            String children = canonicalizeJdbcList(group, result);
            if (children == null) {
                children = encodeSignatures(Collections.emptyList());
            }
            return nodeSignature("jdbc-group", link
                    + StableCanonicalEncoder.segment("children", children));
        }

        result.hasUnsupportedValue = true;
        return nodeSignature("unsupported", link
                + StableCanonicalEncoder.segment("type",
                encodeCanonical(condition.getClass(), result)));
    }

    /**
     * 从 request 提取条件签名（不包含权限条件）
     */
    private ConditionExtractResult extractConditionsFromRequest(DbQueryRequestDef request) {
        ConditionExtractResult result = new ConditionExtractResult();

        addConditions("where", request.getSlice(), result);
        addConditions("having", request.getHaving(), result);
        addConditions("post", request.getPostSlice(), result);
        return result;
    }

    private void addConditions(String stage, List<SliceRequestDef> conditions, ConditionExtractResult result) {
        if (conditions == null || conditions.isEmpty()) return;
        // Only the top-level AND within one stage is commutative. Keep nested trees intact.
        List<String> signatures = new ArrayList<>(conditions.size());
        for (var condition : conditions) signatures.add(canonicalizeSlice(condition, result));
        Collections.sort(signatures);
        result.signatures.add(nodeSignature(stage, encodeSignatures(signatures)));
    }

    /**
     * Recursively canonicalizes one slice subtree. Each node is hashed before
     * it is returned so structurally different boolean expressions cannot
     * collapse merely because they contain the same leaves.
     */
    private String canonicalizeSlice(CondRequestDef cond, ConditionExtractResult result) {
        if (cond == null) {
            result.hasUnsupportedValue = true;
            return nodeSignature("unsupported", encodeCanonical(null, result));
        }
        if (cond._isExpressionCondition()) {
            result.hasRawSql = true;
            if (containsNonDeterministicFunction(cond.getExpr())) {
                result.hasNonDeterministic = true;
            }
            return nodeSignature("expression", StableCanonicalEncoder.segment("expression",
                    encodeCanonical(cond.getExpr(), result)));
        }
        if (cond._isLogicalGroup()) {
            List<String> children = new ArrayList<>(cond._getGroupChildren().size());
            for (CondRequestDef child : cond._getGroupChildren()) {
                children.add(canonicalizeSlice(child, result));
            }
            // AND and OR operands are commutative, but only within this exact
            // subtree. Sorting globally would erase parenthesis structure.
            Collections.sort(children);
            return nodeSignature("request-group",
                    StableCanonicalEncoder.segment("link",
                            encodeCanonical(cond._getGroupLink(), result))
                            + StableCanonicalEncoder.segment("children",
                            encodeSignatures(children)));
        }

        return nodeSignature("request-leaf",
                StableCanonicalEncoder.segment("field",
                        encodeCanonical(cond.getField(), result))
                        + StableCanonicalEncoder.segment("op",
                        encodeCanonical(cond.getOp(), result))
                        + StableCanonicalEncoder.segment("value",
                        encodeCanonical(cond.getValue(), result))
                        + StableCanonicalEncoder.segment("maxDepth",
                        encodeCanonical(cond.getMaxDepth(), result)));
    }

    private String encodeCanonical(Object value, ConditionExtractResult result) {
        Optional<String> encoded = StableCanonicalEncoder.encode(value);
        if (encoded.isEmpty()) {
            result.hasUnsupportedValue = true;
            return StableCanonicalEncoder.segment("unsupported", "");
        }
        return encoded.get();
    }

    private String encodeSignatures(List<String> signatures) {
        StringBuilder encoded = new StringBuilder(
                StableCanonicalEncoder.segment("size", Integer.toString(signatures.size())));
        for (String signature : signatures) {
            encoded.append(StableCanonicalEncoder.segment("child", signature));
        }
        return encoded.toString();
    }

    private String nodeSignature(String type, String payload) {
        return type + ":" + StableCanonicalEncoder.sha256(
                StableCanonicalEncoder.segment("type", type)
                        + StableCanonicalEncoder.segment("payload", payload));
    }

    /**
     * 检查 SQL 片段是否包含非确定性函数
     */
    public static boolean containsNonDeterministicFunction(String sql) {
        if (sql == null || sql.isEmpty()) {
            return false;
        }
        return NON_DETERMINISTIC_FUNCTION.matcher(sql).find();
    }

    /**
     * 条件提取结果
     */
    private static class ConditionExtractResult {
        List<String> signatures = new ArrayList<>();
        boolean hasRawSql = false;
        boolean hasNonDeterministic = false;
        boolean hasUnsupportedValue = false;
    }
}
