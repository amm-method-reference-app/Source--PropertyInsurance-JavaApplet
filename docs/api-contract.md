# API and module contract (PropertyInsurance-JavaApplet)

This file is the single source for the wire protocol, the permission model, the module/action list and the
business rules that the server modules, the applet screens and the tests all follow. If code and this file
disagree, fix the code or change this file in the same edit.

## 1. Build rules (Java 6 profile)

* Source level 1.6 (`javac -source 1.6 -target 1.6`). No diamond `<>`, no try-with-resources, no `String` switch,
  no lambdas, no `java.nio.file`, no `Objects`, no multi-catch. `@Override` on interface methods is allowed in 1.6.
* Server code: package `com.pinsure.server` (modules in `com.pinsure.server.<area>`), compiled with `lib/servlet-api.jar` and
  `lib/derby-10.8.2.2.jar`. Applet code: package `com.pinsure.applet` (screens in `com.pinsure.applet.screens`), may use only
  the JRE plus `com.pinsure.common`. Shared code: `com.pinsure.common` (Json, Csv, Dates, Money, ApiProtocol, Base64Codec).
* Money is `java.math.BigDecimal` scale 2, `RoundingMode.HALF_UP`. Never `double` for money. All SQL uses `?` placeholders.
* Tests: JUnit 4.10, files under `tests/server` and `tests/applet`, class names end in `Test`.
* Do not edit files owned by another agent. Do not write credentials, tokens or secrets anywhere.

## 2. Wire protocol

* `POST /pinsure/api/<module>/<action>` with `Content-Type: application/json; charset=UTF-8`, body is one JSON object (may be `{}`).
* Session token in header `X-Session-Token` (obtained from `auth/login`). Optional `X-Correlation-Id` (server makes one if absent).
* Response is always HTTP JSON: success `{"ok":true,"data":<object>}`, failure `{"ok":false,"error":{"code":"E_...","message":"...","fields":{"name":"msg"}}}`.
  HTTP status: 200 ok, 400 `E_VALIDATION`, 401 `E_AUTH`/`E_EXPIRED`, 403 `E_DENIED`/`E_LOCKED`, 404 `E_NOT_FOUND`, 409 other business errors, 500 `E_INTERNAL`.
* Error codes are the constants in `ApiProtocol`. Messages are safe to show to the user (no SQL text, paths, stack traces).
* Rows are JSON objects whose keys are the lowerCamelCase column names (`POLICY_NO` becomes `policyNo`). BigDecimal values are JSON **strings**
  (`"1234.50"`), dates `"yyyy-MM-dd"`, timestamps `"yyyy-MM-dd HH:mm:ss"`, flags (SMALLINT 0/1) are numbers 0/1.
* List responses: `data = {"rows":[...],"count":n,"truncated":bool,"limit":n}`. `limit` request field is clamped to `search.maxRows` (default 200).
* Requests with unknown fields ignore them; missing/invalid fields produce `E_VALIDATION` with `fields` set.
* Updates that carry `rowVersion` use optimistic locking and answer `E_CONFLICT` when the row changed.

## 3. Framework classes (written, do not redefine)

`com.pinsure.server`: `Config`, `Clock`, `Db`, `Sql`, `Params`, `ApiException`, `User`, `Ctx`, `Env`, `Module`, `Audit`, `Numbers`,
`Sessions`, `Dispatcher`, `ModuleRegistry`, `Job`, `Ledger`. Test helper: `tests/server/com/pinsure/server/TestEnv.java`.

* A **module** implements `Module`: `name()`, `actions()` (map action name to required permission code; value `null` = any signed-in user),
  `handle(Ctx, String action, Params)`. The dispatcher checks the permission **before** `handle` runs, writes an audit row with outcome `DENIED`
  when it fails, runs `handle` in one database transaction (commit on success, rollback on any exception) and converts exceptions into the error envelope.
