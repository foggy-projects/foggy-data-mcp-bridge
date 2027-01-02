package com.foggyframework.dataset.model.engine.query;

import com.foggyframework.dataset.model.engine.JdbcModelQueryEngine;
import com.foggyframework.dataset.model.spi.DbColumn;
import com.foggyframework.dataset.model.spi.DbQueryColumn;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CteProjectionNamesTest {
    @ParameterizedTest
    @CsvSource({
            "true, queryName, physicalAlias, queryName",
            "true, '', physicalAlias, physicalAlias",
            "true, , physicalAlias, physicalAlias",
            "true, ' ', physicalAlias, ' '",
            "false, physicalName, outputAlias, outputAlias",
            "false, physicalName, '', physicalName",
            "false, physicalName, , physicalName",
            "false, physicalName, ' ', ' '",
            "false, , ,"
    })
    void usesTheStageOneOutputWithoutQuoting(boolean query, String name, String alias, String expected) {
        DbColumn column = query ? mock(DbQueryColumn.class) : mock(DbColumn.class);
        when(column.getName()).thenReturn(name);
        when(column.getAlias()).thenReturn(alias);
        assertEquals(expected, CteProjectionNames.outputOf(column));
        assertEquals(expected, JdbcModelQueryEngine.getCteProjectionAlias(column));
    }
}
