export const model = {
    name: 'CacheStock', idColumn: 'id',
    viewSql: `SELECT 1 AS id, 'A' AS warehouse, 1 AS pieces, 12 AS weight
        UNION ALL SELECT 2, 'A', 1, 20
        UNION ALL SELECT 3, 'B', 0, 20
        UNION ALL SELECT 4, 'A', 1, NULL`,
    properties: [{name: 'id', column: 'id', type: 'INTEGER'},
        {name: 'warehouse', column: 'warehouse', type: 'STRING'}],
    measures: [{name: 'pieces', column: 'pieces', type: 'INTEGER', aggregation: 'sum'},
        {name: 'weight', column: 'weight', type: 'INTEGER', aggregation: 'max'}]
};
