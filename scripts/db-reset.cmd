@echo off
setlocal
call "%~dp0env.cmd"
cd /d "%PROJECT_DIR%"
rem Deletes every row in the DEMO database after you type the confirmation phrase, then reloads reference data.
rem The tool refuses any database that does not carry the exact demo marker or is not local.
"%JAVA_HOME%\bin\java.exe" -cp "%TOOLS_CP%" com.pinsure.server.tools.DatabaseTool reset "%PINSURE_CONFIG%"
exit /b %ERRORLEVEL%