* `Ctx` carries the open `Connection`, the `User`, the correlation id, the `Env` (config, clock, db) and helpers: `now()`, `today()`,
  `setting(key, default)`, `settingDecimal(key, default)`, `settingInt(key, default)`, `audit(action, entityType, entityId, detail)`,
  `nextNumber(sequence)`, `failPoint(name)` (tests inject failures), `hasPermission(code)`, `requirePermission(code)`.
* Audit rows written with `ctx.audit(...)` live in the caller's transaction (they roll back with the business change). The dispatcher writes
  `DENIED`/`FAILURE` rows in a separate transaction so they survive rollback.
* Module registry lists modules by class name: `auth`, `lookup`, `customer`, `property`, `policy`, `uw`, `claim`, `subro`, `billing`, `comm`, `reins`,
  `doc`, `corr`, `task`, `notify`, `report`, `admin`, `dash`. Each module is one class `com.pinsure.server.<area>.<Name>Module` as listed in section 7.
* Jobs implement `Job` (`name()`, `description()`, `select(Ctx)` returning the items, `process(Ctx, Object item)` run once per item in its own transaction as user `batch`).
* Segregation of duties: whoever requests a reserve, payment or refund may not approve it (`E_DENIED`, message "approval requires a different user").
* Money operations first lock the parent row (`UPDATE <table> SET ROW_VERSION = ROW_VERSION + 1 WHERE <id> = ?`, or the equivalent for tables without ROW_VERSION use the parent policy/claim row), then read, then write.

## 4. Roles and permissions

Defined in `database/reference-data.sql` (the authoritative matrix). Roles: `ADMIN`, `AGENT`, `UNDERWRITER`, `ADJUSTER`, `CLAIMS_MGR`, `BILLING`, `AUDITOR`.
Permission codes: `CUSTOMER_VIEW CUSTOMER_EDIT POLICY_VIEW POLICY_QUOTE POLICY_BIND POLICY_ENDORSE POLICY_RENEW POLICY_CANCEL UW_VIEW UW_DECIDE UW_RATES
CLAIM_VIEW CLAIM_EDIT CLAIM_ASSIGN CLAIM_RESERVE CLAIM_PAY CLAIM_APPROVE CLAIM_FRAUD BILLING_VIEW BILLING_PAY BILLING_REFUND BILLING_APPROVE REINS_VIEW
REINS_EDIT DOC_VIEW DOC_EDIT TASK_USE REPORT_RUN ADMIN_USERS ADMIN_CONFIG AUDIT_VIEW JOB_VIEW JOB_RUN DASHBOARD`.
A role with an `_EDIT`/action permission also needs the matching `_VIEW`; the seed matrix already gives both.

## 5. Actions

Notation: `field*` is required. `->` is the `data` object of the response. "row" means a camelCase column map. Search actions accept `limit`.

### auth (public: login only)
| action | permission | request | response |
|---|---|---|---|
| login | public | `username*, password*` | `token, idleMinutes, user{username,displayName,roles[],permissions[],mustChangePassword}` |
| logout | any | | `{}` |
| me | any | | `user{...}, serverTime, idleMinutes` (touches the session) |
| changePassword | any (works when mustChangePassword) | `oldPassword*, newPassword*` | `{}`; policy: min length `security.passwordMinLength`, at least one letter and one digit, differs from old |

### lookup
| action | permission | request | response |
|---|---|---|---|
| list | any | `category*` | `rows[{lookupCode,label}]` (active only, sorted) |
| agents | any | | `rows[{agentId,agentCode,agentName,stateCode}]` active agents |
| plans | any | | `rows` of PAYMENT_PLAN active |
| coverages | any | | `rows` of RATE_COVERAGE |
| states | any | | `rows[{lookupCode,label}]` |

