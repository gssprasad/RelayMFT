@echo off
cd /d "%~dp0"
java -Xmx256m -jar relay-agent.jar agent.properties
pause
