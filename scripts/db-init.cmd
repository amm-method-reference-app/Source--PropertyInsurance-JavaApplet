@echo off
setlocal
call "%~dp0env.cmd"
cd /d "%PROJECT_DIR%"
rem Creates the schema and reference data. Refuses a database that already has the application tables.
"%JAVA_HOME%\bin\java.exe" -cp "%TOOLS_CP%" com.pinsure.server.tools.DatabaseTool init "%PINSURE_CONFIG%"
exit /b %ERRORLEVEL%
