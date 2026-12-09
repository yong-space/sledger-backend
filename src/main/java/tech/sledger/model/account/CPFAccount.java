package tech.sledger.model.account;

import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;
import org.springframework.data.mongodb.core.mapping.Document;
import tech.sledger.config.FullPrecisionSerializer;
import tools.jackson.databind.annotation.JsonSerialize;
import java.math.BigDecimal;

@EqualsAndHashCode(callSuper = true)
@Data
@SuperBuilder
@NoArgsConstructor
@Document("account")
public class CPFAccount extends Account {
    @JsonSerialize(using = FullPrecisionSerializer.class)
    private BigDecimal ordinaryRatio;
    @JsonSerialize(using = FullPrecisionSerializer.class)
    private BigDecimal specialRatio;
    @JsonSerialize(using = FullPrecisionSerializer.class)
    private BigDecimal medisaveRatio;
    private BigDecimal basicHealthcareSum;
    private BigDecimal fullRetirementSum;
}
