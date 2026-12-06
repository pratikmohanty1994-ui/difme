# Mifos / Fineract reuse review: credit and collections (2026-12-05)

What the Mifos ecosystem already has for DIFME's lending (ADR-025): what we can use as is, configure, copy, or copy
and modify, and what we should keep as our own. Read against the code, not the READMEs.

**Looked at.** All 205 repositories of the openMF organisation (listed by name, licence, activity and description),
then the relevant ones read in depth: `apache/fineract` (develop, 2026-12-04) next to our vendored 1.16.1 copy
(`vendor/fineract`), `openMF/web-app`, `mifos-x-field-officer-app`, `mifos-x-credit-bureau-plugin`,
`mifos-reporting-plugin`, `mifos-workflow`, `mifos-x-reactive-loan-module`, `mcp-mifosx`, `collection-sheet-app`,
`scorecard-ai`, `mifos-x-ai-sentiment-analysis-module`, `mifos-x-group-banking`, `selfservice-plugin`,
`savings-plugin`, `mifos-x-open-banking`, `mifos-x`. Payment Hub EE is already vendored (`vendor/mifos-ph-ee`).

**Licences.** Fineract: Apache-2.0. openMF repositories: almost all MPL-2.0 (file-level copyleft: a copied file keeps
its MPL header, and changes to that file stay MPL and public; our own files stay ours). A few are MIT, Apache-2.0 or
unlicensed: anything without a licence (`collection-sheet-app`, `online-banking`, several `openbanking-*`) cannot be
copied.

## The main finding

**Most of what we need is already in our core banking.** We vendor all of Fineract 1.16.1, and its delinquency engine,
nightly close of business (COB), charge-off, re-ageing, provisioning, loan sale and loan-originator modules are
switched on by default in our deployment (`fineract.job.loan-cob-enabled`, `fineract.module.investor.enabled`,
`fineract.module.loan-origination.enabled` all default to true). DIFME does not use them: `PortfolioRun` reads each
loan's outstanding balance and days past due, then classifies, provisions and opens collection cases on its own.
Upstream develop since 1.16.1 only moves code into modules (account-transfer, fund, shares) and adds command
idempotency; nothing on credit or collections is missing from our copy.

**Nothing in Mifos does revolving credit.** web-app lists "Line of Credit" as a product type, disabled, with no
backend; Fineract has no revolving or credit-line account. Credit cards stay with our card-issuer (ADR-024).

## The rule: replace only where ours is a subset

DIFME code is replaced by a Mifos / Fineract feature only when everything ours does, the Mifos feature also does
(ours is a subset). Otherwise ours stays, and Mifos is used only to **add** what we do not have. Checked against
the code (saga-orchestrator `lending/`: `Irac`, `FineractBook`, `Collections`, `CollectionsQueue`, `CoLending`,
`PortfolioRun`):

| Our code | Fineract counterpart | Ours a subset? | Verdict |
|---|---|---|---|
| DPD: `FineractBook` takes Fineract's own `overdueSinceDate` and counts calendar days | `delinquentDays` / delinquency range | **No**: Fineract subtracts delinquency-pause days (`DelinquencyEffectivePauseHelperImpl`); RBI's count never stops, ours never does | **Keep** |
| `Irac` asset classes | Delinquency ranges | **No**: borrower-level NPA, sub-standard / doubtful 1-2-3 by time since NPA, identified loss | **Keep** |
| `Irac` provisioning + `FineractBook` journal | Provisioning criteria / entries | **No**: secured / unsecured rates, borrower level, time since NPA | **Keep** |
| `Collections`, `CollectionsQueue`, promise to pay | Collection sheets | **No**: Fineract has no case work | **Keep** |
| `CoLending` split | Investor module | **No**: whole-loan transfer only, no fractional split | **Keep** |
| (none) write-off, restructuring, penal charges, reports, loan events, originators / funds, working capital | Fineract features of those names | – | **Add** |

So nothing of ours is replaced; every Mifos item below is an addition. The table's earlier advice to read
Fineract's range and DPD in place of ours is withdrawn.