### customer / property
| action | permission | request | response |
|---|---|---|---|
| customer/search | CUSTOMER_VIEW | `lastName, firstName, customerNo, postalCode, email` (prefix, case-insensitive, at least one non-blank) | list of customer rows |
| customer/get | CUSTOMER_VIEW | `customerId*` | `customer, properties[], policies[]` (policy summary rows), `history[]` (audit rows for the customer, newest first, max 50) |
| customer/create | CUSTOMER_EDIT | `firstName* lastName* dateOfBirth* addressLine1* city* stateCode* postalCode* creditScore* email phone addressLine2 force` | `customer`; risk tier from credit score (>=750 PREFERRED, >=650 STANDARD, else SUBSTANDARD); same lastName+firstName+DOB+postal as an existing customer answers `E_DUPLICATE` (message names the customer no) unless `force=true`; age at least 18; credit 300..850; state in lookup STATE |
| customer/update | CUSTOMER_EDIT | `customerId* rowVersion*` plus any editable create field | `customer` (re-derives risk tier) |
| customer/deactivate | CUSTOMER_EDIT | `customerId* rowVersion*` | `customer`; refused with `E_STATE` while the customer has policies in QUOTE/REFERRED/BOUND/ACTIVE |
| property/list | CUSTOMER_VIEW | `customerId*` | rows |
| property/create | CUSTOMER_EDIT | `customerId* addressLine1* city* stateCode* postalCode* propertyType* yearBuilt* squareFeet* stories* constructionType* roofType* roofYear* protectionClass* protectiveDevices* territoryCode* replacementValue* priorClaims5yr` | `property` |
| property/update | CUSTOMER_EDIT | `propertyId*` plus fields | `property` (refused when an ACTIVE/BOUND policy exists on it and a rating field changes: `E_STATE`) |

### policy
| action | permission | request | response |
|---|---|---|---|
| search | POLICY_VIEW | `policyNo, customerName, status, agentId, expiringBefore` | rows with `policyNo,customerName,propertyAddress,status,policyType,effectiveDate,expirationDate,totalPremium,agentName` |
| get | POLICY_VIEW | `policyId*` | `policy` (with `customerName,customerNo,agentName,planName`), `property`, `coverages[]`, `history[]`, `endorsements[]`, `referrals[]`, `invoices[]`, `claims[]` (summary), `allowedActions[]` (names among `requote,bind,endorse,renew,cancel,reinstate`) |
| ratePreview | POLICY_QUOTE | quote fields below (no persistence) | `worksheet{lines[],base,tax,fee,total,factors{},referralReasons[],declineReasons[],moratorium}` |
| quote | POLICY_QUOTE | `customerId* propertyId* agentId* policyType*(HO3,HO5,HO6,DP3) termMonths*(6,12) effectiveDate* deductible*(500,1000,2500,5000) paymentPlanCode* coverages*[{coverageCode,limitAmt}]` | `policy` (status QUOTE, REFERRED or DECLINED), `worksheet` |
| requote | POLICY_QUOTE | `policyId* rowVersion*` plus any quote field (coverages replace the old set) | as quote; only from QUOTE/REFERRED |
| bind | POLICY_BIND | `policyId* rowVersion*` | `policy`; from QUOTE only; re-checks moratorium and rating; status BOUND (effective date after today) or ACTIVE; writes history, invoices (billing), new-business commission, ledger PREMIUM_BILLED, audit, all in one transaction; binding a renewal quote sets the prior policy's `RENEWAL_STATUS` to `RENEWED` (not its status) |
| endorse | POLICY_ENDORSE | `policyId* coverageCode* newLimit* effectiveDate* description` | `endorsement, policy`; only ACTIVE/BOUND; pro-rata premium change by days remaining; adds or adjusts one invoice; ledger entry |
| renew | POLICY_RENEW | `policyId*` | `policy` (new QUOTE with `priorPolicyId`, `renewalCount` +1, effective = prior expiration, same coverages re-rated); only ACTIVE or EXPIRED; one open renewal per policy |
| cancel | POLICY_CANCEL | `policyId* effectiveDate* reason*` | `policy, refund` (refund row or null); earned premium pro-rata by days; paid in excess of earned creates a PENDING refund request; unpaid invoices VOID; chargeback commission; only ACTIVE/BOUND |
| reinstate | POLICY_CANCEL | `policyId* reason*` | `policy`; only CANCELLED within `REINSTATE_WINDOW_DAYS` of the cancel date, expiration not passed, no ISSUED refund; voided invoices reopen, a PENDING refund is rejected |

