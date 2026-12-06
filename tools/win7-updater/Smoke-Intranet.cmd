@echo off
setlocal EnableExtensions DisableDelayedExpansion
cd /d "%~dp0"

rem Minion smoke test against the real (intranet) model.
rem   Smoke-Intranet.cmd              -> bundled suite "intranet-smoke", report in smoke-report
rem   Smoke-Intranet.cmd bench        -> bundled suite "offline-bench", report in bench-report
rem   Smoke-Intranet.cmd bench OUT    -> same, report directory OUT
rem   Smoke-Intranet.cmd bench OUT BASELINE_RESULTS_JSON
rem                                      compare with an earlier run (pass/fail, duration, tokens)
rem   Smoke-Intranet.cmd stable       -> offline-bench x 3, stability report in quality-report
rem   Smoke-Intranet.cmd stable OUT BASELINE_RESULTS_JSON
rem                                      compare stable pass/fail with an earlier report
rem
rem Put this file into the Minion installation directory (next to minion-0.1.0.jar and jdk8).
rem The model configured as default in the Minion GUI is used. Each case runs unattended in a
rem copy of its own fixture directory; nothing outside the report directory is modified.

set "SUITE=intranet-smoke"
set "OUT=smoke-report"
set "REPEAT_ARG="
if /i "%~1"=="bench" (
  set "SUITE=offline-bench"
  set "OUT=bench-report"
)
if /i "%~1"=="stable" (
  set "SUITE=offline-bench"
  set "OUT=quality-report"
  set "REPEAT_ARG=--repeat 3"
)
if not "%~2"=="" set "OUT=%~2"

set "JAVA=%CD%\jdk8\bin\java.exe"
if not exist "%JAVA%" (
  echo [ERROR] Bundled JDK 8 was not found: %JAVA%
  pause
  exit /b 1
)
set "JAR=%CD%\minion-0.1.0.jar"
if not exist "%JAR%" (
  echo [ERROR] minion-0.1.0.jar was not found next to this script.
  pause
  exit /b 1
)
if not exist "%CD%\model.json" echo [WARN] model.json not found: configure a model in the Minion GUI first.

echo Suite   : %SUITE%
echo Report  : %CD%\%OUT%
if defined REPEAT_ARG echo Repeat  : %REPEAT_ARG%
echo.
if "%~3"=="" (
  "%JAVA%" -jar "%JAR%" eval --suite %SUITE% --run --probe %REPEAT_ARG% --out "%OUT%"
) else (
  if not exist "%~3" (
    echo [ERROR] baseline results file not found: %~3
    pause
    exit /b 1
  )
  echo Baseline: %~3
  "%JAVA%" -jar "%JAR%" eval --suite %SUITE% --run --probe %REPEAT_ARG% --out "%OUT%" --baseline "%~3"
)
set "RC=%ERRORLEVEL%"
echo.
echo Exit code %RC%  (0 = every configured run passed, 1 = at least one case failed or the run could not start)
echo Open %OUT%\summary.md for the report. Stable mode keeps each raw run under run-N.
pause
exit /b %RC%
