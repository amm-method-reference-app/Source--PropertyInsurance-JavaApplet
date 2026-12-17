@echo off
setlocal
call "%~dp0env.cmd"
"%JAVA_HOME%\bin\java.exe" -cp "%DERBY_CP%" org.apache.derby.drda.NetworkServerControl shutdown -h 127.0.0.1 -p %DERBY_PORT%
exit /b %ERRORLEVEL%
