#!/bin/sh
# Has Gradle generate the Kotlin sources Quay.Tizen.ktproj compiles beside the hand-written ones: the OpenAPI client,
# Room's code for the local database and, unless "data" is given, the Compose resource accessors and Schmäh's catalogue of the
# texts. Gradle also fetches Schmäh's SDK, which clrLib/Schmaeh compiles.
# The TV build compiles a copy of the client, adapted to .NET by adapt-sources.py, and clrLib/tests one of core/data's
# tests, by adapt-tests.py.
set -eu
cd "$(dirname "$0")/../../.."
set -- "${1:-all}"
tasks=":core:api:openApiGenerate :core:data:kspKotlinWasmJs"
if [ "$1" != data ]; then
  tasks="$tasks :core:ui:generateComposeResClass :core:ui:generateResourceAccessorsForCommonMain
    :core:ui:generateExpectResourceCollectorsForCommonMain :core:ui:generateActualResourceCollectorsForJvmMain
    :core:ui:generateSchmaehCatalog"
fi
# shellcheck disable=SC2086 # One argument per task.
./gradlew $tasks
python3 app/tizen/eng/adapt-sources.py
python3 app/tizen/eng/adapt-tests.py
if [ "$1" != data ]; then python3 app/tizen/eng/material-icons.py; fi
