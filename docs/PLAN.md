# Plan and handover: PropertyInsurance-JavaApplet

Written 2026-12-16 so another coding assistant can pick up the work. The state described here was checked on disk the
same day. Nothing in this file is a test result unless it says "Verified by execution".

## 0. Status table (update this when a step finishes)

| Step | Work | Status | Recorded check and result |
| --- | --- | --- | --- |
| 0 | Research, stack choice, schema, 18 server modules, 6 jobs, applet sources, 853 server tests | Done (server) | Full server JUnit run: 38 classes, 853 tests, all rc=0 (embedded Derby only) |
| 1 | Small server fixes and real-job test | Done 2026-12-16 | JDK 6 compile of `src/common`+`src/server` and `tests/server`: exit 0 (14 "bad path element" warnings). In separate JVMs with `-XX:MaxPermSize=256m`: `RealJobsTest` (new) OK 4 tests; `AdminModuleTest` OK 58; `BatchMainTest` OK 17; `SchedulerTest` OK 14; `JobRunnerTest` OK 17; `AppListenerTest` OK 21. The other 32 classes were **not re-run** after these edits. |
| 2 | `DemoSeeder` and `DemoSeederTest` | **Done 2026-12-17** | 3 tests pass; measured 100 customers, 150 policies, 10 users and at least 500 related records |
| 3 | Applet compile, tests, response-key check | **Done 2026-12-17** | Applet jar builds; 7 classes / 74 tests pass |
| 4 | `build.xml` fix, `ant` targets, `.cmd` scripts | **Partially done** | `perTest`, `MaxPermSize`, WAR and LOC work; `check-env` fixed and verified |
| 5 | Tomcat and Derby network-server integration, restart persistence, acceptance | **Not run** | Network Derby start did not become reachable; Tomcat/applet acceptance remain blocked |
| 6 | Line count, README, status doc, architecture doc, two HTML pages | **Done 2026-12-17** | LOC 33,926 Java code lines; handover docs and HTML created |
| 7 | Clean-up and final report | **In progress** | Evidence and status written; no services are left running |