## Need by need

| DIFME need (ADR-025) | What Mifos / Fineract has | Fit | Recommendation |
|---|---|---|---|
| SMA / NPA buckets by days past due | Fineract delinquency ranges and buckets (`/v1/delinquency`), set per loan product; COB step `LOAN_DELINQUENCY_CLASSIFICATION` tags every loan nightly and keeps the history; installment-level delinquency; event `LoanDelinquencyRangeChangeBusinessEvent` | Good for SMA-0/1/2 and "NPA" by DPD | **Keep ours** (DPD from `overdueSinceDate`, `Irac`). **Add**, optionally, the same ranges (SMA-0 1–30, SMA-1 31–60, SMA-2 61–90, NPA 91+) on the product so Fineract's own screens, history and events show the bucket; never use pause actions on these loans, so the two agree. |
| Delinquency pause while a promise to pay is open | Delinquency actions PAUSE / RESUME / RESCHEDULE / RESET (`/v1/loans/{id}/delinquency-actions`) | **Do not use for IRAC** | RBI's DPD count may not stop for a promise to pay. Our `Collections` already pauses *contact*, not the count; keep that. |
| Provisioning | Provisioning categories (Standard, Sub-standard, Doubtful, Loss), criteria by DPD range per product with % and GL accounts, monthly provisioning entries posted to the GL (`/v1/provisioningcriteria`, `/v1/provisioningentries`) | Partial: DPD-based and per loan; no secured / unsecured rates, no borrower level, no time-since-NPA | **Keep ours** (`Irac` rates, `FineractBook` journal). Optional later: post through provisioning entries for Fineract's own reports, with our amounts. |
| Write-off of LOSS assets, recoveries | `chargeOff` / `undoChargeOff` with charge-off reasons mapped to expense GLs (code `ChargeOffReasons`), `writeoff`, `recoverypayment`; events `LoanChargeOffPostBusinessEvent`, `LoanUndoChargeOffBusinessEvent` | Good | **Add** (we post no write-offs today): when `Irac` marks a loan LOSS (or the policy's technical write-off), call `chargeOff` with a reason; recoveries as `recoverypayment`. |
| Restructuring | `reschedule` (`/v1/rescheduleloans`), `reAge`, `reAmortize` (with a preview), `interestPause` | Good mechanics | **Add** (we have none) for the restructuring itself; keep in our policy the RBI rule that a restructured standard loan is downgraded and must perform for the specified period before upgrade. |
| Overdue penal charges | COB step `APPLY_CHARGE_TO_OVERDUE_LOANS` with a penalty charge on the product | Good | **Add**: configure a flat or percentage penal *charge* (RBI 2023 penal-charges rules: charges, not penal interest; never capitalised) with a grace period. |
| Collections queue, promise to pay, call outcomes | Nothing: Fineract has no case management. Mifos collections are group-meeting collection sheets (`/v1/collectionsheet`, the field-officer app's `collectionsheet`, web-app `collections/`) for microfinance centres | No fit for case work; good for bulk repayment entry | **Keep ours** (`Collections`, the queue screen built 2026-12-05). Record call notes on the loan (`/v1/loans/{id}/notes`) so they sit with the account. **Modify-copy** web-app's *individual collection sheet* (one screen to enter many repayments for a collector's book) as a React screen later. |
| Co-lending (partner ledger, escrow settlement) | **Investor module** (`/v1/external-asset-owners`): whole-loan sale and buyback to an external owner at a price ratio, with owner-level journal entries and a COB transfer step. **Loan originators** (`/v1/loan-originators`): who originated a loan (type, channel), attached to the loan. **Funds** (`/v1/funds`): source-of-funds tag on each loan | Investor module = direct assignment / securitisation, **not** RBI co-lending's fractional split (80:20) | **Add** loan originators to record the co-lending partner on each loan and a fund per partner for its share. **Keep** `CoLending`'s split and post each repayment's partner share as a journal (partner payable / escrow GLs). Use the investor module only if DIFME sells whole loans (direct assignment under RBI's 2021 transfer of loan exposures directions). |
| Portfolio reports | Built-in Fineract reports run through `/v1/runreports/{name}`: Portfolio at Risk, Aging Detail, Aging Summary (weeks / months), Collection Report, Expected Payments By Date, Obligation Met Loans. `mifos-reporting-plugin` adds Pentaho versions | Good | **Add** the built-in SQL reports from the back-office through a read-only route. Skip the Pentaho plugin (a second report server for the same queries). |
| React to loan changes instead of one daily poll | Fineract external business events to Kafka (`fineract.events.external.producer.kafka.enabled`, Avro schemas in `fineract-avro-schemas`, including delinquency range changes, charge-offs, repayments). `mifos-x-reactive-loan-module` consumes them | Good | **Add**: configure the Kafka producer to our streaming tier and **copy the pattern** (not the code) of the reactive module: update a loan's case when its range changes or a repayment lands, so the queue isn't a day old. |
| Credit bureau | Fineract's credit-bureau integration covers ThitsaWorks (Myanmar) only; `mifos-x-credit-bureau-plugin` (MPL-2.0, Spring Boot) adds Círculo de Crédito (Mexico) and a registry of bureau keys | No Indian bureau (CIBIL, Experian, Equifax, CRIF publish no open API spec) | **Don't copy** now. If a bureau sandbox is granted, the plugin's shape (registration, fetch report, submit data) is a reference; bureau keys would go in the emulated TEE, not its encrypted database. |
| Merchant / working-capital credit | Working-capital loans (Fineract 1.16): products with breach and near-breach schedules, delinquency range schedule, discount fee amortisation | Good candidate | **Evaluate** for merchant financing (acquirer / merchant entities) before writing our own. |
| Origination workflow | `mifos-workflow`: Flowable BPMN for loan origination, disbursement, cancellation, client onboarding | We already run origination on our process stack (ADR-025, Temporal + DMN) | **Don't copy**. |
| Agents using the core | `mcp-mifosx`: MCP servers over Fineract (Go, Java/Quarkus, Python, Rust; 38–102 tools) | Useful for back-office assistants | **Later**: the Quarkus variant could give an ops assistant read tools over Fineract; it would run with a read-only Fineract role. |
| Back-office screens | `openMF/web-app` (Angular): delinquency bucket / range admin, delinquency actions, charge-off, re-age with preview, external-asset transfer, loan originators, collection sheets | UI patterns, not code (we are React) | **Modify-copy** the flows and validations into our back-office when each feature above is wired (Angular → React is a rewrite; MPL applies only to copied files). |
| Field collections | `mifos-x-field-officer-app` (Kotlin Multiplatform): offline sync, collection sheets, role-based features from Fineract's permission catalogue | Good, but microfinance-centre oriented | **Later**, if DIFME runs field agents. |
| Not relevant | `mifos-x-group-banking` (VSLA / ROSCA groups), `scorecard-ai` and the sentiment / dynamic-pricing module (notebook-level ML), `mifos-pay`, open-banking apps (HSBC UK sandbox) | – | Skip. |

## Suggested order

1. (Optional) Delinquency ranges on the loan product for Fineract's own screens and events; our DPD and `Irac`
   stay the source for classification and provisioning.
2. Charge-off with reasons for LOSS assets, and recoveries, through Fineract (built 2026-12-06).
3. Co-lending: fund per partner on each loan and partner-share journals from `CoLending` (built 2026-12-05,
   `CoLendingRun`); loan originators to follow if the partner's sourcing channel needs recording.
4. Fineract external events to Kafka, so the collections queue follows repayments and range changes during the day
   (built 2026-12-06).
5. Built-in portfolio reports (PAR, aging, collection) in the back-office (built 2026-12-06: PAR, ageing summary and
   detail, expected payments; our collections queue is the collection report).
6. Penal charge on the product; restructuring through reschedule / re-age with our downgrade rule (built 2026-12-06:
   reschedule; re-age not used).
7. Evaluate working-capital loans for merchant credit.
