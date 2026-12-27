@echo off
cd /d "%~dp0"
node frontend\competition\run.mjs --live
set "rc=%errorlevel%"
if not "%rc%"=="0" pause
exit /b %rc%
