package com.foggyframework.dataset.model.engine.query;

import com.foggyframework.core.utils.StringUtils;
import com.foggyframework.dataset.model.spi.DbColumn;
import com.foggyframework.dataset.model.spi.DbQueryColumn;

/** Unquoted stage output names. Only SQL renderers apply dialect quoting. */
public final class CteProjectionNames {
    private CteProjectionNames() {}

    public static String outputOf(DbColumn column) {
        if (column instanceof DbQueryColumn && StringUtils.isNotEmpty(column.getName())) {
            return column.getName();
        }
        return StringUtils.isNotEmpty(column.getAlias()) ? column.getAlias() : column.getName();
    }
}
