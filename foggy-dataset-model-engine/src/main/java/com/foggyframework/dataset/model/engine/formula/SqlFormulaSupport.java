package com.foggyframework.dataset.model.engine.formula;

import com.foggyframework.core.ex.RX;
import com.foggyframework.core.utils.StringUtils;
import com.foggyframework.dataset.db.dialect.FDialect;
import com.foggyframework.dataset.model.engine.query.JdbcQuery;
import com.foggyframework.dataset.model.i18n.DatasetMessages;
import com.foggyframework.dataset.model.spi.DbColumn;
import com.foggyframework.dataset.model.spi.support.AggregationDbColumn;
import com.foggyframework.dataset.model.spi.DbColumnRenderContext;
import org.springframework.context.ApplicationContext;

import java.util.ArrayList;
import java.util.List;

public abstract class SqlFormulaSupport implements SqlFormula {

    protected ApplicationContext appCtx;

    public SqlFormulaSupport(ApplicationContext appCtx) {
        this.appCtx = appCtx;
    }

    @Override
    public Object buildAndAddToJdbcCond(JdbcQuery.JdbcListCond listCond, String type, DbColumn sqlColumn, String alias, Object value, String link) {
//        String name = sqlColumn.getName();
        if (StringUtils.isEmpty(value)) {
            return buildAndAddEmptyToJdbcCond(listCond, type, sqlColumn, alias, value, link);
        }
        if (value instanceof List) {
            List<?> original = (List<?>) value;
            List<Object> v = new ArrayList<>(original.size());
            for (Object item : original) {
                v.add(formatValue(sqlColumn, type, item, true));
            }
            return buildAndAddListSqlToJdbcCond(listCond, type, sqlColumn, alias, v, link);
        } else {
            return buildAndAddObjectToJdbcCond(listCond, type, sqlColumn, alias, formatValue(sqlColumn, type, value, false), link);
        }
    }

    @Override
    public Object buildAndAddToJdbcCond(JdbcQuery.JdbcListCond listCond, String type, DbColumn sqlColumn,
                                        String alias, Object value, String link, FDialect dialect) {
        try (DbColumnRenderContext.Scope ignored = DbColumnRenderContext.useDialect(dialect)) {
            return buildAndAddToJdbcCond(listCond, type, sqlColumn, alias, value, link);
        }
    }

    private Object formatValue(DbColumn sqlColumn, String type, Object value, boolean listElement) {
        if (sqlColumn.isCalculatedField() || sqlColumn instanceof AggregationDbColumn) {
            var outputType = ProjectionFilterValues.typeOf(sqlColumn);
            if (ProjectionFilterValues.isNumeric(outputType)) {
                return ProjectionFilterValues.bind(DbColumnRenderContext.getDialect(),
                        outputType, sqlColumn.getName(), type, value);
            }
            // Preserve scalar passthrough and the existing list formatter (e.g. JDBC dates).
            if (sqlColumn.isCalculatedField() && !listElement) return value;
        }
        try {
            return sqlColumn.getFormatter(true).format(value);
        } catch (NumberFormatException | ClassCastException e) {
            String actualType = value == null ? "null" : value.getClass().getSimpleName();
            throw RX.throwAUserTip(
                    DatasetMessages.validationSliceValueFormatInvalid(sqlColumn.getName(), type, actualType),
                    DatasetMessages.systemException(),
                    null,
                    e);
        }
    }

    protected abstract Object buildAndAddListSqlToJdbcCond(JdbcQuery.JdbcListCond listCond, String type, DbColumn sqlColumn, String alias, List<Object> values, String link);

    protected abstract Object buildAndAddEmptyToJdbcCond(JdbcQuery.JdbcListCond listCond, String type, DbColumn sqlColumn, String alias, Object value, String link);

    protected abstract Object buildAndAddObjectToJdbcCond(JdbcQuery.JdbcListCond listCond, String type, DbColumn sqlColumn, String alias, Object value, String link);

    protected void throwOnlySupportListError() {
        throw RX.throwAUserTip(DatasetMessages.formulaListRequired());
    }

    protected void throwOnlySupportObjectError() {
        throw RX.throwAUserTip(DatasetMessages.formulaObjectRequired());
    }
}
