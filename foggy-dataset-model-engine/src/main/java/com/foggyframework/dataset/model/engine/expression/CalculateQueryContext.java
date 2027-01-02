package com.foggyframework.dataset.model.engine.expression;

import com.foggyframework.dataset.model.engine.query.ProjectionBinding;
import com.foggyframework.dataset.model.spi.DbQueryColumn;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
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
            // A projected rename may inherit the explicit group key from its source.
            String source = binding.source().getName();
            boolean inherited = !name.equals(source) && groupByFields.contains(source)
                    && !context.getGroupAggregations().declaresGroupKey(name);
            keys.add(inherited ? source : name);
        }
        return new CalculateQueryContext(List.copyOf(keys), selectedFields, systemSliceFields,
                supportsGroupedAggregateWindow, timeWindowPostCalculatedFields);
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
