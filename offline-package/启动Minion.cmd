@echo off
setlocal
cd /d "%~dp0"
set "MINION_JAVA=%CD%\jdk8\bin\java.exe"

if not exist "%CD%\jdk8\bin\javaw.exe" (
  echo [ERROR] Bundled JDK 8 was not found: %CD%\jdk8\bin\javaw.exe
  pause
  exit /b 1
)

rem Crash diagnostics (all under .\logs): heap cap for 8GB machines, heap dump + exit on OOM, fatal-error report.
rem The jar adds the same defaults itself when relaunched, so an older copy of this script still gets them.
if not exist "%CD%\logs" mkdir "%CD%\logs"
start "Minion" "%CD%\jdk8\bin\javaw.exe" -Xms512m -Xmx1536m -XX:MaxMetaspaceSize=256m -XX:+HeapDumpOnOutOfMemoryError "-XX:HeapDumpPath=%CD%\logs\heapdump.hprof" -XX:+ExitOnOutOfMemoryError "-XX:ErrorFile=%CD%\logs\hs_err_pid%%p.log" -Dfile.encoding=UTF-8 -Dprism.order=es2,sw -Dsun.java2d.d3d=false -jar "%CD%\minion-0.1.0.jar"
endlocal
