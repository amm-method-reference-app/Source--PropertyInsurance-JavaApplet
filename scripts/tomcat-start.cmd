@echo off
setlocal
call "%~dp0env.cmd"
if not exist "%PROJECT_DIR%\build\dist\pinsure.war" (echo build\dist\pinsure.war is missing. Run scripts\build.cmd webapp war first. & exit /b 1)
rem Tomcat runs from its own base folder under data\ so the shared install is never modified.
for %%D in ("%CATALINA_BASE%\conf" "%CATALINA_BASE%\logs" "%CATALINA_BASE%\temp" "%CATALINA_BASE%\work" "%CATALINA_BASE%\webapps") do if not exist %%D mkdir %%D
copy /Y "%CATALINA_HOME%\conf\web.xml" "%CATALINA_BASE%\conf\web.xml" >nul
copy /Y "%CATALINA_HOME%\conf\catalina.properties" "%CATALINA_BASE%\conf\catalina.properties" >nul
copy /Y "%CATALINA_HOME%\conf\logging.properties" "%CATALINA_BASE%\conf\logging.properties" >nul
copy /Y "%PROJECT_DIR%\deploy\tomcat\server.xml" "%CATALINA_BASE%\conf\server.xml" >nul
copy /Y "%PROJECT_DIR%\build\dist\pinsure.war" "%CATALINA_BASE%\webapps\pinsure.war" >nul
netstat -ano | findstr /R /C:":%HTTP_PORT% .*LISTENING" >nul
if not errorlevel 1 (echo Port %HTTP_PORT% is already listening. Is Tomcat already running? & exit /b 1)
echo Starting Tomcat 6 on 127.0.0.1:%HTTP_PORT%, CATALINA_BASE=%CATALINA_BASE%
call "%CATALINA_HOME%\bin\catalina.bat" start
exit /b %ERRORLEVEL%
