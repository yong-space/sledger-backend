# CPF Allocation Limits Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** CON transactions on the CPF account are split into OA/SA/MA by a backend endpoint that honours a Basic Healthcare Sum (MA cap) and Full Retirement Sum (SA overflow cap) configured on the account.

**Architecture:** Two nullable `BigDecimal` limits on `CPFAccount`; a `CpfAllocationService` computes the split from the account's ratios, limits and the SA/MA balances of transactions strictly before the given date; `GET /api/account/{id}/cpf-allocation` exposes it. The web app's add/edit transaction dialog calls it for CON, and the account settings form edits the limits.

**Tech Stack:** Backend: Java 25, Spring Boot 4, Jackson 3 (`tools.jackson`), Spring Data MongoDB, JUnit 5 + MockMvc + Testcontainers. Frontend (`/Users/ys/code/sledger-web`): React 19, MUI, Playwright e2e with mocked API.

**Spec:** `docs/superpowers/specs/2026-12-09-cpf-allocation-limits-design.md`

## Global Constraints

- Limits: `basicHealthcareSum`, `fullRetirementSum` — `BigDecimal`, null means "no cap".
- Endpoint: `GET /api/account/{accountId}/cpf-allocation?amount={decimal}&date={ISO instant}` → `{ "ordinaryAmount", "specialAmount", "medisaveAmount" }`.
- Rounding: SA and MA shares are `amount × ratio` rounded to 2 dp with `RoundingMode.DOWN` (toward zero); OA = amount − SA − MA, so the three always sum exactly to `amount`.
- Balances: sum of `specialAmount` / `medisaveAmount` over the account's transactions with `date < date` (strict).
- New-account defaults in the web form: BHS `79000`, FRS `220400`.
- Non-CON codes keep today's behaviour: full amount to OA.
- Branches: `cpf-allocation-limits` in both repos (already created in backend; create in web).
- Backend tests need Podman: `DOCKER_HOST="unix://$(podman machine inspect --format '{{.ConnectionInfo.PodmanSocket.Path}}')" TESTCONTAINERS_RYUK_DISABLED=true ./gradlew test ...` (abbreviated below as `$TESTENV ./gradlew`).
- The global BigDecimal serializer writes round tens in scientific notation (`40` → `4E+1`), which breaks `jsonPath().value(40)`. Test values must not be multiples of ten.
- The `dev` Spring profile points at the **production** Mongo. Do not use it to verify anything that writes.
- Deploy order: backend before web (the web app calls the new endpoint).

## Review Focus

1. Opening an existing CON for edit must keep its stored split; only a user change to amount, code or date recalculates (Task 5 test `editing a contribution keeps its stored split`).
2. Typing quickly must not let an older allocation response overwrite a newer one (Task 5 test `a slow earlier allocation does not overwrite a newer one`).
3. Saving the CPF account from settings must not truncate ratios to 2 dp (Task 1 test `ratiosKeepFullPrecision`, PUT round-trip).
4. Leaving a limit blank saves null and means "no cap", not a 400 or a cap of 0 (Task 2 `limitsAreOptional`, Task 4 `blank limits are sent as null`).
5. MA balance already above the BHS (interest can push it over) gives MA 0, never a negative MA (Task 3 `medisaveAboveLimitAllocatesNothing`).

---

## Backend (`/Users/ys/code/sledger-backend`)

### Task 1: Serialize CPF ratios at full precision

`JacksonConfig` rounds every `BigDecimal` to 2 dp, so `0.5677` reaches the web app as `0.57` and an account edit writes `0.57` back.

**Files:**
- Create: `src/main/java/tech/sledger/config/FullPrecisionSerializer.java`
- Modify: `src/main/java/tech/sledger/model/account/CPFAccount.java`, `src/main/java/tech/sledger/model/dto/AccountDTO.java`
- Test: `src/test/java/tech/sledger/AccountTests.java`

