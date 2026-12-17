@echo off
rem Shared settings for the PropertyInsurance-JavaApplet scripts. Call it from another script; do not run it alone.
rem Defaults point at the toolchain folder next to this project. To use other installs, create
rem scripts\env.local.cmd (ignored by version control) and set JAVA_HOME, ANT_HOME, CATALINA_HOME,
rem DERBY_PORT or HTTP_PORT there. If you change a port, change db.url in config\pinsure.properties and
rem deploy\tomcat\server.xml to match (see docs\install-and-operate.md).
set "PROJECT_DIR=%~dp0.."
for %%I in ("%PROJECT_DIR%") do set "PROJECT_DIR=%%~fI"
set "TOOLCHAIN_DIR=%PROJECT_DIR%\..\_toolchains\javaapplet-2012"
for %%I in ("%TOOLCHAIN_DIR%") do set "TOOLCHAIN_DIR=%%~fI"

set "JAVA_HOME=%TOOLCHAIN_DIR%\jdk6\zulu6.22.0.3-jdk6.0.119-win_x64"
set "ANT_HOME=%TOOLCHAIN_DIR%\ant\apache-ant-1.8.4"
set "CATALINA_HOME=%TOOLCHAIN_DIR%\tomcat\apache-tomcat-6.0.35"
set "DERBY_PORT=1528"
set "HTTP_PORT=8080"
if exist "%~dp0env.local.cmd" call "%~dp0env.local.cmd"

set "CATALINA_BASE=%PROJECT_DIR%\data\tomcat"
set "DERBY_SYSTEM_HOME=%PROJECT_DIR%\data\derby"
set "PINSURE_CONFIG=%PROJECT_DIR%\config\pinsure.properties"
set "LIBS=%PROJECT_DIR%\lib"
set "DERBY_CP=%LIBS%\derby-10.8.2.2.jar;%LIBS%\derbynet-10.8.2.2.jar;%LIBS%\derbytools-10.8.2.2.jar"
set "TOOLS_CP=%PROJECT_DIR%\build\classes-common;%PROJECT_DIR%\build\classes-server;%LIBS%\servlet-api.jar;%LIBS%\derby-10.8.2.2.jar;%LIBS%\derbyclient-10.8.2.2.jar"
set "PATH=%JAVA_HOME%\bin;%ANT_HOME%\bin;%PATH%"
exit /b 0
