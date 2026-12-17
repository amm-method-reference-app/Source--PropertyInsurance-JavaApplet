# PropertyInsurance-JavaApplet

An original, synthetic property-insurance training application for the Java 6 applet era (profile: late 2011/2012).
The server is Tomcat 6 / Servlet 2.5, the database is Apache Derby 10.8.2.2, and the client is a Java 6 applet.

## Handover status

- **Verified by execution:** JDK 6 compile, applet compile and 74 applet tests, applet JAR, WAR, LOC measurement,
  DemoSeederTest (3 tests), and toolchain/environment check.
- **Verified by execution from earlier work:** full server JUnit run of 38 classes / 853 tests in embedded Derby.
- **Not run:** network Derby 1528/Tomcat 8080 integration, appletviewer GUI acceptance, browser acceptance, and
  full suite rerun after the latest seeder/build-script edits.
- The LOC measure is 33,926 Java code lines (16,427 application + 17,499 test), so the 8,500-11,500 target is
  exceeded; this is reported as a limitation, not as a target met.

## Quick start

On Windows, from the project root:

```text
scripts\check-env.cmd
scripts\build.cmd
scripts\derby-start.cmd
scripts\db-init.cmd
scripts\db-seed.cmd
scripts\tomcat-start.cmd
```

Open `http://127.0.0.1:8080/pinsure/applet/PinsureApplet.html` in an approved Java 6 environment or run
`appletviewer http://127.0.0.1:8080/pinsure/applet/PinsureApplet.html`.

Demo credentials are generated only in `data/demo-credentials.txt`. This file is gitignored and passwords are never
printed or logged.

## Documentation

- [Status and verification](docs/status.md)
- [Architecture](docs/architecture.md)
- [Build and operations](docs/install-and-operate.md)
- [Applet guide](docs/applet-guide.md)
- [API contract](docs/api-contract.md)
- [Project summary HTML](docs/project-summary.html)
- [Token/time HTML](docs/token-usage-and-time.html)

