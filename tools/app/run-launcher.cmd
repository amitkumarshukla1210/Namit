@echo off
rem Runs the Design to Cost Launcher: it starts the current version of the server, restarts it if it stops,
rem and installs a new version (with database backup and automatic go-back) when Admin > Software Update asks.
rem This file is started by the Windows task "Design to Cost App".
setlocal
cd /d "%~dp0"
if not exist logs mkdir logs
set "JDK21="
for /d %%D in ("%ProgramFiles%\Eclipse Adoptium\jdk-21*") do set "JDK21=%%~fD"
if defined DTC_JAVA_HOME if exist "%DTC_JAVA_HOME%\bin\java.exe" set "JDK21=%DTC_JAVA_HOME%"
if not defined JDK21 (
  echo %date% %time% Java 21 was not found. Install it with: winget install EclipseAdoptium.Temurin.21.JDK >> "%~dp0logs\launcher-start.log"
  exit /b 1
)
"%JDK21%\bin\java.exe" "%~dp0Launcher.java" "%~dp0." >> "%~dp0logs\launcher-console.log" 2>&1
