@echo off
rem Makes a signed version package (V1.dtcpkg, V2.dtcpkg ...) from what is on this PC right now:
rem   the page (D:\Project\Software\Design to Cost.html), the backend program (built here), the database files.
rem Usage:   make-release.cmd V1 "Short name" "What changed"
rem Result:  D:\Project\Software\Releases\V1.dtcpkg   -> upload it on Admin > Software Update.
rem The first time it also makes your release key (private part stays in D:\Project\Software\ReleaseKeys - keep a copy!).
setlocal
cd /d "%~dp0"
if "%~1"=="" goto :usage
set "VER=%~1"
set "VNAME=%~2"
set "VNOTES=%~3"
if "%VNAME%"=="" set "VNAME=%VER%"
if not defined DTC_KEY_DIR set "DTC_KEY_DIR=D:\Project\Software\ReleaseKeys"
if not defined DTC_PAGE set "DTC_PAGE=D:\Project\Software\Design to Cost.html"
if not defined DTC_RELEASES set "DTC_RELEASES=D:\Project\Software\Releases"
if not exist "%DTC_PAGE%" ( echo The page was not found: %DTC_PAGE% & goto :fail )
call "%~dp0tools\find-java.cmd" || goto :fail
if not exist "%DTC_KEY_DIR%\release-private.pem" (
  echo Making your release key - one time only ...
  "%JAVA_HOME%\bin\java.exe" "%~dp0tools\ReleaseTool.java" keygen "%DTC_KEY_DIR%" || goto :fail
)
rem the public key goes INSIDE the program: that is how a server knows a package is really yours
copy /y "%DTC_KEY_DIR%\release-public.pem" "%~dp0src\main\resources\release-public.pem" >nul || goto :fail
call "%~dp0build.cmd" || goto :fail
if not exist "%DTC_RELEASES%" mkdir "%DTC_RELEASES%"
"%JAVA_HOME%\bin\java.exe" "%~dp0tools\ReleaseTool.java" pack --version "%VER%" --name "%VNAME%" --notes "%VNOTES%" --jar "%~dp0target\design-to-cost.jar" --html "%DTC_PAGE%" --db "%~dp0src\main\resources\db" --key "%DTC_KEY_DIR%\release-private.pem" --out "%DTC_RELEASES%\%VER%.dtcpkg" || goto :fail
"%JAVA_HOME%\bin\java.exe" "%~dp0tools\ReleaseTool.java" verify "%DTC_RELEASES%\%VER%.dtcpkg" "%DTC_KEY_DIR%\release-public.pem" || goto :fail
echo.
echo DONE. Version file: %DTC_RELEASES%\%VER%.dtcpkg
echo Next: open the software, Admin, Software Update, Upload new version file, Install.
exit /b 0
:usage
echo Usage:  make-release.cmd V1 "Short name" "What changed"
exit /b 1
:fail
echo.
echo MAKING THE VERSION FAILED - send a screenshot of this window.
exit /b 1
