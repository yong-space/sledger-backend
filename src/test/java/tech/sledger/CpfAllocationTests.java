package tech.sledger;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.test.context.support.WithUserDetails;
import org.springframework.test.web.servlet.ResultActions;
import tech.sledger.model.account.AccountIssuer;
import tech.sledger.model.account.AccountType;
import tech.sledger.model.account.CPFAccount;
import tech.sledger.model.account.CashAccount;
import tech.sledger.model.tx.CpfTransaction;
import tech.sledger.model.user.User;
import tech.sledger.service.CacheService;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
public class CpfAllocationTests extends BaseTest {
    private static final String ALLOCATION_DATE = "2026-06-11";
    private static long cpfAccountId;
    private static long cashAccountId;
    private static long issuerId;
    private static long nextTxId = 90001;

    @Autowired
    private CacheService cacheService;

    @Test
    @Order(1)
    public void setup() {
        AccountIssuer issuer = new AccountIssuer();
        issuer.setName("cpf-allocation-issuer");
        issuer = accountIssuerService.add(issuer);
        issuerId = issuer.getId();
        User user = userService.get("basic-user@company.com");

        cpfAccountId = accountService.add(CPFAccount.builder()
            .issuer(issuer)
            .name("CPF")
            .owner(user)
            .type(AccountType.Retirement)
            .ordinaryRatio(new BigDecimal("0.5677"))
            .specialRatio(new BigDecimal("0.1891"))
            .medisaveRatio(new BigDecimal("0.2432"))
            .build()).getId();

        cashAccountId = accountService.add(CashAccount.builder()
            .issuer(issuer)
            .name("Cash for CPF allocation")
            .owner(user)
            .type(AccountType.Cash)
            .multiCurrency(false)
            .build()).getId();
    }

    @AfterAll
    public void cleanup() {
        txRepo.deleteAll(txRepo.findAllByAccountId(cpfAccountId));
        accountRepo.deleteAllById(List.of(cpfAccountId, cashAccountId));
        accountIssuerRepo.deleteById(issuerId);
    }

    @Test
    @Order(2)
    @WithUserDetails("basic-user@company.com")
    public void noLimitsSplitsByRatio() throws Exception {
        scenario(null, null);
        expect(allocate("2738"), "1554.37", "517.75", "665.88");
    }

    @Test
    @Order(3)
    @WithUserDetails("basic-user@company.com")
    public void medisaveOverflowGoesToSpecial() throws Exception {
        scenario("1000.13", "99999.99", history("2026-05-13", "0", "776.71"));
        expect(allocate("2738"), "1554.37", "960.21", "223.42");
    }

    @Test
    @Order(4)
    @WithUserDetails("basic-user@company.com")
    public void specialAtLimitOverflowGoesToOrdinary() throws Exception {
        scenario("1000.13", "500.01", history("2026-05-13", "0", "1000.13"));
        expect(allocate("2738"), "2220.25", "517.75", "0");
    }

    @Test
    @Order(5)
    @WithUserDetails("basic-user@company.com")
    public void partialSpecialRoom() throws Exception {
        scenario("1000.13", "617.76", history("2026-05-13", "0", "1000.13"));
        expect(allocate("2738"), "2120.24", "617.76", "0");
    }

    @Test
    @Order(6)
    @WithUserDetails("basic-user@company.com")
    public void medisaveAboveLimitAllocatesNothing() throws Exception {
        scenario("1000.13", "500.01", history("2026-05-13", "0", "1277.33"));
        expect(allocate("2738"), "2220.25", "517.75", "0");
    }

    @Test
    @Order(7)
    @WithUserDetails("basic-user@company.com")
    public void onlyEarlierTransactionsCount() throws Exception {
        scenario("1000.13", "99999.99",
            history("2026-05-13", "0", "776.71"),
            history(ALLOCATION_DATE, "0", "-254.67"),
            history("2026-07-01", "0", "-300.03"));
        expect(allocate("2738"), "1554.37", "960.21", "223.42");
    }

