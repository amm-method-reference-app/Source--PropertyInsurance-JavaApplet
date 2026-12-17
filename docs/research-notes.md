# Research notes and disclosures

## What was asked

Technology: **Java Applets** (browser plug-in / RIA, end of life). Era: **2000-2012**. Domain: the user answered
"do research", so the skill's default, a fictional **property-insurance** management application, was used.
All data is synthetic.

## How the research was done

1. **Web search was not available.** Every `WebSearch` call returned an HTTP 400 error in this session. The fallback
   required by the brief was used: known authoritative pages were fetched directly (vendor and Apache project
   pages) and saved under `_toolchains/javaapplet-2012/research/`. Nothing here comes from a search ranking.
2. Release dates and compatibility facts were taken from those saved pages. Where a page did not cover the
   version in use, or could not be read, the claim is marked **not verified** below and in `docs/version-map.md`.
3. No user code, credentials or project details were sent to any web request.

## What each saved page actually covers

| Saved page | What it is | What was taken from it | Limits |
|---|---|---|---|
| `tomcat6-news.html` | Tomcat 6.0 changelog, edition 6.0.53 | "Tomcat 6.0.35 released 2011-12-05" | Later edition of the changelog; only the 6.0.35 block was used |
| `tomcat-which.html` | "Which Tomcat version do I want?" (current page) | 6.0.x is archived; its row lists Servlet 2.5 | The flattened table is hard to read, so the Java-version column for 6.0 was **not relied on** |
| `derby-downloads.html` | Derby downloads page (current) | "10.8.2.2 (October 24, 2011 / SVN 1181258)" | Does not say which Java 10.8.2.2 needs |
| `derby-1083.html` | Derby 10.8.3.0 release notes | Test platforms included Java 6 on Windows 7 | Covers 10.8.3.0, **not** 10.8.2.2 |
| `derby-1091.html` | Derby 10.9.1.0 release notes | Behaviour changes for Java 7; no change for Java 6 | Later release |
| `ant-release-news.html` | Ant project news | "May 23, 2012 - Apache Ant 1.8.4 Released" | — |
| `junit-meta.xml` | Maven metadata for JUnit | 4.10 exists | No release date |
| `java6-sysreq.html` | Intended: Java 6 system requirements | **Nothing.** The page is the current JDK documentation home page | Not about Java 6 |
| `java6-relnotes.html` | Intended: Java 6 release notes | **Nothing.** A "Technical Difficulties" error page | — |
| `jep289.html`, `jep398.html` | Intended: JEPs that deprecated and removed the Applet API | **Nothing.** OpenJDK error pages (HTTP 403) | See below |

## Claims that are not verified

* **Java SE 6 release date, and the Java 6 workstation requirements.** No vendor page was readable.
* **Java 7u51 (January 2014) blocking unsigned applets by default**, and the Applet API being deprecated (JEP 289) and
  later removed (JEP 398). These were read on Wikipedia only; the OpenJDK pages returned 403. They explain why the
  project is labelled end-of-life and runs under `appletviewer`, but are not used by any code.
* **Tomcat 6.0.35 supported Java versions.** The JDK 6 it runs on here is a later Azul build. It started and
  served an HTTP request in a smoke test (see `docs/status.md`), which shows it works, not that it is supported.
* **Historical server OS and hardware sizing** are sample assumptions, not sourced facts.

## Inconsistencies in the requested profile

* Java applets run in the era 2000-2012. This build uses Apache Derby 10.8.2.2 (released 2011-10-24), Tomcat 6.0.35
  (2011-12-05) and Ant 1.8.4 (2012-05-23), so every pinned version is from the late part of the range. Versions
  from earlier in the range were not evaluated.
* The host is Windows 11, not a 2012 workstation. The JDK is Azul's Zulu build of OpenJDK 6, not Sun/Oracle's.
  The browser plug-in was not used. This is recorded in `docs/version-map.md` section 4.

## Design decisions that follow from the research

* An unsigned applet may only open connections back to the host it came from, so the server serves both the
  applet and the API from one origin (`/pinsure/applet/` and `/pinsure/api/`). No signed applet, no RMI and no
  direct JDBC from the client.
* The client holds no business rules and no database credentials. All checks run on the server.
* The shared package `com.pinsure.common` is the only code compiled into both the applet and the server.
