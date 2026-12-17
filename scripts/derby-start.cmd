@echo off
setlocal
call "%~dp0env.cmd"
if not exist "%DERBY_SYSTEM_HOME%" mkdir "%DERBY_SYSTEM_HOME%"
netstat -ano | findstr /R /C:":%DERBY_PORT% .*LISTENING" >nul
if not errorlevel 1 (echo Port %DERBY_PORT% is already listening. Is Derby already running? & exit /b 1)
cd /d "%PROJECT_DIR%"
echo Starting Derby Network Server on 127.0.0.1:%DERBY_PORT% (system home %DERBY_SYSTEM_HOME%)
rem -h 127.0.0.1 keeps the listener on loopback. Authentication is off in this demo; see docs\install-and-operate.md.
start "pinsure-derby" /MIN "%JAVA_HOME%\bin\java.exe" -Dderby.system.home="%DERBY_SYSTEM_HOME%" -Dderby.stream.error.file="%DERBY_SYSTEM_HOME%\derby.log" -cp "%DERBY_CP%" org.apache.derby.drda.NetworkServerControl start -h 127.0.0.1 -p %DERBY_PORT%
set /a TRIES=0
:wait
"%JAVA_HOME%\bin\java.exe" -cp "%DERBY_CP%" org.apache.derby.drda.NetworkServerControl ping -h 127.0.0.1 -p %DERBY_PORT% >nul 2>&1
if not errorlevel 1 (echo Derby is answering on 127.0.0.1:%DERBY_PORT% & exit /b 0)
set /a TRIES+=1
if %TRIES% GEQ 20 (echo Derby did not answer after 20 tries. See %DERBY_SYSTEM_HOME%\derby.log & exit /b 1)
ping -n 2 127.0.0.1 >nul
goto wait
