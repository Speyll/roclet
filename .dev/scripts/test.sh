#!/usr/bin/env bash
# Run the JVM unit tests and Android lint with the isolated .dev toolchain.
# Lint reports known pre-existing errors, so its exit status is shown but not fatal
# unless LINT_FATAL=1 is set.
set -euo pipefail

ROCLET_ROOT="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd -P)"
# shellcheck source=env.sh
. "$ROCLET_ROOT/.dev/scripts/env.sh"
cd "$ROCLET_ROOT"

./gradlew :app:testDebugUnitTest --console=plain

set +e
./gradlew :app:lintDebug --console=plain
lint_rc=$?
set -e
if [ "$lint_rc" -ne 0 ]; then
    echo "Lint exited with status $lint_rc. Report: app/build/reports/lint-results-debug.html" >&2
    if [ "${LINT_FATAL:-0}" = 1 ]; then
        exit "$lint_rc"
    fi
fi
