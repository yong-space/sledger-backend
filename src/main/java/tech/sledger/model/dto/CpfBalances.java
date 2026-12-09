package tech.sledger.model.dto;

import java.math.BigDecimal;

public record CpfBalances(BigDecimal specialBalance, BigDecimal medisaveBalance) {
    public static final CpfBalances EMPTY = new CpfBalances(BigDecimal.ZERO, BigDecimal.ZERO);
}