Status transitions: QUOTE→{REFERRED,DECLINED,BOUND,ACTIVE}; REFERRED→{QUOTE (approved), DECLINED}; BOUND→{ACTIVE,CANCELLED}; ACTIVE→{CANCELLED,EXPIRED}; CANCELLED→{ACTIVE (reinstate)}; DECLINED and EXPIRED are terminal. Every change writes POLICY_HISTORY and an audit row.

### uw
| action | permission | request | response |
|---|---|---|---|
| referrals | UW_VIEW | `status` (default PENDING) | rows with `policyNo,customerName` |
| decide | UW_DECIDE | `referralId* decision*(APPROVED,DECLINED,CONDITIONAL) note*` | `referral, policy`; all pending referrals of the policy decided together; APPROVED/CONDITIONAL→policy QUOTE, DECLINED→policy DECLINED; CONDITIONAL needs a note |
| worksheet | UW_VIEW | `policyId*` | `worksheet` (rebuilt from `POLICY.RATING_DETAIL` JSON) |
| moratoriums | UW_VIEW | `activeOnly` | rows |
| moratoriumCreate | UW_RATES | `stateCode* reasonText* effectiveDate* endDate* territoryCode policyType` | `moratorium` |
| moratoriumLift | UW_RATES | `moratoriumId*` | `moratorium` (ACTIVE_FLAG 0) |
| rates | UW_VIEW | | `base[], coverages[], factors[]` |
| rateBaseSave | UW_RATES | `policyType* stateCode* constructionType* ratePer1000* minPremium*` | row; upsert |
| rateFactorSave | UW_RATES | `factorType* factorCode* factorValue*` (0.3 to 3.0) | row; upsert; existing quotes keep their stored premium |

