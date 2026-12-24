@echo off
rem Run the collector from source. Requires JDK 21 and Maven.
rem Normal users should start the packaged WechatCollector.exe instead.
setlocal
cd /d %~dp0..\collector
call mvn -q -DskipTests package || exit /b 1
java -jar target\app\wechat-collector.jar --console collector.properties
endlocal
