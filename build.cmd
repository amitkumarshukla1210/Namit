@echo off
rem Builds target\design-to-cost.jar. First run downloads Maven and the
rem Spring Boot libraries (a few minutes); later runs take seconds.
setlocal
cd /d "%~dp0"
call "%~dp0tools\find-java.cmd" || goto :fail
set "MVN_CMD=%USERPROFILE%\.m2\dtc-maven\apache-maven-3.9.11\bin\mvn.cmd"
if exist "%MVN_CMD%" goto :build
echo Downloading Maven - one time only ...
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0tools\get-maven.ps1" || goto :fail
:build
echo Building with Java at %JAVA_HOME% ...
call "%MVN_CMD%" -B -ntp package -DskipTests || goto :fail
echo.
echo BUILD OK: %~dp0target\design-to-cost.jar
exit /b 0
:fail
echo.
echo BUILD FAILED - send a screenshot of this window.
exit /b 1
