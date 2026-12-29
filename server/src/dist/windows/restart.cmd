@echo off
setlocal DisableDelayedExpansion
set "JAVA_CMD=java.exe"
if defined JAVA_HOME set "JAVA_CMD=%JAVA_HOME%\bin\java.exe"
"%JAVA_CMD%" -jar "%~dp0..\lib\kkrepo-launcher.jar" restart
exit /b %ERRORLEVEL%
