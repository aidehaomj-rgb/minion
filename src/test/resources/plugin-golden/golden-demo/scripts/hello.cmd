@echo off
rem golden: SessionStart sample hook - only appends a marker line in the data directory, prints nothing
if defined MINION_PLUGIN_DATA echo hook>> "%MINION_PLUGIN_DATA%\hook-ran.log"