### claim
| action | permission | request | response |
|---|---|---|---|
| search | CLAIM_VIEW | `claimNo, policyNo, status, assignedTo, lossType, fromDate, toDate` | rows with `claimNo,policyNo,customerName,status,lossType,lossDate,assignedTo,totalReserve,totalPaid` |
| get | CLAIM_VIEW | `claimId*` | `claim` (with `policyNo,customerName,policyType`), `coverageSummary{limit,deductible}`, `reserves[], payments[], activities[], history[], fraudScores[], subrogation[], recoveries[]`, `allowedTransitions[]`, `outstanding` (reserve − paid, never negative) |
| fnol | CLAIM_EDIT | `policyId* lossDate* lossType* lossDescription* lossEstimate* policeReportFlag` | `claim` (status FNOL, complexity SIMPLE/MODERATE/COMPLEX by estimate: <=25000, <=100000, above); policy must be ACTIVE and lossDate within its term and not in the future; reported date = today; fraud score runs at once; an open task "Assign claim" is created for the CLAIMS_MGR role pool (assignedTo = `cmgr1`-style: first active user with role CLAIMS_MGR) |
| assign | CLAIM_ASSIGN | `claimId* assignedTo* rowVersion*` | `claim`; assignee must be an ACTIVE user holding ADJUSTER or CLAIMS_MGR; FNOL becomes ASSIGNED; creates a notification for the assignee |
| activityAdd | CLAIM_EDIT | `claimId* activityType* description* dueDate` | `activity` |
| activityDone | CLAIM_EDIT | `activityId*` | `activity` |
| reserve | CLAIM_RESERVE | `claimId* amount* reason*` | `reserve, claim`; amount ≥ 0 and ≤ coverage limit×2 (sanity); at or below `RESERVE_APPROVAL_LIMIT` it is APPROVED at once and becomes `TOTAL_RESERVE`; above it stays PENDING; claim must be ASSIGNED/INVESTIGATING/ASSESSED/APPROVED/REOPENED/LITIGATION |
| reserveDecide | CLAIM_APPROVE | `reserveId* approve* note` | `reserve, claim` |
| payment | CLAIM_PAY | `claimId* payeeName* payeeType* paymentType* amount*` | `payment, claim`; amount > 0; claim status not FNOL/DENIED/CLOSED; `paid + pending + amount <= TOTAL_RESERVE` for INDEMNITY and cumulative indemnity ≤ the matching coverage limit (FIRE/WATER/WIND/HAIL/VANDALISM→DWELL, THEFT→PERSPROP, LIABILITY→LIAB, OTHER→DWELL); at or below `PAYMENT_APPROVAL_LIMIT` APPROVED at once (updates `TOTAL_PAID`, ledger CLAIM_PAYMENT, reinsurance loss cession); above stays PENDING; 1099 flag for VENDOR/ATTORNEY/CONTRACTOR payees at 600 or more |
| paymentDecide | CLAIM_APPROVE | `paymentId* approve* note` | `payment, claim` (approval re-checks the limits) |
| paymentVoid | CLAIM_APPROVE | `paymentId* reason*` | `payment, claim`; only APPROVED payments; reverses `TOTAL_PAID`, ledger CLAIM_VOID, reduces loss cession |
| status | CLAIM_EDIT | `claimId* toStatus* note* rowVersion*` | `claim`; transitions: FNOL→{ASSIGNED,DENIED,CLOSED}; ASSIGNED→{INVESTIGATING,DENIED,CLOSED}; INVESTIGATING→{ASSESSED,DENIED,CLOSED,LITIGATION}; ASSESSED→{APPROVED,DENIED,CLOSED}; APPROVED→{SETTLED,CLOSED}; DENIED→{REOPENED,CLOSED}; SETTLED→{CLOSED,REOPENED}; CLOSED→{REOPENED}; REOPENED→{INVESTIGATING,ASSIGNED}; LITIGATION→{SETTLED,CLOSED,DENIED}; SETTLED needs a reserve and at least one APPROVED payment; CLOSE refused while a PENDING payment/reserve exists; DENIED/CLOSED need a note |
| fraudScore | CLAIM_FRAUD | `claimId*` | `score{score,triggered[],siuReferred}` stores a CLAIM_FRAUD_SCORE row, updates `FRAUD_SCORE`, sets `SIU_FLAG` at or above `FRAUD_SIU_THRESHOLD` |
| fraudQueue | CLAIM_FRAUD | `onlySiu` | rows of claims ordered by score desc |
| fraudDisposition | CLAIM_FRAUD | `claimId* disposition*(CLEARED,CONFIRMED) note*` | `claim`; CLEARED resets `SIU_FLAG`; CONFIRMED keeps it and adds an INSPECTION activity |
| myQueue | CLAIM_VIEW | | rows of open claims assigned to the caller |

### subro
| action | permission | request | response |
|---|---|---|---|
| list | CLAIM_VIEW | `claimId` | rows |
| create | CLAIM_EDIT | `claimId* targetParty* demandAmt*` | `subro`; claim must have an APPROVED payment; demand ≤ total paid |
| status | CLAIM_EDIT | `subroId* status*(DEMAND_SENT,CLOSED)` | `subro` |
| recover | CLAIM_PAY | `subroId* amount* receivedDate* referenceNo` | `subro, claim`; recovered total never exceeds demand; updates `TOTAL_RECOVERED`; ledger RECOVERY; status RECOVERED when demand reached |

