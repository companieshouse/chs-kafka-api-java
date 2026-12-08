#!/bin/bash

PORT=8080

# Virtual threads POC: opt-in diagnostics for detecting virtual thread pinning.
# Records a JFR file (includes jdk.VirtualThreadPinned events) and prints a stack trace
# whenever a pinned virtual thread blocks. Intended for test environments only.
DIAGNOSTIC_OPTS=""
if [ "${VIRTUAL_THREADS_PINNING_DIAGNOSTICS}" = "true" ]; then
  DIAGNOSTIC_OPTS="-XX:StartFlightRecording=filename=/tmp/virtual-threads.jfr,settings=profile,dumponexit=true -Djdk.tracePinnedThreads=short"
fi

# DIAGNOSTIC_OPTS is intentionally unquoted so it splits into separate JVM arguments.
exec java ${DIAGNOSTIC_OPTS} -jar -Dserver.port="${PORT}" -XX:MaxRAMPercentage=80 "chs-kafka-api-java.jar"
