#!/bin/sh
# Has Gradle generate the Kotlin sources Quay.Tizen.ktproj compiles beside the hand-written ones: the OpenAPI client,
# the SQLDelight database and, unless "data" is given, the Compose resource accessors.
set -eu
cd "$(dirname "$0")/../../.."
set -- "${1:-all}"
tasks=":core:api:openApiGenerate :core:data:generateCommonMainQuayDatabaseInterface"
if [ "$1" != data ]; then
  tasks="$tasks :core:ui:generateComposeResClass :core:ui:generateResourceAccessorsForCommonMain
    :core:ui:generateExpectResourceCollectorsForCommonMain :core:ui:generateActualResourceCollectorsForJvmMain"
fi
# shellcheck disable=SC2086 # One argument per task.
./gradlew $tasks
