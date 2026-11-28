@echo off
rem Starts the Spring Boot backend on http://localhost:8080 .
rem The Node backend on port 4000 keeps running; both use the same database.
setlocal
cd /d "%~dp0"
call "%~dp0tools\find-java.cmd" || goto :fail
if exist "target\design-to-cost.jar" goto :run
call "%~dp0build.cmd" || goto :fail
:run
title Design to Cost - Spring Boot - port 8080
"%JAVA_HOME%\bin\java.exe" -jar "target\design-to-cost.jar"
echo.
echo The server stopped.
pause
exit /b 0
:fail
pause
exit /b 1