**Interfaces:**
- Produces: `FullPrecisionSerializer extends tools.jackson.databind.ValueSerializer<BigDecimal>` (writes `value.stripTrailingZeros().toPlainString()` as a number); used via `@JsonSerialize(using = FullPrecisionSerializer.class)`. Task 2 does **not** use it for the limits (2 dp is fine for money).

- [ ] **Step 1: Write the failing test** — add to `AccountTests`, ordered after `addAccounts` (renumber later orders):

```java
@Test
@Order(3)
@WithUserDetails("basic-user@company.com")
public void ratiosKeepFullPrecision() throws Exception {
    Map<String, Object> cpf = newAccounts.get(3);
    mvc.perform(get("/api/account"))
        .andExpect(jsonPath("$.[?(@.id == " + cpf.get("id") + ")].ordinaryRatio").value(0.5677))
        .andExpect(jsonPath("$.[?(@.id == " + cpf.get("id") + ")].specialRatio").value(0.1891))
        .andExpect(jsonPath("$.[?(@.id == " + cpf.get("id") + ")].medisaveRatio").value(0.2432));
    mvc.perform(request(PUT, "/api/account/" + cpf.get("id"), cpf))
        .andExpect(jsonPath("$.ordinaryRatio").value(0.5677))
        .andExpect(jsonPath("$.medisaveRatio").value(0.2432));
}
```

