@echo off
rem Puts a database backup back by hand (only needed if an update failed AND the automatic go-back failed).
rem Usage:  restore-backup.cmd pre-V2_2026-10-24_1130.backup      (run without a name to list the backups)
rem The server must be stopped (stop the Windows task "Design to Cost App" first - the hold file keeps it stopped anyway).
setlocal
cd /d "%~dp0"
set "JDK21="
for /d %%D in ("%ProgramFiles%\Eclipse Adoptium\jdk-21*") do set "JDK21=%%~fD"
if defined DTC_JAVA_HOME if exist "%DTC_JAVA_HOME%\bin\java.exe" set "JDK21=%DTC_JAVA_HOME%"
if not defined JDK21 ( echo Java 21 was not found. & exit /b 1 )
"%JDK21%\bin\java.exe" "%~dp0Launcher.java" "%~dp0." restore %1
pause
