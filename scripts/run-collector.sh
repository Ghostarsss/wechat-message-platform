#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../collector"
mvn -q -DskipTests package
exec java -jar target/app/wechat-collector.jar --console collector.properties
