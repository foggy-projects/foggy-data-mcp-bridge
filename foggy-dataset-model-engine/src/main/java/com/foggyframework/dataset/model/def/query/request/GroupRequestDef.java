package com.foggyframework.dataset.model.def.query.request;

import io.swagger.annotations.ApiModelProperty;
import lombok.Data;

@Data
public class GroupRequestDef {
    @ApiModelProperty("列名称")
    String field;

    @ApiModelProperty(value = "聚合方式", notes = "COUNT 统计行数，若只统计非空值请在 columns 中使用 COUNT(字段)")
    String agg;

//    @ApiModelProperty(value = "如果为true，不会拼到group by后面")
//    boolean ignoreGroupBy;
}
