#!/usr/bin/env bash
# Run the backend. Configure via environment variables first,
# see config/application-example.yml and README.md.
# Uses the prebuilt jar shipped in the ZIP when present; otherwise builds.
set -euo pipefail
cd "$(dirname "$0")/../backend"
if [ -f wechat-message-platform-1.0.0.jar ]; then
  exec java -jar wechat-message-platform-1.0.0.jar
fi
JAR=target/wechat-message-platform-1.0.0.jar
if [ ! -f "$JAR" ]; then
  if [ -x ./mvnw ]; then ./mvnw -DskipTests package; else mvn -DskipTests package; fi
fi
exec java -jar "$JAR"
