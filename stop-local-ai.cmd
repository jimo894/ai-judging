@echo off
cd /d "%~dp0"
if exist logs\ (echo stop>logs\stop-local-ai.request)
