@echo off
setlocal
call "%~dp0env.cmd"
cd /d "%PROJECT_DIR%"
rem Default target "all" compiles, runs every JUnit test, builds the war and counts lines. Pass a target to run just that.
if "%~1"=="" (call ant -noinput all) else (call ant -noinput %*)
exit /b %ERRORLEVEL%
