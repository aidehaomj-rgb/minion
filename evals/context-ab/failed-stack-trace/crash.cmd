@echo off
rem Simulated failed start: print the crash report to stderr and exit non-zero (eval fixture)
type "%~dp0crash-report.txt" 1>&2
exit /b 1
