@echo off
rem Always rebuild from the checked-out source so a stale prebuilt JAR
rem cannot silently run after the user pulls newer code.
setlocal
cd /d "%~dp0..\backend"

echo [1/2] Building backend from current source...
if exist mvnw.cmd (
  call mvnw.cmd clean package -DskipTests
) else (
  call mvn clean package -DskipTests
)
if errorlevel 1 (
  echo.
  echo ERROR: Maven build failed. The previous JAR was NOT started.
  pause
  exit /b 1
)

if not exist "target\wechat-message-platform-1.0.0.jar" (
  echo ERROR: Build completed but target JAR was not found.
  pause
  exit /b 1
)

echo.
echo [2/2] Starting freshly built backend...
java -jar "target\wechat-message-platform-1.0.0.jar"
set "APP_EXIT=%ERRORLEVEL%"
endlocal & exit /b %APP_EXIT%
