@echo off
setlocal
if "%BROKER%"=="" set BROKER=127.0.0.1:9091
if "%TOKEN%"=="" set TOKEN=notice123
if "%TOPIC%"=="" set TOPIC=notice/#
..\target\release\notice-cli listen --broker=%BROKER% --token=%TOKEN% --topic=%TOPIC% %*
