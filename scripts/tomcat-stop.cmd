@echo off
setlocal
call "%~dp0env.cmd"
call "%CATALINA_HOME%\bin\catalina.bat" stop 20
exit /b %ERRORLEVEL%
