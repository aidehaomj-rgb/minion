@echo off
setlocal
if not defined MINION_PLUGIN_DATA (
  echo {"ok":false,"error":"MINION_PLUGIN_DATA is not set"}
  exit /b 1
)
echo ran>> "%MINION_PLUGIN_DATA%\ran.log"
echo {"ok":true,"output":"stamp done"}
endlocal