(A filter expression returns an array; if `.value(0.5677)` doesn't match a one-element list, assert with `.value(List.of(0.5677))`.)

- [ ] **Step 2: Run** `$TESTENV ./gradlew test --tests "tech.sledger.AccountTests"` — expect FAIL (`0.57`).
- [ ] **Step 3: Implement** `FullPrecisionSerializer` in `config/`; annotate the three ratio fields in `CPFAccount` and `AccountDTO`. Register `FullPrecisionSerializer` in `AotHints` (native image instantiates it reflectively).
- [ ] **Step 4: Run** the same command — expect PASS.
- [ ] **Step 5: Commit** `git commit -m "Serialize CPF ratios at full precision"`

### Task 2: BHS and FRS limits on the CPF account

**Files:**
- Modify: `model/account/CPFAccount.java`, `model/account/NewAccount.java`, `model/dto/AccountDTO.java`, `endpoints/AccountEndpoints.java` (create `:67-75`, edit `:114-118`)
- Test: `src/test/java/tech/sledger/AccountTests.java`

**Interfaces:**
- Produces: `BigDecimal basicHealthcareSum`, `BigDecimal fullRetirementSum` with Lombok getters/setters/builder on `CPFAccount`; same names on `NewAccount` and `AccountDTO`. `AccountDTO` is filled from the account document by the existing aggregation, so it needs only the fields.

- [ ] **Step 1: Write the failing tests**
  - Add `"basicHealthcareSum", 1234.56, "fullRetirementSum", 5432.17` to the Retirement map in `setup()`. `Map.of` takes at most 10 pairs, so build this one with `new HashMap<>()` + `put`. In `addAccounts`, for the Retirement account assert `$.basicHealthcareSum` = `1234.56` and `$.fullRetirementSum` = `5432.17`.
  - New test `limitsAreOptional`: PUT the CPF account with both limits removed from the map → 200, and `$.basicHealthcareSum` / `$.fullRetirementSum` do not exist (`non_null` inclusion). Then PUT again with `1234.57` / `5432.18` and assert `GET /api/account` shows them for that id.
- [ ] **Step 2: Run** `$TESTENV ./gradlew test --tests "tech.sledger.AccountTests"` — expect FAIL.
- [ ] **Step 3: Implement** the fields and wire them into the `CPFAccount.builder()` in `addAccount` and the CPF branch of `updateAccount`.
- [ ] **Step 4: Run** — expect PASS.
- [ ] **Step 5: Commit** `git commit -m "Add Basic Healthcare Sum and Full Retirement Sum to CPF accounts"`

### Task 3: Allocation service and endpoint

**Files:**
- Create: `src/main/java/tech/sledger/model/dto/CpfAllocation.java`, `src/main/java/tech/sledger/service/CpfAllocationService.java`
- Modify: `repo/TransactionRepo.java`, `endpoints/AccountEndpoints.java`, `config/AotHints.java`
- Test: create `src/test/java/tech/sledger/CpfAllocationTests.java`

**Interfaces:**
- Consumes: Task 2's `CPFAccount` getters.
- Produces:
  - `public record CpfAllocation(BigDecimal ordinaryAmount, BigDecimal specialAmount, BigDecimal medisaveAmount)`
  - `CpfAllocationService.allocate(CPFAccount account, BigDecimal amount, Instant date): CpfAllocation`
  - `TransactionRepo.findAllByAccountIdAndDateBefore(long accountId, Instant date): <T extends Transaction> List<T>`
  - `AccountEndpoints.cpfAllocation(Authentication auth, @PathVariable long accountId, @RequestParam BigDecimal amount, @RequestParam Instant date): CpfAllocation`. Uses `userService.authorise(auth, accountId)`; if the account isn't a `CPFAccount`, throws `ResponseStatusException(BAD_REQUEST, "Not a CPF account")`.

Algorithm (from the spec; `down2(x)` = `x.setScale(2, RoundingMode.DOWN)`, null limit = no cap, null ratio = 0):

```
sa = down2(amount × specialRatio);  ma = down2(amount × medisaveRatio)
if amount > 0:
    maFinal  = min(ma, max(0, BHS − maBalance));   overflow = ma − maFinal
    saFinal  = sa + min(overflow, max(0, FRS − (saBalance + sa)))
else:
    maFinal = ma; saFinal = sa
oa = amount − saFinal − maFinal
```

Balances: sum `specialAmount` / `medisaveAmount` (null = 0) over `findAllByAccountIdAndDateBefore` results that are `CpfTransaction`.

- [ ] **Step 1: Write the failing tests.** `CpfAllocationTests extends BaseTest`, `@TestMethodOrder(OrderAnnotation)`, all as `basic-user@company.com`. In an `@Order(1)` setup, create an issuer and a CPF account through `accountService.add` with ratios `0.5677 / 0.1891 / 0.2432`, owner `userRepo.findFirstByUsername("basic-user@company.com")` (check `TransactionTests.setup` for the exact way it builds the owner and copy it). Seed history with `txRepo.saveAll` of `CpfTransaction`s with explicit ids ≥ `90001`, `accountId`, `date`, `amount`, `specialAmount`, `medisaveAmount`. Each test sets the account's limits with `accountService.edit` and clears the `authorise` cache (`cacheService.clearAuthCache(id)`) first. A helper `allocate(amount, date)` performs `GET /api/account/{id}/cpf-allocation?amount=..&date=..T00:00:00Z`. Expected values come from the real account history:

| Test | Limits (BHS / FRS) | History before 2026-06-11 (SA / MA) | amount | Expect OA / SA / MA |
|---|---|---|---|---|
| `noLimitsSplitsByRatio` | null / null | none | 2738 | 1554.37 / 517.75 / 665.88 |
| `medisaveOverflowGoesToSpecial` | 1000.13 / 99999.99 | 0 / 776.71 | 2738 | 1554.37 / 960.21 / 223.42 |
| `specialAtLimitOverflowGoesToOrdinary` | 1000.13 / 500.01 | 0 / 1000.13 | 2738 | 2220.25 / 517.75 / 0 |
| `partialSpecialRoom` | 1000.13 / 617.76 | 0 / 1000.13 | 2738 | 2120.24 / 617.76 / 0 |
| `medisaveAboveLimitAllocatesNothing` | 1000.13 / 500.01 | 0 / 1277.33 | 2738 | 2220.25 / 517.75 / 0 |
| `onlyEarlierTransactionsCount` | 1000.13 / 99999.99 | 0 / 776.71, plus a tx **on** 2026-06-11 with MA −254.67 and one on 2026-07-01 with MA −300.03 | 2738 | 1554.37 / 960.21 / 223.42 |
| `negativeAmountMirrorsRatios` | 1000.13 / 500.01 | 0 / 1000.13 | −2738 | −1554.37 / −517.75 / −665.88 |
| `rejectsNonCpfAccount` | — | — | 2738 on a Cash account | 400, `$.detail` = `Not a CPF account` |
| `rejectsOtherUsersAccount` | — | — | as `basic-user2@company.com` | 401 |

  Each scenario replaces the seeded history: `txRepo.deleteAll(txRepo.findAllByAccountId(id))` first. Clear the `tx` cache too (`cacheService.clearTxCache(id)`), since the history is written straight to the repo.

- [ ] **Step 2: Run** `$TESTENV ./gradlew test --tests "tech.sledger.CpfAllocationTests"` — expect FAIL (404 on the endpoint).
- [ ] **Step 3: Implement** the record, the repo method, the service (Spring `@Service`, `@RequiredArgsConstructor`, inject `TransactionRepo`) and the endpoint. Add `CpfAllocation.class` to the `AotHints` list.
- [ ] **Step 4: Run** — expect PASS. Then run the full suite `$TESTENV ./gradlew test` — expect PASS.
- [ ] **Step 5: Commit** `git commit -m "Add CPF allocation endpoint honouring BHS and FRS limits"`

---

## Frontend (`/Users/ys/code/sledger-web`)

Before Task 4: `git checkout -b cpf-allocation-limits` in `/Users/ys/code/sledger-web`. Tests: `npm test -- e2e/<file>`.

### Task 4: Limit fields in the account settings form

**Files:**
- Modify: `src/settings/accounts-form.jsx`, `src/core/types.ts` (account type: `basicHealthcareSum?: number; fullRetirementSum?: number;`)
- Test: `e2e/accounts.spec.ts`

**Interfaces:**
- Produces: the POST/PUT `/api/account` body for Retirement carries `basicHealthcareSum` and `fullRetirementSum` as numbers, or `null` when blank.

- [ ] **Step 1: Write the failing tests** in `e2e/accounts.spec.ts` (follow the file's existing pattern for opening the add dialog and choosing the Retirement type; capture the request with `page.waitForRequest(r => r.url().endsWith('/api/account') && r.method() === 'POST')` and read `postDataJSON()`):
  - `new CPF account defaults to the 2026 limits`: the fields labelled `Basic Healthcare Sum` and `Full Retirement Sum` show `79000` and `220400`; the submitted body has `basicHealthcareSum: 79000, fullRetirementSum: 220400`.
  - `blank limits are sent as null`: edit a CPF account fixture that has `basicHealthcareSum: 75500`, clear both fields, submit; the PUT body has `basicHealthcareSum: null, fullRetirementSum: null`.
- [ ] **Step 2: Run** `npm test -- e2e/accounts.spec.ts` — expect FAIL.
- [ ] **Step 3: Implement**: two numeric `TextField`s (`name="basicHealthcareSum"`, `name="fullRetirementSum"`, `numericProps` from `util/formatters`, `defaultValue` = account value when editing, else `79000` / `220400`). Add them to `cpfFields` after the slider. Hide them when `hasCpfAccount()`, like the slider. In `submit`, for Retirement, convert each from the form string: `''` → `null`, otherwise `parseFloat`.
- [ ] **Step 4: Run** — expect PASS.
- [ ] **Step 5: Commit** `git commit -m "Edit Basic Healthcare Sum and Full Retirement Sum on the CPF account"`

### Task 5: Dialog uses the allocation endpoint for CON

**Files:**
- Modify: `src/core/api.jsx` (next to `listTransactions`), `src/transactions/add-transaction-dialog.tsx:238-263`
- Test: `e2e/cpf-allocation.spec.ts` (new; copy the setup in `e2e/cpf-company.spec.ts`)

**Interfaces:**
- Consumes: Task 3's endpoint.
- Produces: `getCpfAllocation(accountId, amount, date, callback)` in `api()` → `GET account/${accountId}/cpf-allocation?amount=${amount}&date=${encodeURIComponent(date)}`.

- [ ] **Step 1: Write the failing tests** (`mockApi` matches on path only, so assert on query strings with `waitForRequest`; for the slow-response test, register a custom `page.route('**/cpf-allocation*', …)` **after** `mockApi` so it takes precedence):
  - `contribution amounts come from the allocation endpoint`: on `/tx/4` add, pick code `CON`, fill `Amount` with `2738`. One request has `amount=2738` and a `date` param. When it returns `{ordinaryAmount: 2220.25, specialAmount: 517.75, medisaveAmount: 0}`, the `Ordinary Amount` / `Special Amount` / `Medisave Amount` fields show `2220.25` / `517.75` / `0`.
  - `entering the amount before the code still allocates`: fill `Amount` 2738 first, then pick `CON`; same expectation.
  - `non-contribution codes put the full amount in ordinary`: code `HSE`, amount `2050` → OA `2050`, SA `0`, MA `0`, and no request to `cpf-allocation`.
  - `editing a contribution keeps its stored split`: double-click an existing CON row (fixture split 600/200/200); the fields show `600` / `200` / `200` and no `cpf-allocation` request is made within 1 s.
  - `a slow earlier allocation does not overwrite a newer one`: route answers `amount=27` after 1500 ms with `{1.11, 2.22, 23.67}` and `amount=2738` immediately with `{2220.25, 517.75, 0}`. Fill `27`, wait past the debounce, then fill `2738`; after 2 s the fields still show `2220.25` / `517.75` / `0`.
  - `the split is still editable`: after allocation, set `Medisave Amount` to `100`; `Amount` updates to the new sum (existing `updateAmount` behaviour).
- [ ] **Step 2: Run** `npm test -- e2e/cpf-allocation.spec.ts` — expect FAIL.
- [ ] **Step 3: Implement**
  - Add `getCpfAllocation` to `api.jsx`.
  - In the dialog, remove the ratio maths for CON from `updateCpfAmounts` (non-CON branch unchanged).
  - Add a `useEffect` on `[ code, amountValue, date ]` that, for a Retirement account with code `CON`, a valid date and a numeric amount, waits 300 ms and then calls `getCpfAllocation(selectedAccount.id, amount, date.toISOString(), …)`, setting `cpfAmounts` from the response. Gate it behind a `useRef` flag set by `handleAmountChange`, the code `onChange` and the date `onChange` / stepper, so opening an edit doesn't fire it. Drop stale responses with a request counter in a `useRef` (apply only if the counter still matches). Clear the timeout on cleanup.
- [ ] **Step 4: Run** `npm test -- e2e/cpf-allocation.spec.ts`, then `npm test` and `npm run build` — expect all PASS.
- [ ] **Step 5: Commit** `git commit -m "Allocate CPF contributions through the backend endpoint"`

### Task 6: End-to-end check (no writes to production)

- [ ] **Step 1:** Run the backend locally against a local Mongo (`podman run -d -p 27018:27017 mongo:8`, `MONGO_URI=mongodb://localhost:27018/sledger SLEDGER_SECRET_KEY=x SLEDGER_RESEND_KEY=x ./gradlew bootRun`). Register or seed a user and a CPF account with BHS `79000` / FRS `220400`, and seed SA `228601.03` / MA `79000` before `2026-07-13`. Then `GET /api/account/{id}/cpf-allocation?amount=2960&date=2026-07-13T00:00:00Z` returns `2400.27 / 559.73 / 0`, matching the production row of that date.
- [ ] **Step 2:** Run the web dev server against it and add a CON of `2960` in the dialog; confirm the same split appears.
- [ ] **Step 3:** Report results. The user sets BHS/FRS on the production CPF account after both deploys.
