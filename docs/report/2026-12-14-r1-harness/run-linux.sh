#!/usr/bin/env bash
set -euo pipefail

if [[ $# -lt 2 || $# -gt 4 ]]; then
    echo "Usage: $0 <path-to-libPZPathFind64.so> <merge|control> [rebuilds=2000] [report_every=200]"
    exit 2
fi

SO_PATH="$1"
MODE="$2"
REBUILDS="${3:-2000}"
REPORT_EVERY="${4:-200}"

JAVA_BIN="${JAVA:-$(command -v java)}"
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
JAR_PATH="${SCRIPT_DIR}/r1harness.jar"

if [[ ! -x "${JAVA_BIN}" ]]; then
    echo "ERROR: JAVA not executable: ${JAVA_BIN}"
    exit 2
fi
if [[ ! -f "${JAR_PATH}" ]]; then
    echo "ERROR: r1harness.jar not found next to script: ${JAR_PATH}"
    exit 2
fi

exec "${JAVA_BIN}" \
    --enable-native-access=ALL-UNNAMED \
    -Xmx512m \
    -jar "${JAR_PATH}" \
    "${SO_PATH}" "${MODE}" "${REBUILDS}" "${REPORT_EVERY}"
