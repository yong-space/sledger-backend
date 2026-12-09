package tech.sledger.service;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import tech.sledger.model.account.CPFAccount;
import tech.sledger.model.dto.CpfAllocation;
import tech.sledger.model.dto.CpfBalances;
import tech.sledger.repo.TransactionRepo;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;

/**
 * Splits a CPF contribution into OA/SA/MA the way CPF does: SA and MA take their ratio share
 * (truncated to the cent) and OA takes the remainder. MA is capped at the Basic Healthcare Sum;
 * its overflow goes to SA up to the Full Retirement Sum, then to OA.
 */
@Service
@RequiredArgsConstructor
public class CpfAllocationService {
    private final TransactionRepo txRepo;

    /**
     * @param excludeId a transaction to leave out of the balances, e.g. the one being edited
     */
    public CpfAllocation allocate(CPFAccount account, BigDecimal amount, Instant date, Long excludeId) {
        BigDecimal special = share(amount, account.getSpecialRatio());
        BigDecimal medisave = share(amount, account.getMedisaveRatio());

        if (amount.signum() > 0) {
            CpfBalances balances = txRepo.getCpfBalances(account.getId(), date, excludeId);
            BigDecimal specialBalance = orZero(balances.specialBalance());
            BigDecimal medisaveBalance = orZero(balances.medisaveBalance());

            BigDecimal cappedMedisave = medisave.min(room(account.getBasicHealthcareSum(), medisaveBalance, medisave));
            BigDecimal overflow = medisave.subtract(cappedMedisave);
            BigDecimal specialRoom = room(account.getFullRetirementSum(), specialBalance.add(special), overflow);
            special = special.add(overflow.min(specialRoom));
            medisave = cappedMedisave;
        }

        return new CpfAllocation(amount.subtract(special).subtract(medisave), special, medisave);
    }

    private static BigDecimal share(BigDecimal amount, BigDecimal ratio) {
        return ratio == null ? BigDecimal.ZERO : amount.multiply(ratio).setScale(2, RoundingMode.DOWN);
    }

    // Room left under a limit; with no limit, room enough for whatever is being placed
    private static BigDecimal room(BigDecimal limit, BigDecimal balance, BigDecimal placing) {
        return limit == null ? placing : limit.subtract(balance).max(BigDecimal.ZERO);
    }

    private static BigDecimal orZero(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }
}
