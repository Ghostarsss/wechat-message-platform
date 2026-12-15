@echo off
rem Run the backend on Windows. Set environment variables first,
rem see config\application-example.yml and README.md.
rem Uses the prebuilt jar shipped in the ZIP when present; otherwise builds.
setlocal
cd /d %~dp0..\backend
if exist wechat-message-platform-1.0.0.jar (
  java -jar wechat-message-platform-1.0.0.jar
  goto :eof
)
if not exist target\wechat-message-platform-1.0.0.jar (
  if exist mvnw.cmd (call mvnw.cmd -DskipTests package) else (call mvn -DskipTests package)
)
java -jar target\wechat-message-platform-1.0.0.jar
endlocal
