# Component and version map

Each row says which version the project uses, where the fact comes from, and how the file on this machine was
checked. "Saved page" means a copy kept in `_toolchains/javaapplet-2012/research/` (outside this project).
Checks were re-run on 2026-12-16 in this session; the commands are in section 3.

## 1. Chosen stack (historical profile: Java applet era, 2000-2012; pinned to late 2011 / 2012)

| Layer | Component and version | Release date | Source for the date / compatibility | Used in |
|---|---|---|---|---|
| Client runtime | Java SE 6 applet (`java.applet`, Swing), class files version 50 (`-target 1.6`) | Java SE 6: Dec 2006 (general knowledge, **not verified**: the Oracle release-notes page returned an error page, saved as `java6-relnotes.html`) | — | `src/applet`, `build.xml` (`java.level=1.6`) |
| JDK on this machine | Azul Zulu 6.22.0.3 (JDK 1.6.0_119), Windows x64 | Zulu build of OpenJDK 6, much later than 2012 | Archive name; `java -version` prints `1.6.0-119` | All compiles and tests |
| Application server | Apache Tomcat 6.0.35 (Servlet 2.5 / JSP 2.1) | 2011-12-05 | Saved page `tomcat6-news.html` (Tomcat 6.0 changelog, 6.0.53 edition): "Tomcat 6.0.35 (jfclere) released 2011-12-05" | `deploy/tomcat/server.xml`, `webapp/WEB-INF/web.xml`, `scripts/tomcat-*.cmd` |
| Database | Apache Derby 10.8.2.2 (embedded engine, Network Server, client driver, tools) | 2011-10-24 | Saved page `derby-downloads.html`: "10.8.2.2 (October 24, 2011 / SVN 1181258)" | `lib/`, `database/*.sql`, `config/pinsure.properties` |
| Database / Java 6 | Derby releases in the "For Java 6 and Higher" group are listed from 10.11 onward; 10.8 predates that grouping and its own release notes list Java 6 test platforms | — | Saved pages `derby-downloads.html`, `derby-1083.html` (10.8.3.0 notes: tested on "Java 6 ... Windows 7 x86-32") | — |
| Build | Apache Ant 1.8.4 | 2012-05-23 | Saved page `ant-release-news.html`: "May 23, 2012 - Apache Ant 1.8.4 Released" | `build.xml`, `scripts/build.cmd` |
| Tests | JUnit 4.10 | **Not verified** (the saved Maven metadata lists the version but not its release date) | Saved `junit-meta.xml` (lists 4.10) | `tests/**`, `build.xml` target `test` |
| Wire format | HTTP/1.1 POST with JSON bodies, written by hand in `com.pinsure.common.Json` (no library) | — | Design choice (see `docs/api-contract.md`) | `src/common`, `web.ApiServlet`, applet `ApiClient` |

The browser Java plug-in is part of the historical profile but is not installed or tested here. The applet is
meant to run in `appletviewer` from the same JDK.

## 2. Third-party files in `lib/` (copied, not built)

| File | Version | Purpose | Licence | Bundled in the war | Download check (re-run 2026-12-16) |
|---|---|---|---|---|---|
| `derby-10.8.2.2.jar` | 10.8.2.2 | Embedded engine (tests, tools) | Apache 2.0 | no | SHA-1 5a9efbb610bd0dbf0ea404523319211f0603e4dc matches `.sha1`; PGP: Good signature (Myrna van Lunteren), key not certified |
| `derbynet-10.8.2.2.jar` | 10.8.2.2 | Network Server | Apache 2.0 | no | SHA-1 2ff675550a6acf9504968da9bdac88ccf874e24c matches |
| `derbyclient-10.8.2.2.jar` | 10.8.2.2 | JDBC client driver | Apache 2.0 | yes (`WEB-INF/lib`) | SHA-1 1027c2f3e4e59f87c71b0a3e72b92537c1f3d1e6 matches |
| `derbytools-10.8.2.2.jar` | 10.8.2.2 | `ij`, `dblook` | Apache 2.0 | no | SHA-1 0c63e97b1cc6ceaad9c0560d0320f57101934c16 matches |
| `junit-4.10.jar` | 4.10 | Tests only | CPL 1.0 | no | SHA-1 e4f1766ce7404a08f45d859fb9c226fc9e41a861 matches; PGP **not checked** (no public key available) |
| `servlet-api.jar` | 2.5 | Compile only | Apache 2.0 | no (Tomcat supplies it) | SHA-1 0b7eead97b23817855077cf4ddbd04fd7ff3bfa6, identical to `lib/servlet-api.jar` in the checked Tomcat 6.0.35 install |

All five other jars in `lib/` were compared byte for byte with the checked downloads (`cmp`): identical.

Toolchain archives (outside the project):

| Archive | Check | Result |
|---|---|---|
| `apache-tomcat-6.0.35.zip` | MD5 against the published `.md5`; PGP with the Apache Tomcat 6 KEYS file | MD5 OK; Good signature (Jean-Frederic Clere), the key has **expired** |
| `apache-ant-1.8.4-bin.zip` | SHA-512 against the published `.sha512`; PGP with the Ant KEYS file | SHA-512 matches; Good signature (Stefan Bodewig), key not certified |
| `zulu6.22.0.3-jdk6.0.119-win_x64.zip` | SHA-256 computed here only (no published checksum was fetched) | 24059e8915d675074a80047c75cd6e0672b5c2cadf5b398fb6a6c51d035c54ca, **self-computed, not compared with a published value** |

"Key not certified" means the key was imported from the project's KEYS file but nobody in a web of trust signed it
here; a good signature proves the file matches what the key holder signed, not who the key holder is.

## 3. Commands used for the checks

```
sha1sum <jar>                       compared with the first 40 characters of <jar>.sha1
sha512sum apache-ant-1.8.4-bin.zip  compared with the .sha512 file
md5sum -c apache-tomcat-6.0.35.zip.md5
gpg --no-default-keyring --homedir <temp> --import <KEYS files>; gpg ... --verify <file>.asc <file>
sha256sum zulu6.22.0.3-jdk6.0.119-win_x64.zip
```

## 4. Historical versus actual environment

| Aspect | Historical profile (intended) | Actually used here |
|---|---|---|
| Workstation OS | Windows XP / Windows 7, 32-bit, browser with Java 6 plug-in (**not verified** from a vendor page; the saved Java 6 system requirements page turned out to be the current JDK documentation home page and says nothing about Java 6) | Windows 11 Enterprise 10.0.26200, x64 |
| Client runtime | Sun/Oracle JRE 6 plug-in | Zulu JDK 6 `appletviewer` (no browser plug-in) |
| Server OS | Windows Server 2003/2008 (sample assumption, not sourced) | Same Windows 11 machine, loopback only |
| Server JVM | Sun JDK 6 | Zulu JDK 1.6.0_119 |
| Build | Ant 1.8.x from the command line or an IDE such as Eclipse/NetBeans | Ant 1.8.4 from Git Bash and `cmd` |
