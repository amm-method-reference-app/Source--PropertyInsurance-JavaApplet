# Install, run and operate (PropertyInsurance-JavaApplet demo)

This is a non-production training system. Its data is synthetic, its services listen on 127.0.0.1 only, and it
has no connection to real insurance or financial systems. Read `docs/status.md` first for what has and has not
been run on this machine.

## 1. What must be installed

| Component | Version used by this project | Where it lives | Licence / source |
|---|---|---|---|
| Java SE Development Kit 6 (Zulu build) | 1.6.0_119 (Zulu 6.22.0.3) | `_toolchains\javaapplet-2012\jdk6` | Azul Zulu, OpenJDK 6 build; see `docs/version-map.md` |
| Apache Ant | 1.8.4 | `_toolchains\javaapplet-2012\ant` | Apache License 2.0 |
| Apache Tomcat | 6.0.35 (Servlet 2.5, JSP 2.1) | `_toolchains\javaapplet-2012\tomcat` | Apache License 2.0 |
| Apache Derby (engine, network server, client, tools) | 10.8.2.2 | `lib\derby*-10.8.2.2.jar` | Apache License 2.0 |
| JUnit | 4.10 (tests only) | `lib\junit-4.10.jar` | Common Public License 1.0 |
| Servlet API | 2.5 (compile only; Tomcat supplies it at run time) | `lib\servlet-api.jar` | Apache License 2.0 |

The toolchain folder is expected next to the project folder: `..\_toolchains\javaapplet-2012`. Scripts read
paths from `scripts\env.cmd`. To use other installs, create `scripts\env.local.cmd` (ignored by version control)
and set `JAVA_HOME`, `ANT_HOME` or `CATALINA_HOME` there.

The applet needs a browser with the Java 6 plug-in, or `appletviewer` from the JDK. Our understanding is that
Java 7u51 and later block unsigned applets by default (the JEP 289/398 pages could not be fetched, so this is
unverified; see `docs/research-notes.md`). This project does not change those security settings.

## 2. Check the environment

```
scripts\check-env.cmd
```

Lists each required file and reports whether ports 1528 (Derby) and 8080 (Tomcat) are free. It changes nothing.

## 3. First-time setup, in order

1. Build everything and run every test:
   ```
   scripts\build.cmd
   ```
   Runs `ant all`: compile, JUnit tests, applet jar, web application archive, and the line count. Exit code 0
   means every step succeeded. Test reports are written to `build\test-reports`.
2. Start the Derby network server on loopback:
   ```
   scripts\derby-start.cmd
   ```
   Data goes to `data\derby`. The server is bound to 127.0.0.1 on port 1528 with authentication off, which is
   acceptable only because it is loopback-only and holds synthetic data.
3. Create the demo database (schema and reference data). This refuses to run against a database that already has
   the application tables:
   ```
   scripts\db-init.cmd
   ```
4. Load the synthetic demo data. This refuses a database that already holds customers, policies or users. It
   writes the generated demo passwords to `data\demo-credentials.txt`, which is ignored by version control:
   ```
   scripts\db-seed.cmd
   ```
5. Start Tomcat with the application (it runs from `data\tomcat`, so the shared install is not changed):
   ```
   scripts\tomcat-start.cmd
   ```
   Or use `scripts\demo-up.cmd` to run steps 2, the verify check and 5 in one go, once steps 1 to 4 are done.
6. Open the applet page at `http://127.0.0.1:8080/pinsure/applet/PinsureApplet.html` with `appletviewer` or a Java 6
   browser. Sign in with a demo account from `data\demo-credentials.txt`. The first sign-in requires a new password.

## 4. Stop and restart

```
scripts\demo-down.cmd        stops Tomcat, then the Derby network server
scripts\demo-up.cmd          starts them again; data persists in data\derby
```

Stopping Tomcat first lets the scheduler and running requests finish. **Not run:** what a `JOB_RUN` row left as
RUNNING by a crash looks like after restart has not been tested. Check `admin/jobHistory` after any unclean stop.

## 5. Batch jobs

```
scripts\run-batch.cmd                 runs every job in the order listed in docs\api-contract.md section 6
scripts\run-batch.cmd RENEWAL         runs one job (RENEWAL, EXPIRATION, FRAUD_SCORING, PAYMENT, RESERVE_REVIEW, REINSURANCE)
```

