#!/usr/bin/env bash
# Compiles valid and invalid @Marz fields against the installed JARs, with and without the processor.
# Usage: check.sh maven|gradle <version>
set -euo pipefail
cd "$(dirname "$0")"
tool=$1
version=$2
log=target/$tool.log

# compile <valid|invalid> [on]
compile() {
    if [ "$tool" = maven ]; then
        mvn -B clean compile -Dmarz.version="$version" -Dsources="$1" ${2:+-Pprocessor}
    else
        gradle --no-daemon --console=plain clean compileJava -PmarzVersion="$version" -Psources="$1" ${2:+-Pprocessor}
    fi
}

fail() {
    cat "$log"
    echo "FAILED ($tool): $1"
    exit 1
}

# "clean" deletes target, so the log is written once the build has ended.
run() {
    local output status=0
    output=$(compile "$@" 2>&1) || status=$?
    mkdir -p target
    printf '%s\n' "$output" > "$log"
    return "$status"
}

run valid on || fail "valid fields must compile with the processor"
run invalid || fail "without the processor, the starter must not change what compiles"
if run invalid on; then fail "invalid fields must not compile with the processor"; fi
for message in \
    "@Marz field CheckoutSettings.checkoutEnabled must be volatile." \
    "Add 'volatile' before the field type." \
    "@Marz field CheckoutSettings.limit must not be static." \
    "@Marz field CheckoutSettings.region must not be final."; do
    grep -qF "$message" "$log" || fail "missing message: $message"
done
echo "OK ($tool): the packaged processor rejects invalid @Marz fields, only when it is enabled"
