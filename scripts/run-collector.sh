#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../collector"
mkdir -p classes
javac -d classes src/CollectorClient.java
exec java -cp classes CollectorClient collector.properties
