package com.foggyframework.dataset.model.def.query.request;

import com.fasterxml.jackson.annotation.JsonIgnore;
import io.swagger.annotations.ApiModelProperty;
import lombok.AccessLevel;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.util.List;

/**
 * Post-aggregate calculated alias definition.
 *
 * <p>These calculations run after grouped aggregate aliases have been selected.
 * They intentionally do not share the same runtime bucket as CalculatedDbColumn,
 * whose expressions are compiled into the inner SELECT stage.</p>
 */
@Data
@NoArgsConstructor
public class PostAggregateCalculationDef {

    @ApiModelProperty(value = "Output alias", example = "salesShare")
    private String name;

    @ApiModelProperty(value = "Calculation kind", example = "ratioToTotal")
    private String kind;

    @ApiModelProperty(value = "Selected aggregate alias", example = "teamSales")
    private String measure;

    @ApiModelProperty(value = "Calculation scope. v1.6 supports grandTotal only", example = "grandTotal")
    private String scope = "grandTotal";

    @ApiModelProperty(value = "Output format. v1.6 supports ratio or percent", example = "ratio")
    private String format = "ratio";

    // Compiler metadata for a normalized CALCULATE expression, never trusted request SQL.
    @JsonIgnore
    @Setter(AccessLevel.NONE)
    private List<String> removedGroupKeys = List.of();

    // An unframed ordered SUM keeps SQL peer semantics. Named cumulative operations use ROWS.
    @JsonIgnore
    @Setter(AccessLevel.NONE)
    private boolean defaultWindowFrame;

    // Preserve a literal factor on window sums and ranks without changing their "value" format.
    @JsonIgnore
    @Setter(AccessLevel.NONE)
    private int windowMultiplier = 1;

    public static PostAggregateCalculationDef rank(String name, String measure, boolean scaled) {
        var result = new PostAggregateCalculationDef(name, "rankByMeasure", measure, "grandTotal", "value");
        if (scaled) result.windowMultiplier = 100;
        return result;
    }

    public static PostAggregateCalculationDef cumulative(String name, String kind, String measure, String format,
                                                        boolean defaultWindowFrame) {
        boolean sum = "cumulativeSum".equals(kind);
        var result = new PostAggregateCalculationDef(name, kind, measure, "grandTotal", sum ? "value" : format);
        result.defaultWindowFrame = defaultWindowFrame;
        if (sum && "percent".equals(format)) result.windowMultiplier = 100;
        return result;
    }

    public PostAggregateCalculationDef(String name, String kind, String measure, String scope, String format) {
        this.name = name;
        this.kind = kind;
        this.measure = measure;
        this.scope = scope;
        this.format = format;
    }

    public static PostAggregateCalculationDef calculatedRatio(String name, String measure, String format,
                                                              List<String> removedGroupKeys) {
        var result = new PostAggregateCalculationDef(name, "ratioToTotal", measure, "grandTotal", format);
        result.removedGroupKeys = List.copyOf(removedGroupKeys);
        return result;
    }
}
