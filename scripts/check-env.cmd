@echo off
setlocal
call "%~dp0env.cmd"
set FAIL=0
echo PropertyInsurance-JavaApplet environment check (loopback only, nothing is changed)
echo Project : %PROJECT_DIR%

if exist "%JAVA_HOME%\bin\javac.exe" (echo [ OK ] JDK 6 javac) else (echo [FAIL] JDK 6 javac not found & set FAIL=1)
if exist "%JAVA_HOME%\bin\appletviewer.exe" (echo [ OK ] appletviewer) else (echo [FAIL] appletviewer not found & set FAIL=1)
if exist "%ANT_HOME%\bin\ant.bat" (echo [ OK ] Ant 1.8.4) else (echo [FAIL] Ant not found & set FAIL=1)
if exist "%CATALINA_HOME%\bin\catalina.bat" (echo [ OK ] Tomcat 6 catalina) else (echo [FAIL] Tomcat not found & set FAIL=1)
if exist "%LIBS%\derby-10.8.2.2.jar" (echo [ OK ] Derby engine jar) else (echo [FAIL] Derby engine jar not found & set FAIL=1)
if exist "%LIBS%\derbynet-10.8.2.2.jar" (echo [ OK ] Derby network jar) else (echo [FAIL] Derby network jar not found & set FAIL=1)
if exist "%LIBS%\derbyclient-10.8.2.2.jar" (echo [ OK ] Derby client jar) else (echo [FAIL] Derby client jar not found & set FAIL=1)
if exist "%LIBS%\derbytools-10.8.2.2.jar" (echo [ OK ] Derby tools jar) else (echo [FAIL] Derby tools jar not found & set FAIL=1)
if exist "%LIBS%\junit-4.10.jar" (echo [ OK ] JUnit 4.10 jar) else (echo [FAIL] JUnit jar not found & set FAIL=1)
if exist "%LIBS%\servlet-api.jar" (echo [ OK ] Servlet API jar) else (echo [FAIL] Servlet API jar not found & set FAIL=1)
if exist "%PINSURE_CONFIG%" (echo [ OK ] Config file) else (echo [FAIL] Config file not found & set FAIL=1)

"%JAVA_HOME%\bin\java.exe" -version 2>&1 | findstr /C:"1.6.0" >nul
if errorlevel 1 (echo [WARN] java is not 1.6.0) else (echo [ OK ] java reports 1.6.0)

netstat -ano | findstr /R /C:":1528 .*LISTENING" >nul
if errorlevel 1 (echo [ OK ] Derby port 1528 is free) else (echo [INFO] port 1528 is in use)
netstat -ano | findstr /R /C:":8080 .*LISTENING" >nul
if errorlevel 1 (echo [ OK ] HTTP port 8080 is free) else (echo [INFO] port 8080 is in use)

if exist "%PROJECT_DIR%\build\classes-server" (echo [ OK ] compiled classes found in build) else (echo [INFO] not built yet)
if exist "%PROJECT_DIR%\data\derby\pinsuredb" (echo [ OK ] database folder exists) else (echo [INFO] no database yet)

if "%FAIL%"=="1" (echo RESULT: problems found & exit /b 1)
echo RESULT: all required tools found
exit /b 0
