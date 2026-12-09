package tech.sledger.model.dto;

import lombok.Data;
import tech.sledger.model.account.AccountType;
import tech.sledger.config.FullPrecisionSerializer;
import tools.jackson.databind.annotation.JsonSerialize;
import java.math.BigDecimal;

@Data
public class AccountDTO {
    private long id;
    private long issuerId;
    private AccountType type;
    private int sortOrder;
    private String name;
    private boolean visible;
    private BigDecimal balance;
    private long transactions;
    private boolean multiCurrency;
    private Integer billingCycle;
    private Integer billingMonthOffset;
    @JsonSerialize(using = FullPrecisionSerializer.class)
    private BigDecimal ordinaryRatio;
    @JsonSerialize(using = FullPrecisionSerializer.class)
    private BigDecimal specialRatio;
    @JsonSerialize(using = FullPrecisionSerializer.class)
    private BigDecimal medisaveRatio;
    private BigDecimal basicHealthcareSum;
    private BigDecimal fullRetirementSum;
    private BigDecimal ordinaryBalance;
    private BigDecimal specialBalance;
    private BigDecimal medisaveBalance;
}
