@echo off
setlocal
if "%~1"=="--help" goto :help
if "%~1"=="-h" goto :help
if "%~1"=="/?" goto :help

powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0run-win7-cua-bench.ps1" %*
exit /b %ERRORLEVEL%

:help
echo Minion P0-B Win7 SP1 field acceptance runner (PowerShell 2.0+ / JDK8 / offline Maven).
echo Usage: tools\run-win7-cua-bench.bat [ps1 args]
echo   -OutputDir ^<dir^>          Report output directory (default target\win7-field)
echo   -Chrome109Path ^<exe^>      Run loopback headless Chrome 109 browser regression + bench
echo   -MavenCmd ^<mvn.cmd^>       Offline Maven executable (or set MAVEN_HOME)
echo   -MavenRepo ^<repo dir^>     Offline -Dmaven.repo.local repository directory
echo   -JavaHome ^<jdk8 dir^>      JDK 8 home (or set JAVA_HOME)
echo   -Iterations ^<n^>          Notepad background UIA write iterations (default 100)
echo   -SkipElevatedWindow        Do not launch elevated Notepad (UIPI case recorded NOT_RUN)
echo   -DesktopOnly               Skip Chrome browser bench
echo Full help: powershell.exe -NoProfile -Command "Get-Help '%~dp0run-win7-cua-bench.ps1' -Full"
exit /b 0
