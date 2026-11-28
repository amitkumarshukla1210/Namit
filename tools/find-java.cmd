@echo off
rem Finds Java 21 (Eclipse Temurin) and puts it first for THIS window only.
rem Windows settings are not changed, so Java 8 keeps working for other programs.
set "JDK21="
if defined DTC_JAVA_HOME if exist "%DTC_JAVA_HOME%\bin\java.exe" set "JDK21=%DTC_JAVA_HOME%"
if not defined JDK21 for /d %%D in ("%ProgramFiles%\Eclipse Adoptium\jdk-21*") do set "JDK21=%%~fD"
if not defined JDK21 goto :missing
set "JAVA_HOME=%JDK21%"
set "PATH=%JDK21%\bin;%PATH%"
exit /b 0
:missing
echo Java 21 was not found. Install it with:  winget install EclipseAdoptium.Temurin.21.JDK
exit /b 1
