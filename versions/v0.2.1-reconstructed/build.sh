#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
mkdir -p build/classes
CP=$(printf '%s:' lib/*.jar)
if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/javac" ]; then "$JAVA_HOME/bin/javac" -source 8 -target 8 -encoding UTF-8 -cp "$CP" -d build/classes src/main/java/*.java
elif command -v javac >/dev/null; then javac -source 8 -target 8 -encoding UTF-8 -cp "$CP" -d build/classes src/main/java/*.java
else java -m jdk.compiler/com.sun.tools.javac.Main -source 8 -target 8 -encoding UTF-8 -cp "$CP" -d build/classes src/main/java/*.java; fi
python3 build.py