    @Test
    @Order(8)
    @WithUserDetails("basic-user@company.com")
    public void negativeAmountMirrorsRatios() throws Exception {
        scenario("1000.13", "500.01", history("2026-05-13", "0", "1000.13"));
        expect(allocate("-2738"), "-1554.37", "-517.75", "-665.88");
    }

    @Test
    @Order(9)
    @WithUserDetails("basic-user@company.com")
    public void noRetirementSumSendsAllOverflowToSpecial() throws Exception {
        scenario("1000.13", null, history("2026-05-13", "0", "1000.13"));
        expect(allocate("2738"), "1554.37", "1183.63", "0");
    }

    @Test
    @Order(10)
    @WithUserDetails("basic-user@company.com")
    public void editedContributionIgnoresItsOwnBalance() throws Exception {
        CpfTransaction edited = history("2026-05-20", "0", "223.42");
        scenario("1000.13", "99999.99", history("2026-05-13", "0", "776.71"), edited);
        expect(mvc.perform(get("/api/account/" + cpfAccountId + "/cpf-allocation")
                .param("amount", "2738")
                .param("date", ALLOCATION_DATE + "T00:00:00Z")
                .param("excludeId", String.valueOf(edited.getId()))),
            "1554.37", "960.21", "223.42");
    }

    @Test
    @Order(11)
    @WithUserDetails("basic-user@company.com")
    public void rejectsNonCpfAccount() throws Exception {
        mvc.perform(get("/api/account/" + cashAccountId + "/cpf-allocation")
                .param("amount", "2738").param("date", ALLOCATION_DATE + "T00:00:00Z"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.detail").value("Not a CPF account"));
    }

    @Test
    @Order(12)
    @WithUserDetails("basic-user2@company.com")
    public void rejectsOtherUsersAccount() throws Exception {
        allocate("2738").andExpect(status().isUnauthorized());
    }

    private CpfTransaction history(String date, String special, String medisave) {
        BigDecimal sa = new BigDecimal(special);
        BigDecimal ma = new BigDecimal(medisave);
        return CpfTransaction.builder()
            .id(nextTxId++)
            .accountId(cpfAccountId)
            .date(date(date))
            .code("CON")
            .amount(sa.add(ma))
            .ordinaryAmount(BigDecimal.ZERO)
            .specialAmount(sa)
            .medisaveAmount(ma)
            .build();
    }

    private void scenario(String basicHealthcareSum, String fullRetirementSum, CpfTransaction... history) {
        CPFAccount account = (CPFAccount) accountService.get(cpfAccountId);
        account.setBasicHealthcareSum(basicHealthcareSum == null ? null : new BigDecimal(basicHealthcareSum));
        account.setFullRetirementSum(fullRetirementSum == null ? null : new BigDecimal(fullRetirementSum));
        accountService.edit(account);
        cacheService.clearAuthCache(cpfAccountId);

        txRepo.deleteAll(txRepo.findAllByAccountId(cpfAccountId));
        txRepo.saveAll(new ArrayList<>(List.of(history)));
        cacheService.clearTxCache(cpfAccountId);
    }

    private ResultActions allocate(String amount) throws Exception {
        return mvc.perform(get("/api/account/" + cpfAccountId + "/cpf-allocation")
            .param("amount", amount)
            .param("date", ALLOCATION_DATE + "T00:00:00Z"));
    }

    private void expect(ResultActions result, String ordinary, String special, String medisave) throws Exception {
        result.andExpect(status().isOk())
            .andExpect(jsonPath("$.ordinaryAmount").value(Double.parseDouble(ordinary)))
            .andExpect(jsonPath("$.specialAmount").value(Double.parseDouble(special)))
            .andExpect(jsonPath("$.medisaveAmount").value(Double.parseDouble(medisave)));
    }
}
