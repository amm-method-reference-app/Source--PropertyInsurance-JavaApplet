@echo off
setlocal
call "%~dp0env.cmd"
cd /d "%PROJECT_DIR%"
rem Usage: run-batch.cmd [JOB|ALL]   JOB is RENEWAL, EXPIRATION, FRAUD_SCORING, PAYMENT, RESERVE_REVIEW or REINSURANCE.
set "JOB=%~1"
if "%JOB%"=="" set "JOB=ALL"
"%JAVA_HOME%\bin\java.exe" -cp "%TOOLS_CP%" com.pinsure.server.tools.BatchMain %JOB% "%PINSURE_CONFIG%"
exit /b %ERRORLEVEL%
