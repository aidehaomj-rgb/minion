@echo off
rem Wait about 70 seconds without needing console input (eval fixture)
ping -n 71 127.0.0.1 >nul
exit /b 0