### billing / comm
| action | permission | request | response |
|---|---|---|---|
| billing/account | BILLING_VIEW | `policyId*` | `policy` (summary), `invoices[], payments[], refunds[], billed, paid, balance, nextDue` |
| billing/invoices | BILLING_VIEW | `status, overdueOnly, policyNo` | rows |
| billing/pay | BILLING_PAY | `policyId* amount* methodCode* paymentDate*` | `payment, allocations[], account`; applies to the oldest open invoice first; amount above the outstanding balance → `E_LIMIT`; invoice status OPEN/PARTIAL/PAID; ledger PAYMENT |
| billing/returnPayment | BILLING_PAY | `paymentId* reason*` | `payment, account`; reverses allocations, reopens invoices, adds `NSF_FEE` to the first reopened invoice, ledger PAYMENT_RETURN |
| billing/refundRequest | BILLING_REFUND | `policyId* amount* reason*` | `refund`; amount ≤ paid − refunded-or-pending; above `REFUND_APPROVAL_LIMIT` stays PENDING, else APPROVED |
| billing/refundDecide | BILLING_APPROVE | `refundId* approve* note` | `refund` |
| billing/refundIssue | BILLING_REFUND | `refundId*` | `refund`; only APPROVED; ledger REFUND |
| billing/refunds | BILLING_VIEW | `status` | rows |
| billing/planSave | BILLING_APPROVE | `planCode* planName* installments* downPaymentPct* lateFeeAmt* activeFlag` | row |
| comm/statement | BILLING_VIEW | `agentId* fromDate* toDate*` | `rows[], totalBasis, totalCommission` |
| comm/schedule | BILLING_VIEW | | rows |
| comm/scheduleSave | BILLING_APPROVE | `policyType* txnType* ratePct*` | row |

Invoice schedule at bind: plan `installments` N, down payment = total × downPaymentPct/100 (round 2) as installment 1 due on the effective date, the remainder split evenly over the other installments (the last absorbs rounding), due dates one `termMonths/N`-month step apart (installment 1 on the effective date). Late fee: an OPEN/PARTIAL invoice past due by more than `INVOICE_GRACE_DAYS` gets the plan's `lateFeeAmt` once.

### reins
| action | permission | request | response |
|---|---|---|---|
| treaties | REINS_VIEW | | rows |
| treatySave | REINS_EDIT | `treatyNo* treatyName* treatyType*(QUOTA_SHARE,SURPLUS,XOL) reinsurerName* effectiveDate* expirationDate* cessionPct* retentionAmt* treatyLimit* statusCode` | row (upsert by treatyNo) |
| cessions | REINS_VIEW | `treatyId, cessionType` | rows |
| cedePolicy | REINS_EDIT | `policyId*` | `cessions[]`; premium cession for each ACTIVE treaty covering the policy dates, once per treaty/policy |
| summary | REINS_VIEW | `treatyId*` | `treaty, premiumCeded, lossRecoverable, count` |

Cession rules (all amounts scale 2, HALF_UP): QUOTA_SHARE premium = base premium × cessionPct; SURPLUS premium = base premium × (min(treatyLimit, max(0, TIV − retentionAmt)) / TIV); XOL premium = base premium × cessionPct (flat). Loss cession on an approved payment: QUOTA_SHARE = payment × cessionPct; SURPLUS = payment × the policy's surplus ratio; XOL = `min(max(cumulativePaid − retentionAmt, 0), treatyLimit)`. LOSS cession rows are cumulative snapshots: every approved payment or void writes one LOSS row per treaty and claim, with `BASIS_AMT` = cumulative net paid and `CEDED_AMT` = the cumulative amount ceded after that change. The current ceded amount is the latest such row. Negative amounts are never stored, so a void writes a smaller snapshot.

### doc / corr / task / notify
| action | permission | request | response |
|---|---|---|---|
| doc/list | DOC_VIEW | `entityType* entityId*` | rows (no content) |
| doc/upload | DOC_EDIT | `entityType*(CUSTOMER,POLICY,CLAIM) entityId* docType* fileName* contentType* contentBase64* description` | `document`; extension must be in `files.allowedExtensions`; size ≤ `files.maxBytes`; stored under `files.dir` with a generated name, never the user name; file name has no path parts; SHA-1 recorded |
| doc/get | DOC_VIEW | `documentId*` | `document, contentBase64` (checks stored SHA-1) |
| corr/templates | DOC_VIEW | | rows |
| corr/preview | DOC_VIEW | `templateCode* entityType* entityId*` | `subject, body, recipient` merge fields `{{customerName}} {{policyNo}} {{claimNo}} {{today}} {{amountDue}} {{dueDate}}` |
| corr/generate | DOC_EDIT | same | `correspondence` row stored |
| corr/list | DOC_VIEW | `entityType* entityId*` | rows |
| task/list | TASK_USE | `scope`(MINE default, ALL needs ADMIN_USERS or CLAIM_ASSIGN), `status`, `kind` | rows |
| task/create | TASK_USE | `taskKind* title* assignedTo* dueDate* priority* description entityType entityId` | `task` |
| task/complete | TASK_USE | `taskId*` | `task` (only assignee, creator or ADMIN_USERS) |
| task/cancel | TASK_USE | `taskId*` | `task` |
| notify/list | any | `unreadOnly` | rows for the caller only |
| notify/read | any | `notificationId` or `all=true` | `{updated}` |

