@echo off
setlocal
call "%~dp0env.cmd"
call "%~dp0tomcat-stop.cmd"
call "%~dp0derby-stop.cmd"
exit /b 0
