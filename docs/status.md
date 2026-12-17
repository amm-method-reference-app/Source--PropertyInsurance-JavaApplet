# Status

Last updated: 2026-12-17 10:08 UTC.

## Honest result

The server and applet source are implemented, and the seeder plus focused tests have now been executed. This delivery
is **not** fully network-integrated or GUI-accepted.

## Verification labels

| Area | Label | Result/evidence |
|---|---|---|
| JDK 6 / Ant environment | **Verified by execution** | `evidence/check-env-3.log`; JDK 1.6.0-119 and required jars found |
| Common/server/applet compile | **Verified by execution** | `ant compile`: exit 0, build successful |
| Applet jar | **Verified by execution** | `ant applet-jar`: exit 0; `evidence/applet-jar-1.log` |
| Applet tests | **Verified by execution** | 7 classes, 74 tests, 0 failures; `evidence/applet-tests-1.log` |
| Demo seeder test | **Verified by execution** | 3 tests, 0 failures; `evidence/demo-seeder-test-7.log` |
| Demo seeder counts | **Verified by execution** | 100 customers, 150 policies, 10 users and at least 500 related records in the test database |
| WAR | **Verified by execution** | `ant war`: exit 0; `evidence/war-1.log` |
| LOC | **Verified by execution** | `ant loc`: 33,926 Java code lines; `build/loc/loc-report.txt` |
| Full server JUnit suite | **Verified by execution** from earlier run | 38 classes, 853 tests, all rc=0, embedded Derby |
| Full suite after latest edits | **Not run** | The latest seeder and build-script changes have only had focused test runs |
| Network Derby 1528 | **Not run** | Direct and script starts did not reach a listener; recorded as an integration blocker |
| Tomcat 8080 / API HTTP | **Not run** | Tomcat was not started after the Derby blocker |
| Restart persistence | **Not run** | No network Derby/Tomcat restart was completed |
| Appletviewer GUI | **Not run** | Headless environment; manual acceptance remains |
| Browser applet | **Not run** | Modern browsers and the Java 6 plug-in are not available/validated |

## Seed targets and measured test results

The seeder test seed reached the following minimum shape. These are test-run measurements, not implementation claims:

- customers: 100
- policies: 150
- users: 10
- related records: at least 500
- credentials: all 10 credential lines verify against stored PBKDF2 hashes
- second seed: refused
- non-local URL: refused

## Known limitations

- The network Derby launcher is blocked in this environment. The Derby 10.8.2.2 jars use versioned filenames while
  one launcher check asks for `derbynet.jar`.
- The applet lacks a modern graphical desktop browser environment for acceptance.
- Sessions are in memory and expire on server restart.
- Direct database write access can bypass application authorization.