Exit code 0 means every job ended SUCCESS. Exit code 1 means at least one job ended PARTIAL or FAILED; the
per-item messages are in `ERROR_LOG` and the run history in `JOB_RUN`. When the server runs, the same jobs
run on the schedule in `config\pinsure.properties` (`job.<NAME>.schedule`). Each job is idempotent.

## 6. Database tools

| Command | Script | Guards |
|---|---|---|
| init | `db-init.cmd` | Local database only; refuses if `APP_ROLE` already exists |
| seed | `db-seed.cmd` | Demo marker must match exactly; refuses if customers, policies or users already exist |
| verify | `db-verify.cmd` | Read only; prints row counts, labelled as measured |
| reset | `db-reset.cmd` | Demo marker must match; you must type `DELETE ALL DEMO DATA`; deletes every row, reloads reference data and deletes `data\demo-credentials.txt` |

Reset is never run by a build target. Nothing in this project deletes data without the typed phrase.

## 7. Backup and restore

Derby's network server must be stopped first (`scripts\demo-down.cmd`), then copy the whole folder:

```
robocopy data\derby backups\derby-YYYYMMDD /E
```

To restore, stop the server, move the copied folder back to `data\derby`, and start the server again. Do not
restore a backup taken from a database that is not the demo marker database; `verify` will report a missing
marker, and the application refuses to start against it.

## 8. Troubleshooting

| Symptom | Likely cause and what to do |
|---|---|
| `check-env` reports a missing jar or JDK | The toolchain folder is not where `scripts\env.cmd` expects. Create `scripts\env.local.cmd` with the correct paths. |
| `build.cmd` refuses to run: "This build targets JDK 6" | `JAVA_HOME` points at a newer JDK. Use the Zulu JDK 6 install. |
| Derby "Connection refused" on 1528 | The network server is not running. Run `scripts\derby-start.cmd`, or check `data\derby\derby.log`. |
| Derby "database ... does not exist" | Run `scripts\db-init.cmd` once. |
| `db-init` refuses: database already initialised | Expected on the second run. Use `db-verify.cmd` to check it. |
| `db-seed` refuses: data already present | Expected. Reset with `db-reset.cmd` if you want a fresh demo set. |
| Applet shows a blank panel or "connection refused" | Tomcat is not running, or the applet was opened from a different host or port (unsigned applets may only call their own origin). |
| Applet does not start in a browser | Java 7u51 and later block unsigned applets by default. Use `appletviewer`. |
| Port 8080 in use | Another server is listening. Change `HTTP_PORT` in `scripts\env.local.cmd` and `server.xml` (see below). |

Changing ports: the Derby port is in `db.url` in `config\pinsure.properties` and in `DERBY_PORT`; the HTTP port
is in `deploy\tomcat\server.xml` and in `HTTP_PORT`. Keep both consistent, and keep both on 127.0.0.1.

## 9. Network and firewall

| Protocol | Address and port | Direction | Used by |
|---|---|---|---|
| Derby DRDA (network protocol) | 127.0.0.1:1528 | Tomcat, batch and tools to Derby | JDBC via `derbyclient` |
| HTTP/1.1 | 127.0.0.1:8080 | Applet and browser to Tomcat | `/pinsure/api/*` and the applet page |
| Tomcat shutdown | 127.0.0.1:8005 | `catalina.bat stop` | Tomcat only |

No AJP and no SSL connector is configured. No other ports are opened by this project's configuration. No outbound
connections are intended. **Not run:** whether Windows Firewall prompts on first start has not been observed on
this machine; if it does, deny inbound access from other hosts.

## 10. Where things are written

| Path | Contents | Ignored by version control |
|---|---|---|
| `build\` | Compiled classes, test reports, applet jar, war, LOC report | yes |
| `data\derby\` | Database files and `derby.log` | yes |
| `data\tomcat\` | Tomcat base: logs, temp, work, deployed war | yes |
| `data\documents\` | Uploaded synthetic documents (`files.dir`) | yes |
| `data\demo-credentials.txt` | Generated demo passwords | yes |
