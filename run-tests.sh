#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")" && pwd)"
BUILD_DIR="$ROOT_DIR/.build"

rm -rf "$BUILD_DIR"
mkdir -p "$BUILD_DIR/classes"

echo "Compiling Java 21 pattern implementations and tests (-Xlint:all -Werror)..."
find "$ROOT_DIR/code/src/main/java" "$ROOT_DIR/code/src/test/java" -name "*.java" > "$BUILD_DIR/sources.txt"
javac --release 21 -Xlint:all -Werror -d "$BUILD_DIR/classes" @"$BUILD_DIR/sources.txt"

echo "Running PatternsTest..."
java -cp "$BUILD_DIR/classes" dev.prodrescue.patterns.PatternsTest
