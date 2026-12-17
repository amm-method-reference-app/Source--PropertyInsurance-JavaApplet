# Applet guide (applet client, D)

Scope: the desktop client, which is a Java 6 applet (`com.pinsure.applet`, screens in `com.pinsure.applet.screens`).
The applet talks only to the HTTP/JSON API in `docs/api-contract.md`. It never opens a database connection.

## Runtime profile

* Source level 1.6 (`javac -source 1.6 -target 1.6`): no diamond `<>`, no lambdas, no try-with-resources, no
  `String` switch, no multi-catch, no `java.nio.file`, no `java.util.Base64`.
* Allowed imports: the JRE (`java.applet`, `java.awt`, `javax.swing`, `java.net`, `java.io`, `java.util`,
  `java.math`, `java.text`) and `com.pinsure.common.*`. Never import `com.pinsure.server.*`.
* Entry point: `com.pinsure.applet.PinsureApplet extends java.applet.Applet`.
* Packaged as `webapp/applet/pinsure-applet.jar` (built by Ant). The page `webapp/applet/PinsureApplet.html` uses
  `<applet code="com.pinsure.applet.PinsureApplet" archive="pinsure-applet.jar" width="1024" height="720">`.
* Acceptance runs with `appletviewer` from JDK 6 (`appletviewer http://127.0.0.1:8080/pinsure/applet/PinsureApplet.html`).
  A browser plug-in run is the historical profile only and is **not run** unless someone records it.

## Connection rules

* API base URL: the applet's own origin, `getCodeBase()` (scheme, host, port) plus `/pinsure/api`. An unsigned applet
  may only connect back to its origin, so the server must serve the applet from the same host and port.
  The applet never takes a host from user input.
* Transport: `HttpURLConnection`, method POST, `Content-Type: application/json; charset=UTF-8`, body built with
  `com.pinsure.common.Json.stringify`. Send `X-Session-Token` once signed in and a fresh `X-Correlation-Id` per request.
* Timeouts: 15 seconds connect and read.
* Threads: never run network calls on the Event Dispatch Thread. Use `javax.swing.SwingWorker` (available in Java 6)
  and update Swing components only on the EDT.
* Duplicate submission: disable the submit control while its request is in flight, and re-enable it on the EDT when
  the response arrives (success or error).
* The session token lives in memory only. It is never written to disk, never logged, never shown.
* `E_AUTH` or `E_EXPIRED` (HTTP 401): drop the token and return to the login screen with the server message.
  `E_LOCKED` and `E_DENIED` (403): show the message; do not retry.
* `E_INTERNAL` (500): show the message, which already contains the reference id. Never show stack traces.

## Classes

| Class | Purpose |
|---|---|
| `com.pinsure.applet.PinsureApplet` | applet lifecycle, card layout, navigation menu, status bar (signed-in user, idle time, server reachability) |
| `com.pinsure.applet.ApiClient` | one method `call(String module, String action, Map body)` that returns the parsed `data` map or throws `ApiFailure` with `code`, `message`, `fields` |
| `com.pinsure.applet.ApiFailure` | RuntimeException carrying the error envelope (`code`, `message`, `fields`, `httpStatus`) |
| `com.pinsure.applet.Session` | token, user map (`username, displayName, roles, permissions, mustChangePassword`), idle minutes |
| `com.pinsure.applet.Screen` | abstract base for a screen: `title()`, `onShow()`, `permission()` (menu visibility only) |
| `com.pinsure.applet.Ui` | factories: tables (`JTable` over a `List<Map>`), labelled fields, money/date fields, busy buttons, message dialogs |
| `com.pinsure.applet.screens.*` | one class per area (listed below) |

Menu visibility uses the permissions returned at login. The server still enforces every permission; hiding a menu
item is only a convenience.

## Screens and the actions they call

Every control calls the real API action named here. A control whose action is missing from the contract is not
built. No screen fabricates a result locally.

| Screen | Actions |
|---|---|
| `LoginScreen`, `ChangePasswordScreen` | auth/login, auth/logout, auth/me, auth/changePassword |
| `HomeScreen` | dash/get, notify/list |
| `CustomerScreen` | customer/search, customer/get, customer/create, customer/update, customer/deactivate, property/list, property/create, property/update |
| `PolicyScreen` | policy/search, policy/get, policy/ratePreview, policy/quote, policy/requote, policy/bind, policy/endorse, policy/renew, policy/cancel, policy/reinstate |
| `UnderwritingScreen` | uw/referrals, uw/decide, uw/worksheet, uw/moratoriums, uw/moratoriumCreate, uw/moratoriumLift, uw/rates, uw/rateBaseSave, uw/rateFactorSave |
| `ClaimScreen` | claim/search, claim/get, claim/fnol, claim/assign, claim/activityAdd, claim/activityDone, claim/reserve, claim/reserveDecide, claim/payment, claim/paymentDecide, claim/paymentVoid, claim/status, claim/myQueue, claim/fraudQueue, claim/fraudScore, claim/fraudDisposition |
| `SubrogationPanel` (inside claim detail) | subro/list, subro/create, subro/status, subro/recover |
| `BillingScreen` | billing/account, billing/invoices, billing/pay, billing/returnPayment, billing/refundRequest, billing/refundDecide, billing/refundIssue, billing/refunds, billing/planSave |
| `CommissionScreen` | comm/statement, comm/schedule, comm/scheduleSave |
| `ReinsuranceScreen` | reins/treaties, reins/treatySave, reins/cessions, reins/cedePolicy, reins/summary |
| `DocumentScreen` | doc/list, doc/upload (file chooser, base64), doc/get (save with a chooser), corr/templates, corr/preview, corr/generate, corr/list |
| `TaskScreen` | task/list, task/create, task/complete, task/cancel, notify/list, notify/read |
| `ReportScreen` | report/catalog, report/run, report/csv (save with a chooser) |
| `AdminScreen` | admin/userList, admin/userCreate, admin/userUpdate, admin/userUnlock, admin/userResetPassword, admin/roles, admin/rolePermissionSave, admin/configList, admin/configSave, admin/lookupSave, admin/auditSearch, admin/errorSearch, admin/jobs, admin/jobHistory, admin/jobRun, admin/sysInfo |
| Lookups (combo boxes) | lookup/list, lookup/agents, lookup/plans, lookup/coverages, lookup/states |

Actions the server shows as "temporary password" (admin/userCreate, admin/userResetPassword) display it once in a
dialog and never log or store it.

## Forms and validation

* Client-side checks are a convenience. The server answers `E_VALIDATION` with `fields`, and the form highlights each
  named field and shows the server text next to it.
* Money: input is parsed with `com.pinsure.common.Money.parse`, shown with `Money.format`, and sent as a JSON string.
  `double` is never used for money.
* Dates: `yyyy-MM-dd` through `com.pinsure.common.Dates`.
* Lists: `rows` with `count` and `truncated`. When `truncated` is true the screen says so and offers a narrower search.

## Layout and keyboard

* Designed for 1024 x 768. Minimum applet size 1024 x 700 in the page.
* Enter activates the default button of each form. Tab order follows the visual order. Each menu item has a mnemonic.
* Empty states are explicit: "No customers match these criteria." rather than a blank table.

## Testing

* Unit tests in `tests/applet/com/pinsure/applet/`: ApiClient parsing of success and error envelopes from canned JSON
  text (no network), Session permission checks, and table model conversion.
* Integration/acceptance: a manual script in `docs/applet-acceptance.md` run in `appletviewer` against a running
  server and seeded demo database. Each result is recorded as **Verified by execution** or **Not run**.