Files changed that the assistant did not create itself: the skill file `sample-application-generator/SKILL.md` (edited at
the user's request; the original is saved as noted below).
Skill change (2026-12-16): the skill `sample-application-generator` now requires this plan file (`docs/PLAN.md`)
before application code is written. The original skill text is saved at
`../_toolchains/javaapplet-2012/skill-backup/SKILL.md.2026-12-16.orig`.

## 1. What this project is

A fictional property-insurance training application in the Java applet era (profile pinned to late 2011 / 2012).
Synthetic data only. Not for production.

- Client: Java 6 applet (`src/applet`), run with `appletviewer`. It is served by the same Tomcat as the API, because an
  unsigned applet can only connect back to its own host and port.
- Server: Tomcat 6.0.35, Servlet 2.5. Context `/pinsure`, one servlet at `/pinsure/api/*`
  (`web/ApiServlet` → `Gateway` → `Dispatcher` → module → service → JDBC).
- Database: Apache Derby 10.8.2.2. Network Server on `127.0.0.1:1528` (`jdbc:derby://127.0.0.1:1528/pinsuredb`) for
  normal use; embedded Derby for tests.
- Build: Apache Ant 1.8.4, JUnit 4.10, `javac -source 1.6 -target 1.6`.
- Shared code: `src/common/com/pinsure/common` (Json, Dates, Money, Base64Codec, ApiProtocol).

The task comes from the skill `anthropic-skills:sample-application-generator`. Load that skill before doing
skill-governed work; its rules are summarised in section 3.

## 2. Where everything is

| Path | Contents |
| --- | --- |
| `../_toolchains/javaapplet-2012/` | JDK 6 (`jdk6/zulu6.22.0.3-jdk6.0.119-win_x64`), Ant 1.8.4, Tomcat 6.0.35, downloads, saved research pages. Outside the project. |
| `lib/` | `derby-10.8.2.2.jar`, `derbynet-…`, `derbyclient-…`, `derbytools-…`, `junit-4.10.jar`, `servlet-api.jar` (hashes checked, see `docs/version-map.md`) |
| `src/common`, `src/server`, `src/applet` | 101 Java source files (36 of them applet) |
| `tests/server`, `tests/applet` | 51 Java test files: 38 server `*Test` classes plus fixtures (`TestEnv`, `PolicyFixture`, `ClaimFixture`, …), 7 applet test classes |
| `database/schema.sql`, `database/reference-data.sql` | 48 tables; roles, permissions, config keys, lookups, plans, treaties, templates, sequences |
| `config/pinsure.properties` | All settings (no passwords). `-Dpinsure.<key>` and env `PINSURE_DB_PASSWORD` override. |
| `webapp/WEB-INF/web.xml`, `webapp/applet/PinsureApplet.html` | Web app descriptor (context param `pinsure.config`, listener `web.AppListener`, servlet `web.ApiServlet`) and applet page |
| `deploy/tomcat/server.xml` | Tomcat config for the demo |
| `scripts/*.cmd` | `env.cmd`, `check-env`, `build`, `db-init`, `db-verify`, `db-seed`, `db-reset`, `derby-start/stop`, `tomcat-start/stop`, `demo-up/down`, `run-batch` |
| `scripts/loc/CountLoc.java` | Reproducible line counter (also `ant loc`) |
| `build.xml` | Targets: compile, compile-tests, test, applet-jar, webapp, war, loc, db.init, db.verify, db.seed, batch, all, clean |
| `docs/` | `api-contract.md`, `applet-guide.md`, `install-and-operate.md`, `research-notes.md`, `version-map.md`, this file |
| `build/int/` | Scratch: compiled classes, `run-all.sh` (per-class test runner), `results.txt`, `logs/` |

The project folder is **not** a git repository. No commit has been made or asked for.

## 3. Rules that apply to all remaining work

1. Never modify `PropertyInsurance-LegacyQt`, `HealthInsurance-Notes7`, `LegacyBank-VBNet` or `dotnetthickclient_code`.
2. Java 6 source only: no diamond `<>`, no try-with-resources, no String `switch`, no lambdas, no `java.nio.file`,
   no `java.util.Objects`, no multi-catch. SQL uses `?` placeholders.
3. Money is `BigDecimal`, scale 2, HALF_UP, and travels as a JSON string.
4. No hard-coded or committed credentials. Demo passwords are generated at seed time and written only to the
   git-ignored `data/demo-credentials.txt` (config key `demo.credentialsFile`). Never print, log or document them.
5. Every import, seed and reset tool must: refuse a database that is not local, refuse one without the exact demo
   marker, refuse a seed target that already holds data, and require the typed phrase `DELETE ALL DEMO DATA` before
   deleting anything. Reuse `DatabaseTool.localProblem(url)` and `DatabaseTool.demoProblem(connection)`.
6. Loopback-only services. No cloud accounts, no real infrastructure.
7. Label every claim as **Verified by execution** (command + result recorded), **Statically checked** (name the check),
   or **Not run**. Seed targets are not results; quote counts only from a recorded run.
8. Every advertised action must do real work. No placeholder buttons or fake success messages.
9. Size target: about 10,000 nonblank, non-comment lines of app plus test code (range 8,500–11,500). SQL, config and
   docs are counted separately. Measure with `scripts/loc/CountLoc.java` after the **last** edit and quote the same
   figures everywhere. The project is already far above the range (see section 5); report that honestly, do not pad
   or delete working code to hit the number.
10. Token/time page: figures come from the session transcript JSONL, each message id counted once, a stated snapshot
    time, active time with gaps capped at 5 minutes, no cost estimate.
11. Check both HTML pages for balanced tags and working relative links before reporting.

## 4. Environment notes (Windows 11, Git Bash)

- Python is **not** installed. Use Java, Bash or Ant for scripts.
- When passing a `;`-separated classpath to `java`/`javac` from Git Bash, prefix the command with
  `MSYS2_ARG_CONV_EXCL='*'`, or Git Bash rewrites the paths.
- JDK for Bash: `/c/DeliveryCurator/sonar_skill/_toolchains/javaapplet-2012/jdk6/zulu6.22.0.3-jdk6.0.119-win_x64`.
- Several test classes in one JVM run out of PermGen (`OutOfMemoryError: PermGen space`) or stall. Use
  `-XX:MaxPermSize=256m` and one JVM per test class.
- The full server suite is slow (about 40 minutes): every test builds a fresh embedded Derby schema. Run it in the
  background.
- Compile commands that worked (Verified by execution, exit 0, only "bad path element" warnings):

```bash
cd /c/DeliveryCurator/sonar_skill/PropertyInsurance-JavaApplet
JDK=/c/DeliveryCurator/sonar_skill/_toolchains/javaapplet-2012/jdk6/zulu6.22.0.3-jdk6.0.119-win_x64
LIBS="lib/derby-10.8.2.2.jar;lib/derbynet-10.8.2.2.jar;lib/derbyclient-10.8.2.2.jar;lib/derbytools-10.8.2.2.jar;lib/junit-4.10.jar;lib/servlet-api.jar"
mkdir -p build/int/main build/int/test
MSYS2_ARG_CONV_EXCL='*' "$JDK/bin/javac" -source 1.6 -target 1.6 -encoding UTF-8 -Xlint:all \
  -cp "$LIBS" -d build/int/main $(find src/common src/server -name '*.java')
MSYS2_ARG_CONV_EXCL='*' "$JDK/bin/javac" -source 1.6 -target 1.6 -encoding UTF-8 \
  -cp "build/int/main;$LIBS" -d build/int/test $(find tests/server -name '*.java')
bash build/int/run-all.sh   # one JVM per class -> build/int/results.txt, ends with a DONE line
```

Compile `tests/server` only with the server classes. `tests/applet` needs the applet classes on the classpath.

## 5. What has been done and checked

| Item | State |
| --- | --- |
| Research of the stack, versions, release dates, hashes and signatures | Done. WebSearch failed (HTTP 400) on every query, so official pages were fetched directly; this is disclosed in `docs/research-notes.md`. Unverified claims are listed there. |
| Toolchain smoke test: JDK 6, Ant 1.8.4, Tomcat 6.0.35 start (root 404, startup 155 ms), Derby `ij` | Verified by execution |
| `schema.sql` + `reference-data.sql` load into Derby | Verified by execution: 0 errors, 48 tables, 17 duplicate-index warnings (SQLSTATE 01504) |
| Compile of `src/common` + `src/server` (65 files) and `tests/server` (44 files) with JDK 6 | Verified by execution, exit 0 |
| Full server JUnit run (`build/int/run-all.sh`) | **Verified by execution: 38 classes, all rc=0, 853 tests, 0 failures**, embedded Derby only. Per-class lines in `build/int/results.txt`. |
| Applet: 36 sources, 7 test classes, "74 tests OK" | Reported by the agent that wrote them. **Not re-run by me.** |
| `ModuleRegistry.problems()` = 0, 18 modules, 6 jobs | Reported by an agent. Not re-run on its own (the server tests use the registry). |
| `CountLoc` on a 10-line probe file (10 physical, 9 nonblank, 6 code) | Verified by execution. **Not yet run on the project.** Raw `wc -l` of all Java is 38,570 physical lines, so the measured count will very likely be far above 11,500. |
| `build.xml` targets, every `.cmd` script | **Not run** |
| Tomcat deployment of the app, Derby network-server mode, restart persistence | **Not run** |
| `appletviewer` GUI acceptance | **Not run** |
| Demo seeding | **Not possible yet: `DemoSeeder` does not exist** |

Files changed by agents rather than written from the plan: an agent fixed `ReinsService.surplusShare` (returned "0"
instead of "0.00"); another fixed `RenewalJob` (it produced `AND NOT NOT EXISTS`, which Derby rejects). Both are covered
by the passing run above.

## 6. Remaining work, in order

Each step says what "done" means. Update section 5 as you finish steps.

### Step 1. Small server fixes (quick)

1. `src/server/com/pinsure/server/Config.java`: the defaults set `job.RENEWAL/EXPIRATION/FRAUD_SCORING/PAYMENT/
   RESERVE_REVIEW.schedule` but not `job.REINSURANCE.schedule`. Add `monthly 1 06:00` (same as
   `config/pinsure.properties`).
2. `src/server/com/pinsure/server/policy/PolicyService.java` lines 127–128: the Javadoc of `isPast` says "the clock's
   today() carries a time of day". That is wrong: `Clock.today()` returns midnight (`Dates.startOfDay`). Fix the
   comment only; the code (whole-day comparison) is correct.
3. `tests/server/com/pinsure/server/admin/AdminModuleTest.java` line 918:
   `Assume.assumeTrue(JobRunner.find("RENEWAL") != null);` can skip the test silently (JUnit's "OK (n tests)" does not
   show skips). Replace it with `assertNotNull(...)` and remove the unused `Assume` import (line 24).
4. Add a test that runs the six real jobs through the real runner. Checked 2026-12-16: `JobRunnerTest` and
   `BatchMainTest` use only stub jobs (`TestJob`, `FakeJob`); the job tests in `jobs/BillingJobsTest` and
   `jobs/ClaimJobsTest` call `select`/`process` directly; the only real-runner call is
   `AdminModuleTest.jobRunRecordsTheRunAndAuditsIt`, which accepts SUCCESS, PARTIAL **or FAILED** for RENEWAL. Add a
   test (for example in `jobs/JobRunnerTest`) that runs RENEWAL, EXPIRATION, FRAUD_SCORING, PAYMENT, RESERVE_REVIEW
   and REINSURANCE with `JobRunner.run(env, name, "tester")` against a little test data, and asserts
   `statusCode == "SUCCESS"` and a matching `JOB_RUN` row. Also tighten the AdminModuleTest check to SUCCESS if the
   test data allows it.

Done when: these compile and the affected test classes pass in their own JVM.

### Step 2. Write `DemoSeeder` (the main missing piece)

`scripts/db-seed.cmd`, `build.xml` target `db.seed` and the `DatabaseTool` Javadoc already call
`com.pinsure.server.tools.DemoSeeder seed <config>`, but the class does not exist.

**File:** `src/server/com/pinsure/server/tools/DemoSeeder.java`

**Entry points:**
- `public static void main(String[] args)`: usage `DemoSeeder seed [config-file]`; a usage error exits 2. Load the
  config like `BatchMain.run` does (print "Config file not found, using built-in defaults: <path>" when missing,
  `Config.load(file)`), then `System.exit(seed(config, System.out))`.
- `public static int seed(Config config, PrintStream out)`: returns 0 on success, 1 on refusal or failure.

**Guards, in this order (print "REFUSED: <reason>" and return 1):**
1. `DatabaseTool.localProblem(config.get("db.url"))` is not null.
2. Open `new Db(config).open()`; `DatabaseTool.demoProblem(c)` is not null.
3. Any of `CUSTOMER`, `POLICY`, `APP_USER`, `AGENT` already has rows (`Sql.count`). Reference data inserts no users.
No typed phrase is needed, because the seeder deletes nothing.

**Recommended route:** go through `Dispatcher.dispatch(module, action, bodyJson, token, correlationId)` with real
session tokens, so all seeded data is created under real permission checks.
- Build `Env env = new Env(config, clock, new Db(config))` with a `Clock.Fixed` (for example 2026-06-01 09:00 local;
  move it with `set(...)` / `advanceMinutes(...)` to create history), and
  `new Dispatcher(env, new ModuleRegistry().modules())`.
- Create the 10 users first with `Users.create(c, now, username, displayName, email, roles, password, iterations,
  false)` and commit. Iterations: `config.getInt("security.pbkdf2.iterations", 20000)`. Passwords:
  `Passwords.generate()`.
- Get tokens with `env.sessions().create(userId, username)`. Users must be created with `mustChange = false`,
  because the Dispatcher only lets a must-change user reach `auth/changePassword`, `auth/logout` and `auth/me`.
- At the end set `MUST_CHANGE_PASSWORD` to true for every seeded user (SQL update, or `Users.setPassword`) so the
  first real login forces a change. Say so in the docs.
- `Dispatcher.Response` has `status` and `body` (JSON text). Parse with `Json.parseObject`. A non-200 status means
  the step failed: print the error code and stop (return 1). Do not swallow errors.
- If the Dispatcher route proves too awkward for a step, calling the service directly with
  `new Ctx(env, c, Users.load(c, username), correlationId)` is acceptable, but it skips permission checks; record that
  in the docs.

**Users (10):** `admin` (ADMIN), two agents whose usernames equal their `AGENT_CODE` (AGENT; `RenewalJob.assigneeFor`
matches on this), `uw1` (UNDERWRITER), `adj1`, `adj2` (ADJUSTER), `cmgr1` (CLAIMS_MGR), `bill1`, `bill2` (BILLING),
`audit1` (AUDITOR). Names are suggestions. Usernames must match `[A-Za-z0-9._-]{3,30}`.

**Agents (2):** `INSERT INTO AGENT (AGENT_CODE, AGENT_NAME, EMAIL, PHONE, STATE_CODE, COMMISSION_RATE, STATUS_CODE)
VALUES (?,?,?,?,?,?,?)`, code ≤ 12 chars, rate `0.1000`, status `ACTIVE`.

**Credentials file:** write `username<TAB>role<TAB>password` lines to `config.get("demo.credentialsFile")`, creating
the parent folder. Never print passwords to `out`. Print only the file path and the counts.

**Business data (targets: 100 customers, 150 policies, 500+ related records).** Use `new java.util.Random(20260601L)`
so runs are repeatable. Commit in batches. Make the data synthetic and clearly fake (e.g. `example.test` emails).

- Customers via `customer/create` (as an agent): `firstName ≤40, lastName ≤60, dateOfBirth` (≥ 18 years old),
  `email, phone ≤20, addressLine1 ≤80, city ≤50, stateCode` (CO FL GA OH TX WA), `postalCode ≤10, creditScore
  300–850`. Vary credit so risk tiers vary (≥750 PREFERRED, ≥650 STANDARD, else SUBSTANDARD). Avoid duplicates
  (same name + DOB + postal code) or pass `force`.
- Properties via `property/create`, one or two per customer. All fields are required; see `PolicyFixture.propertyDefaults`
  for a valid example. Territory must match the state (CO1 CO2 FL1 FL2 GA1 OH1 TX1 TX2 WA1).
- Policies via `policy/quote` then `policy/bind` (`{policyId, rowVersion}`; re-read `rowVersion` from the response
  before every versioned call). Coverages `[{coverageCode, limitAmt}]`: DWELL required (50,000–2,000,000), plus
  OTHSTR, PERSPROP, LOSSUSE, LIAB, MEDPAY; deductible 500/1000/2500/5000; term 6 or 12; plans ANNUAL, SEMI, QUARTER,
  MONTH10; policy types HO3, HO5, HO6, DP3.
- To avoid unwanted referrals keep dwelling ≥ 80% of replacement value, protection class < 9, roof age ≤ 25,
  building age ≤ 75, prior claims < 3, credit ≥ 550. Break one of these on purpose for a few policies to get REFERRED
  quotes, then decide some with `uw/decide` (APPROVED / DECLINED). Credit < 550 gives DECLINED.
- Status mix to aim for: mostly ACTIVE, some BOUND (future effective date), some QUOTE, REFERRED, DECLINED, CANCELLED
  (`policy/cancel`), one or two reinstated (`policy/reinstate`), a few endorsed (`policy/endorse`), and EXPIRED ones
  (backdate the clock, bind, then move the clock forward and run the EXPIRATION job via `JobRunner.run`).
- Billing: `billing/pay` (as BILLING; `amount` ≤ open balance, `methodCode` CHECK/CARD/ACH/CASH, date not in the
  future), a few `billing/returnPayment`, `billing/refundRequest` + `refundDecide` (decider must differ from
  requester) + `refundIssue`.
- Claims: `claim/fnol` on ACTIVE policies (loss date inside the term, not in the future), `claim/assign` (as
  CLAIMS_MGR, to an adjuster), `claim/activityAdd`, `claim/reserve`, `claim/payment` (INDEMNITY must fit the
  outstanding reserve), `claim/status` through valid transitions to SETTLED and CLOSED (CLOSED and DENIED need a note),
  a few large reserves/payments left PENDING for approval, some fraud dispositions on SIU-flagged claims,
  `subro/create` + `subro/recover` on claims with an APPROVED payment.
- Workflow and documents: `task/create`, a few `corr/generate` (WELCOME on policies, CLAIM_ACK on claims) and
  `doc/upload` of small synthetic text files. These write under `files.dir` (`data/documents`); create the folder.
- Run the six jobs once at the end with `JobRunner.run(env, name, "seed")` so `JOB_RUN` has history.
- Print a final table of real row counts per table (`Sql.count`), so the counts come from the run.

**Test:** `tests/server/com/pinsure/server/tools/DemoSeederTest.java`, following `DatabaseToolTest`:
fresh folder `build/testdb/seed-<nanoTime>`, `Config.defaults().with("db.url", "jdbc:derby:" + path + "/db")
.with("db.user", "").with("demo.credentialsFile", <temp file>).with("security.pbkdf2.iterations", "1000")
.with("files.dir", <temp dir>)`, then `DatabaseTool.init(config, out)`. Tests:
1. Seeding a fresh demo database returns 0, and the counts reach at least 100 customers, 150 policies, 10 users,
   500 related rows.
2. Every line in the credentials file verifies with `Passwords.verify(password, salt, iterations, hash)` against
   `APP_USER`, and no password appears in the captured output.
3. A second seed on the same database returns 1 (already has data) and changes nothing.
4. A non-local URL (e.g. `jdbc:derby://10.1.2.3:1528/x`) is refused.
5. A database without the demo marker is refused.

Done when: `DemoSeederTest` passes in its own JVM (`-XX:MaxPermSize=256m`), and the real counts are recorded.

### Step 3. Applet (compile, test, check against the server)

1. Compile `src/common` + `src/applet` with JDK 6 (`-source 1.6 -target 1.6`), then `tests/applet` with those
   classes and `lib/junit-4.10.jar`. Run the 7 test classes headless (`-Djava.awt.headless=true`) and record the result.
2. Check the JSON keys the applet reads against what the server modules return. Ones to confirm: `policyId` in
   `uw/referrals` and `billing/invoices`; `claimId`, `treatyId`, `name`, `lastRun` in `admin/jobs`; `roles` in the
   admin user list; `filters[]` in the report catalog. Fix whichever side is wrong and add a test.
3. `ant applet-jar` must produce a jar holding the applet and common classes; check `PinsureApplet.html` points at it.

### Step 4. Build file and scripts

1. In `build.xml` target `test` (line ~110) add `<jvmarg value="-XX:MaxPermSize=256m"/>` and change
   `forkmode="perBatch"` to `forkmode="perTest"`, so the suite does not run out of PermGen.
2. Run `ant compile`, `ant test`, `ant war`, `ant loc` with the toolchain Ant (`ANT_HOME` from `scripts/env.cmd`).
   Record exit codes. `ant test` takes about 40 minutes; run it in the background.
3. Run `scripts\check-env.cmd` and `scripts\build.cmd` and record results. Check that `web.xml`'s context param
   `pinsure.config` and `AppListener` agree with the war layout and with `scripts/tomcat-start.cmd`.

### Step 5. Integration and acceptance on the real stack

1. `scripts\derby-start.cmd` (Network Server on 127.0.0.1:1528), `scripts\db-init.cmd`, `scripts\db-verify.cmd`,
   `scripts\db-seed.cmd`. Record the printed counts. Run `db-seed` a second time and confirm it refuses.
2. `scripts\tomcat-start.cmd` (`deploy/tomcat/server.xml`: HTTP 127.0.0.1:8080, shutdown port 8005); with `curl`
   against `http://127.0.0.1:8080/pinsure/api/...` check: login with a
   seeded user (read the password from `data/demo-credentials.txt`, do not print it), the forced password change,
   a customer search, a quote and bind, a claim with reserve and payment, a billing payment, a report, an
   authorization denial (e.g. an agent calling `policy/cancel`, expect E_DENIED), and an audit search.
3. Run one job with `scripts\run-batch.cmd RENEWAL`.
4. Stop Tomcat and Derby, start them again, and confirm the data is still there (restart persistence).
5. `scripts\db-reset.cmd`: confirm it refuses without the exact phrase `DELETE ALL DEMO DATA`.
6. Applet: `appletviewer http://127.0.0.1:8080/pinsure/applet/PinsureApplet.html`. If a desktop session is
   available, walk through login, a customer/policy action, a claim and payment, a report, a denied action, and
   server-down behaviour; record results in `docs/applet-acceptance.md`. If no GUI is available, write the checklist
   and mark each line **Not run**.
7. `scripts\demo-down.cmd` stops everything cleanly.

### Step 6. Line count and documentation

1. After the last code edit run `ant loc` (or compile and run `scripts/loc/CountLoc.java`). Record physical and
   nonblank non-comment lines for app and tests separately, and SQL/config/docs separately. The figure will likely be
   well above 11,500; say so and why (breadth of the 18 modules and 853 tests), not as "target met".
2. Write `README.md` (project root) and `docs/status.md`. Both must **open** with what has and has not been compiled,
   run and tested, using the three labels. Include how to start/stop, seed, run tests and jobs, reset, and where the
   credentials file is.
3. Write an architecture doc with a diagram (ASCII is fine) and the mapping of each skill requirement to the
   implementation, plus deviations (applet runs in `appletviewer`, not a browser plug-in; sessions are in memory).
4. `docs/project-summary.html` and `docs/token-usage-and-time.html`: self-contained HTML with inline CSS, layout and
   sections as the skill describes. Look at `../PropertyInsurance-LegacyQt/docs/` for the style (read only).
   Token page source: `C:\Users\HimanshuChauhan\.claude\projects\C--DeliveryCurator-sonar-skill\c930a63f-1e51-4475-82b8-a51e402102bc.jsonl`
   (about 42 MB). Count each message id once, state the snapshot time, cap gaps at 5 minutes, no cost. Python is not
   available, so write the extractor in Java (keep it under `scripts/`).
5. Check both HTML pages for balanced tags and working relative links.
6. Make sure every document quotes the same LOC and test figures.

### Step 7. Clean-up and final report

- Scratch folders under `build/` (`agents/`, `framework/`, `int/`, `refcheck/`, `schemacheck*/`, `testdb/`, `q.sql`)
  and `derby.log` in the project root can be deleted; list what was deleted in the report.
- `/tmp/scan_sp.py` in Git Bash's `/tmp` was left by an earlier helper agent; mention it (it is outside the project).
- Final report: project path, measured LOC, test results with their scope, what is verified, what is not run, and
  known limitations.

## 7. Facts you will need (all checked by reading the source)

- `Dispatcher.dispatch(moduleName, action, bodyJson, token, correlationId)` → `Response{status, body}`. Permission is
  checked only here. Errors are rolled back and audited. SQLSTATE 23505 → E_DUPLICATE; 23513/23502/22001 →
  E_VALIDATION; 23503 → E_STATE; 40001/40XL1 → E_CONFLICT.
- `Sessions.create(int userId, String username)` returns a token; sessions are in memory only.
- `Users.create(Connection, Timestamp now, username, displayName, email, List<String> roles, password, iterations,
  boolean mustChange)` → user id. `Users.setPassword(c, now, userId, password, iterations, mustChange)`.
- `Passwords`: `generate()` (12 chars, passes the policy), `newSalt()`, `hash(pw, saltHex, iterations)`,
  `verify(pw, saltHex, iterations, hashHex)`. PBKDF2WithHmacSHA1, 160-bit, per-user 16-byte salt.
- `JobRunner.run(Env, String jobName, String trigger)` → `Result{runId, jobName, statusCode, itemsRead, itemsOk,
  itemsFailed, message, isSuccess()}`. Jobs run as user `batch`.
- `Sql.count/list/listMax/one/scalar/update/insert`. Use `listMax` for a row limit (varargs trap).
- `Json.parse/parseObject/stringify`: integers parse as `Long`, decimals as `BigDecimal`.
- `Clock.Fixed(long)` with `set(long)` and `advanceMinutes(int)`. `today()` is midnight.
- Policy transitions: QUOTE→{REFERRED, DECLINED, BOUND, ACTIVE}; REFERRED→{QUOTE, DECLINED}; BOUND→{ACTIVE,
  CANCELLED}; ACTIVE→{CANCELLED, EXPIRED}; CANCELLED→{ACTIVE}. Bind gives BOUND for a future effective date,
  otherwise ACTIVE. A moratorium blocks bind (E_MORATORIUM).
- Claim transitions: FNOL→{ASSIGNED, DENIED, CLOSED}; ASSIGNED→{INVESTIGATING, DENIED, CLOSED};
  INVESTIGATING→{ASSESSED, DENIED, CLOSED, LITIGATION}; ASSESSED→{APPROVED, DENIED, CLOSED}; APPROVED→{SETTLED,
  CLOSED}; SETTLED needs an APPROVED reserve and payment; CLOSED needs nothing PENDING.
- Approval limits (APP_CONFIG): refund 5,000; reserve 50,000; claim payment 10,000. Above them the item is PENDING
  and someone other than the requester must decide it.
- Role permissions: AGENT cannot `policy/cancel` (good for the denial check). Full matrix in `docs/api-contract.md`
  section 4.
