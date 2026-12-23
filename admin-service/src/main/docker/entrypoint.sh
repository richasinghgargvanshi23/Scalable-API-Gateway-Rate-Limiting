#!/usr/bin/env bash
# admin-service container entrypoint (Phase 11).
#
# admin-service reads BOOTSTRAP_ADMIN_USERNAME and BOOTSTRAP_ADMIN_PASSWORD only from operating-system environment
# variables (Phase 4 design). In Docker Compose they are secret files, so this script exports them from
# /run/secrets before it replaces itself with java (exec: java becomes PID 1 and receives SIGTERM directly).
#
#   both files present  -> each must be a readable, non-empty regular file; both are exported
#   exactly one present -> refused
#   neither present     -> start without them; admin-service itself then refuses to start if no administrator
#                          exists yet (unchanged bootstrap behaviour)
#
# "Not present" also covers an empty directory: Docker Compose mounts an empty directory in place of a secret whose
# source file does not exist. Values are never printed; messages name only the file and the broken rule.
set -euo pipefail

readonly SECRETS_DIR=/run/secrets
readonly VARIABLES=(BOOTSTRAP_ADMIN_USERNAME BOOTSTRAP_ADMIN_PASSWORD)

fail() {
    echo "admin-service entrypoint: $*" >&2
    exit 64
}

# 0 if the secret was provided, 1 if it was not (missing, or Docker's empty placeholder directory).
provided() {
    local path="$SECRETS_DIR/$1"
    if [[ ! -e $path && ! -L $path ]]; then
        return 1
    fi
    if [[ -d $path && ! -L $path ]] && [[ -z $(ls -A "$path" 2>/dev/null) ]]; then
        return 1
    fi
    return 0
}

present=()
for name in "${VARIABLES[@]}"; do
    if provided "$name"; then
        present+=("$name")
    fi
done

if (( ${#present[@]} == 1 )); then
    fail "only ${present[0]} is present in $SECRETS_DIR; provide both bootstrap secret files or neither"
fi

if (( ${#present[@]} == 2 )); then
    for name in "${VARIABLES[@]}"; do
        path="$SECRETS_DIR/$name"
        [[ -n ${!name:-} ]] && fail "$name is set both as an environment variable and as a secret file; use one"
        [[ -f $path ]] || fail "$path is not a regular file"
        [[ -r $path ]] || fail "$path is not readable by uid $(id -u)"
        value=$(<"$path") || fail "$path could not be read"
        value=${value%$'\r'}
        [[ -n ${value//[[:space:]]/} ]] || fail "$path is empty"
        export "$name=$value"
    done
    unset value
    echo "admin-service entrypoint: bootstrap administrator credentials loaded from secret files" >&2
fi

# Same JVM options as the other images: container-aware heap, exit on OutOfMemoryError, UTC.
exec java -XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError -Duser.timezone=UTC -jar /opt/app/application.jar "$@"
