@echo off
setlocal
call "%~dp0env.cmd"
cd /d "%PROJECT_DIR%"
"%JAVA_HOME%\bin\java.exe" -cp "%TOOLS_CP%" com.pinsure.server.tools.DatabaseTool verify "%PINSURE_CONFIG%"
exit /b %ERRORLEVEL%
