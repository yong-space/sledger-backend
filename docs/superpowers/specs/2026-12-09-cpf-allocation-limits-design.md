# CPF allocation limits (BHS / FRS) — design

Approved 2026-12-09. Spans `sledger-backend` and `sledger-web`.

## Why

CON (contribution) transactions on the CPF account are split into OA/SA/MA by fixed ratios in the
frontend. Real CPF allocations stop following those ratios once Medisave reaches the Basic
Healthcare Sum (BHS): the MA share overflows to SA while SA is under the Full Retirement Sum (FRS),
and to OA after that. Today those rows have to be split by hand.

## Evidence (production CPF account, 550 transactions)

- Uncapped CON rows split exactly as: SA = floor(amount × SA ratio), MA = floor(amount × MA ratio)
  to the cent, OA = amount − SA − MA.
- When MA hits the BHS it takes only the remaining room; the rest overflows.
- Overflow went to SA (2021 – Jun 2025) until SA reached the FRS, then to OA (Jul 2025 onwards).
- The FRS check counts SA's own ratio share first: Jul 2025 SA was $317 under the FRS, its own
  $517.75 share took it over, and the overflow went entirely to OA.
- Replaying all 75 CON rows since 2021 with the yearly BHS/FRS: every regular contribution with
  known ratios matched to the cent. The only true exceptions were three voluntary top-ups entered
  as CON with manual splits.

## Goals

- Two configurable limits on the CPF account: `basicHealthcareSum` (MA cap) and
  `fullRetirementSum` (SA cap for overflow), alongside the existing ratios.
- A backend endpoint that computes the OA/SA/MA allocation for a CON amount on a date.
- The frontend add/edit dialog uses it for CON transactions.

## Non-goals

- Recalculating existing transactions when limits change (the user updates limits each January).
- Modelling age-55 account changes, voluntary top-up rules or a per-year history of limits.
- Changing non-CON behaviour (full amount to OA, as today).

## Approaches considered

1. **Backend endpoint + account fields (chosen by the user).** Balances as of the date are
   available server-side, and rounding is computed with `BigDecimal`.
2. Frontend-only calculation using the account's current sub-balances. Rejected: backdated entries
   would use today's balances, and JS float rounding would drift.
3. Single overflow target switch (OA or SA) instead of an FRS limit. Rejected: needs manual
   switching at exactly the wrong moment; the FRS reproduces history automatically.

## Design

### Backend

- `CPFAccount`, `NewAccount`, `AccountDTO`: add `BigDecimal basicHealthcareSum` and
  `BigDecimal fullRetirementSum`. Null = no cap. Wired through account create and edit.
- `GET /api/account/{id}/cpf-allocation?amount={decimal}&date={instant}` →
  `{ ordinaryAmount, specialAmount, medisaveAmount }`. Authorised like other account endpoints;
  400 if the account is not a CPF account.
- Balances: sum of `specialAmount` / `medisaveAmount` over the account's transactions with
  `date < date`.
- Algorithm (amount > 0):
  1. `sa = floor2(amount × specialRatio)`, `ma = floor2(amount × medisaveRatio)`
  2. `maRoom = max(0, BHS − maBalance)`; `maFinal = min(ma, maRoom)`; `overflow = ma − maFinal`
  3. `saRoom = max(0, FRS − (saBalance + sa))`; `saFinal = sa + min(overflow, saRoom)`
  4. `oaFinal = amount − saFinal − maFinal`
  Amount ≤ 0: same floor-and-remainder ratio split, no caps.
- Ratio precision fix: the global Jackson serializer rounds every `BigDecimal` to 2 dp, so ratios
  reach the frontend as 0.57/0.19/0.24 and an account edit writes the rounded values back. Ratio
  fields must serialize unrounded.

### Frontend (`sledger-web`)

- `add-transaction-dialog.tsx`: for a CON on a Retirement account, call the endpoint when amount or
  date changes and fill the three sub-amounts. They remain editable (voluntary top-ups).
- Account settings form: BHS and FRS number fields; new accounts default to the 2026 values
  ($79,000 / $220,400).

## Left to the builder

- Exact handling of same-day transactions in the "before date" balance (strict `<` is the default).
- Debounce/request handling in the dialog.
- Where the ratio-precision fix lives (field-level serializer vs. serializer change).
