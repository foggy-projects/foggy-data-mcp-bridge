package com.foggyframework.dataset.model.def.query.request;

import com.fasterxml.jackson.annotation.JsonIgnore;
import io.swagger.annotations.ApiModelProperty;
import lombok.AccessLevel;
import lombok.Setter;
import lombok.Data;

@Data
public class GroupRequestDef {
    @ApiModelProperty("列名称")
    String field;

    @ApiModelProperty(value = "聚合方式", notes = "COUNT 统计行数，若只统计非空值请在 columns 中使用 COUNT(字段)")
    String agg;

    /** Internal projection metadata, never a client-supplied grouping decision. */
    @JsonIgnore
    @Setter(AccessLevel.NONE)
    private transient boolean inferred;

    public static GroupRequestDef inferredProjection(String field) {
        GroupRequestDef item = new GroupRequestDef();
        item.field = field;
        item.inferred = true;
        return item;
    }
}
