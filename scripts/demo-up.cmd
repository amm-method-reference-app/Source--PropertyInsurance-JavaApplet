@echo off
rem One command for a fresh demo: check tools, start Derby, verify the database, start Tomcat.
rem Database creation and seeding are separate steps (db-init.cmd, db-seed.cmd) so that they are never repeated by accident.
setlocal
call "%~dp0env.cmd"
call "%~dp0check-env.cmd" || exit /b 1
call "%~dp0derby-start.cmd" || exit /b 1
call "%~dp0db-verify.cmd" || (echo Database is not ready. Run scripts\db-init.cmd once. & exit /b 1)
call "%~dp0tomcat-start.cmd" || exit /b 1
echo Open http://127.0.0.1:%HTTP_PORT%/pinsure/applet/PinsureApplet.html with appletviewer or a JRE 6 browser plug-in.
exit /b 0
