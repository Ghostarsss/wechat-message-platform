@echo off
rem Standalone collector on the Windows host next to WeRC.
rem Requires JDK 17+ and collector\collector.properties (see config example).
setlocal
cd /d %~dp0..\collector
if not exist classes mkdir classes
javac -d classes src\CollectorClient.java || exit /b 1
java -cp classes CollectorClient collector.properties
endlocal
