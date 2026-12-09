package tech.sledger.model.dto;

import java.math.BigDecimal;

public record CpfAllocation(BigDecimal ordinaryAmount, BigDecimal specialAmount, BigDecimal medisaveAmount) {}
