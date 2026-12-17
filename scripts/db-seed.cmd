@echo off
setlocal
call "%~dp0env.cmd"
cd /d "%PROJECT_DIR%"
rem Loads synthetic demo data. Refuses a database that already holds customers, policies or users.
rem Demo passwords are generated now and written to data\demo-credentials.txt (ignored by version control).
"%JAVA_HOME%\bin\java.exe" -cp "%TOOLS_CP%" com.pinsure.server.tools.DemoSeeder seed "%PINSURE_CONFIG%"
exit /b %ERRORLEVEL%