### report / dash / admin
| action | permission | request | response |
|---|---|---|---|
| report/catalog | REPORT_RUN | | `rows[{code,title,filters[]}]` |
| report/run | REPORT_RUN | `code*` plus filters | `title, generatedAt, filters{}, headers[], rows[][], rowCount, truncated`; empty result still returns headers and `rowCount=0` |
| report/csv | REPORT_RUN | same | `fileName, csv` (formula-injection-safe, see `Csv`) |
| dash/get | DASHBOARD | | `counts{customers,policiesActive,claimsOpen,pendingReferrals,pendingApprovals,openTasks,unreadNotifications,overdueInvoices}`, `system{serverTime,database,schedulerEnabled,version}`, `recentJobs[]` |
| admin/userList | ADMIN_USERS | | rows without hash/salt, with `roles` list |
| admin/userCreate | ADMIN_USERS | `username* displayName* roles*[] email` | `user, temporaryPassword` (shown once, never logged or audited); user must change password at first login |
| admin/userUpdate | ADMIN_USERS | `userId* displayName email roles[] statusCode` | `user`; the last active ADMIN cannot be disabled or lose the role |
| admin/userUnlock | ADMIN_USERS | `userId*` | `user` |
| admin/userResetPassword | ADMIN_USERS | `userId*` | `user, temporaryPassword` |
| admin/roles | ADMIN_USERS | | `roles[{roleCode,roleName,permissions[]}], permissions[]` |
| admin/rolePermissionSave | ADMIN_USERS | `roleCode* permissions*[]` | role; ADMIN keeps ADMIN_USERS |
| admin/configList | ADMIN_CONFIG | | rows |
| admin/configSave | ADMIN_CONFIG | `configKey* configValue*` | row; key must already exist; value validated by type (money, whole number, text) |
| admin/lookupSave | ADMIN_CONFIG | `category* lookupCode* label* sortOrder activeFlag` | row |
| admin/auditSearch | AUDIT_VIEW | `username, actionCode, entityType, entityId, outcome, fromDate, toDate` | rows (newest first) |
| admin/errorSearch | AUDIT_VIEW | `fromDate, toDate, source` | rows |
| admin/jobs | JOB_VIEW | | `jobs[{name,description,schedule,lastRun}]` |
| admin/jobHistory | JOB_VIEW | `jobName` | rows of JOB_RUN |
| admin/jobRun | JOB_RUN | `jobName*` | `run` (runs synchronously, returns the JOB_RUN row) |
| admin/sysInfo | ADMIN_CONFIG | | `javaVersion, serverInfo, startedAt, dbUrlHost` (no credentials) |

Reports (`report/catalog` codes): `POLICY_LIST` (status, fromDate, toDate, agentId), `POLICY_RENEWALS` (days), `CLAIMS_LIST` (status, fromDate, toDate, assignedTo),
`CLAIMS_AGING` (buckets 0-30, 31-60, 61-90, 90+ of open claims), `LOSS_RATIO` (by policy type: earned premium proxy = total premium of non-quote policies, incurred = paid + outstanding reserve),
`BILLING_AGING` (open invoices by days past due), `COMMISSION_BY_AGENT` (fromDate, toDate), `PRODUCTION_BY_AGENT`, `BORDEREAUX` (treatyId), `JOB_HISTORY` (jobName), `AUDIT_EXTRACT` (fromDate,toDate).

## 6. Jobs (class `com.pinsure.server.jobs.<Name>Job`)

