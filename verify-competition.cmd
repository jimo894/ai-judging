@echo off
cd /d "%~dp0"
node frontend\competition\run.mjs --verify
set "rc=%errorlevel%"
pause
exit /b %rc%
