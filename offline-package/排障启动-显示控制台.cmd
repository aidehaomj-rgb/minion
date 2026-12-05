@echo off
setlocal
cd /d "%~dp0"
set "MINION_JAVA=%CD%\jdk8\bin\java.exe"

if not exist "%MINION_JAVA%" (
  echo [ERROR] Bundled JDK 8 was not found: %MINION_JAVA%
  pause
  exit /b 1
)

rem Same JVM options as the normal launcher (crash diagnostics under .\logs), but with a visible console.
if not exist "%CD%\logs" mkdir "%CD%\logs"
"%MINION_JAVA%" -Xms512m -Xmx1536m -XX:MaxMetaspaceSize=256m -XX:+HeapDumpOnOutOfMemoryError "-XX:HeapDumpPath=%CD%\logs\heapdump.hprof" -XX:+ExitOnOutOfMemoryError "-XX:ErrorFile=%CD%\logs\hs_err_pid%%p.log" -Dfile.encoding=UTF-8 -Dprism.order=es2,sw -Dsun.java2d.d3d=false -jar "%CD%\minion-0.1.0.jar"
echo.
echo Minion exited with code %ERRORLEVEL%.
pause
endlocal
