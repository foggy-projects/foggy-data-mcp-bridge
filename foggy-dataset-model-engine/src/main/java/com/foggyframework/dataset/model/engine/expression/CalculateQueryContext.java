package com.foggyframework.dataset.model.engine.expression;

import com.foggyframework.dataset.model.engine.query.GroupAggregations;
import com.foggyframework.dataset.model.engine.query.ProjectionBinding;
import com.foggyframework.dataset.model.spi.DbColumn;
import com.foggyframework.dataset.model.spi.DbQueryColumn;
import com.foggyframework.dataset.model.spi.support.CalculatedDbColumn;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.List;
import java.util.Set;

/**
 * Query-shape context required to lower CALCULATE expressions.
 */
public final class CalculateQueryContext {

    private final List<String> groupByFields;
    private final List<String> selectedFields;
    private final List<String> excludedFields;
    private final Set<String> systemSliceFields;
    private final boolean supportsGroupedAggregateWindow;
    private final boolean timeWindowPostCalculatedFields;

    public CalculateQueryContext(
            List<String> groupByFields,
            Set<String> systemSliceFields,
            boolean supportsGroupedAggregateWindow,
            boolean timeWindowPostCalculatedFields) {
        this(groupByFields, Collections.emptyList(), systemSliceFields,
                supportsGroupedAggregateWindow, timeWindowPostCalculatedFields);
    }

    public CalculateQueryContext(
            List<String> groupByFields,
            List<String> selectedFields,
            Set<String> systemSliceFields,
            boolean supportsGroupedAggregateWindow,
            boolean timeWindowPostCalculatedFields) {
        this(groupByFields, selectedFields, List.of(), systemSliceFields,
                supportsGroupedAggregateWindow, timeWindowPostCalculatedFields);
    }

    public CalculateQueryContext(
            List<String> groupByFields,
            List<String> selectedFields,
            List<String> excludedFields,
            Set<String> systemSliceFields,
            boolean supportsGroupedAggregateWindow,
            boolean timeWindowPostCalculatedFields) {
        this.excludedFields = excludedFields == null ? List.of() : new ArrayList<>(excludedFields);
        this.groupByFields = groupByFields == null
                ? Collections.emptyList()
                : Collections.unmodifiableList(new ArrayList<>(groupByFields));
        this.selectedFields = selectedFields == null
                ? Collections.emptyList()
                : Collections.unmodifiableList(new ArrayList<>(selectedFields));
        this.systemSliceFields = systemSliceFields == null
                ? Collections.emptySet()
                : Collections.unmodifiableSet(new LinkedHashSet<>(systemSliceFields));
        this.supportsGroupedAggregateWindow = supportsGroupedAggregateWindow;
        this.timeWindowPostCalculatedFields = timeWindowPostCalculatedFields;
    }

    public List<String> getGroupByFields() {
        return groupByFields;
    }

    /** Resolve keys from the projections that JDBC will group, leaving the selection intact. */
    CalculateQueryContext bindGroupKeys(SqlExpContext context, Set<String> deferred) {
        if (groupByFields.isEmpty() || selectedFields.isEmpty()) return this;
        List<DbQueryColumn> excluded = excludedFields.stream().map(context::tryResolveModelColumn).toList();
        Set<String> keys = new LinkedHashSet<>();
        for (String name : selectedFields) {
            if (deferred.contains(name)) continue;
            DbQueryColumn column = context.tryResolveColumn(name);
            if (column == null || excluded.contains(column)) continue;
            ProjectionBinding binding = context.getGroupAggregations().projection(column);
            if (binding.stage() != ProjectionBinding.Stage.GROUP_KEY) continue;
            keys.add(keyName(name, binding, context.getGroupAggregations()));
        }
        return new CalculateQueryContext(List.copyOf(keys), selectedFields, systemSliceFields,
                supportsGroupedAggregateWindow, timeWindowPostCalculatedFields);
    }

    private String keyName(String name, ProjectionBinding binding, GroupAggregations groups) {
        // A projected rename can inherit the explicit group key from its source.
        String source = binding.source().getName();
        return !name.equals(source) && groupByFields.contains(source) && !groups.declaresGroupKey(name)
                ? source : name;
    }

    /** An outer window reads the grouped projection aliases, never their underlying table SQL. */
    public List<String> partitionAliases(List<ProjectionBinding> projections, List<String> removed,
                                         GroupAggregations groups) {
        if (timeWindowPostCalculatedFields) throw new IllegalArgumentException("CALCULATE_TIMEWINDOW_POST_CALC_UNSUPPORTED");
        Map<String, DbColumn> keys = new LinkedHashMap<>();
        for (var binding : projections) {
            if (binding.stage() != ProjectionBinding.Stage.GROUP_KEY) continue;
            DbColumn column = binding.column();
            keys.putIfAbsent(keyName(column.getName(), binding, groups), column);
        }
        return remainingKeys(keys, removed, groups).stream().map(DbColumn::getAlias).toList();
    }

    /** Shared REMOVE eligibility, source identity and system constraints for both SQL stages. */
    public <T extends DbColumn> List<T> remainingKeys(Map<String, T> groupKeys, List<String> removeFields,
                                                      GroupAggregations groups) {
        // Eligibility is name-based. Only after validation can direct renames of the
        // same bound key (including its join path) share a partition identity.
        Set<DbColumn> removed = Collections.newSetFromMap(new IdentityHashMap<>());
        for (String removeField : removeFields) {
            T column = groupKeys.get(removeField);
            if (column == null) {
                throw new IllegalArgumentException("CALCULATE_REMOVE_FIELD_NOT_GROUPED: " + removeField);
            }
            removed.add(groups.projection(column).source());
        }

        List<T> remaining = new ArrayList<>();
        Set<DbColumn> retained = Collections.newSetFromMap(new IdentityHashMap<>());
        for (var entry : groupKeys.entrySet()) {
            String field = entry.getKey();
            T column = entry.getValue();
            DbColumn source = groups.projection(column).source();
            if (removed.contains(source)) {
                if (containsField(systemSliceFields, field)
                        || isConstrained(column, systemSliceFields)) {
                    throw new IllegalArgumentException("CALCULATE_SYSTEM_SLICE_OVERRIDE_DENIED: " + field);
                }
            } else if (retained.add(source)) {
                remaining.add(column);
            }
        }

        return List.copyOf(remaining);
    }

    private static boolean containsField(Set<String> fields, String candidate) {
        if (fields == null || fields.isEmpty()) {
            return false;
        }
        String base = baseField(candidate);
        for (String field : fields) {
            if (field.equals(candidate) || baseField(field).equals(base)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isConstrained(DbColumn column, Set<String> systemFields) {
        if (systemFields.isEmpty()) return false;
        if (containsField(systemFields, column.getName())) return true;
        return column instanceof CalculatedDbColumn calculated && calculated.getReferencedColumns().stream()
                .anyMatch(ref -> containsField(systemFields, ref.getName()));
    }

    private static String baseField(String field) {
        if (field == null) {
            return "";
        }
        int idx = field.indexOf('$');
        return (idx >= 0 ? field.substring(0, idx) : field).toLowerCase(Locale.ROOT);
    }

    public List<String> getSelectedFields() {
        return selectedFields;
    }

    public Set<String> getSystemSliceFields() {
        return systemSliceFields;
    }

    public boolean isSupportsGroupedAggregateWindow() {
        return supportsGroupedAggregateWindow;
    }

    public boolean isTimeWindowPostCalculatedFields() {
        return timeWindowPostCalculatedFields;
    }
}