| job name | schedule key | behaviour |
|---|---|---|
| RENEWAL | `job.RENEWAL.schedule` | ACTIVE policies expiring within `RENEWAL_LEAD_DAYS` with no open renewal: create the renewal quote (same as `policy/renew`), set `RENEWAL_STATUS` OFFERED, create a task for the agent's user if one exists, else for `uw1`-style first UNDERWRITER |
| EXPIRATION | `job.EXPIRATION.schedule` | ACTIVE policies past expiration become EXPIRED; renewal quotes still in QUOTE with `RENEWAL_STATUS` OFFERED whose effective date has passed get `RENEWAL_STATUS` LAPSED; BOUND policies whose effective date arrived become ACTIVE |
| FRAUD_SCORING | `job.FRAUD_SCORING.schedule` | open claims with no score in the last 7 days get scored; SIU-level scores create a task for CLAIMS_MGR |
| PAYMENT | `job.PAYMENT.schedule` | late fees once per overdue invoice; a task plus a generated NONPAY correspondence when overdue more than `NONPAY_NOTICE_DAYS`; ledger LATE_FEE |
| RESERVE_REVIEW | `job.RESERVE_REVIEW.schedule` | open claims in ASSIGNED/INVESTIGATING/ASSESSED with no approved reserve get a reserve equal to the loss estimate (within the approval limit, else a PENDING request); claims whose last reserve is older than `RESERVE_REVIEW_DAYS` get a diary task for the assignee |
| REINSURANCE | `job.REINSURANCE.schedule` | policies (ACTIVE/BOUND) without cession for a covering treaty get premium cession |

Schedule syntax: `daily HH:mm` or `weekly MON|TUE|WED|THU|FRI|SAT|SUN HH:mm` or `monthly D HH:mm`. Each run writes JOB_RUN (RUNNING→SUCCESS/PARTIAL/FAILED), per-item failures go to ERROR_LOG, no secrets in messages.
Re-running a job is idempotent (it selects only items still needing work).

## 7. Module ownership (one class each, all implement `Module`)

| agent | classes |
|---|---|
| A (security, admin, services) | `auth.AuthModule`, `auth.Passwords`, `lookup.LookupModule`, `admin.AdminModule`, `dash.DashModule`, `workflow.TaskModule`, `workflow.NotifyModule`, `docs.DocModule`, `docs.CorrModule`, `report.ReportModule`, `jobs.JobRunner`, `jobs.Scheduler`, `web.ApiServlet`, `web.AppListener`, `tools.DatabaseTool` (init/seedref/verify/reset), `tools.BatchMain` |
| B (policy side) | `customer.CustomerModule`, `customer.PropertyModule`, `policy.RatingEngine`, `policy.PolicyModule`, `policy.PolicyService`, `uw.UwModule`, `billing.BillingModule`, `billing.BillingService`, `billing.CommModule`, `jobs.RenewalJob`, `jobs.ExpirationJob`, `jobs.PaymentJob` |
| C (claims side) | `claim.ClaimModule`, `claim.ClaimService`, `claim.FraudEngine`, `claim.SubroModule`, `reins.ReinsModule`, `reins.ReinsService`, `jobs.FraudScoringJob`, `jobs.ReserveReviewJob`, `jobs.ReinsuranceJob` |
| D1/D2 (applet) | `com.pinsure.applet.*` and `com.pinsure.applet.screens.*`, see `docs/applet-guide.md` |

Cross-calls fixed in advance: `PolicyService.bind(Ctx, int policyId, int rowVersion)`, `PolicyService.createRenewalQuote(Ctx, int policyId)`, `BillingService.account(Ctx, int policyId)`,
`BillingService.generateInvoices(Ctx, int policyId)`, `BillingService.overdueInvoices(Ctx)` (B). `ReinsService.cedePolicyPremium(Ctx, int policyId)` and `ReinsService.cedeLoss(Ctx, int claimId)` (C).
`Ledger.post(...)` is in the framework. Notifications and tasks are created through `com.pinsure.server.Work.createTask(...)`/`Work.notifyUser(...)` (framework).
