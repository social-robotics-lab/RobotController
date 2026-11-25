#!/bin/sh
# Run this independently trusted copy, before extracting or starting a candidate.
set -eu
LC_ALL=C
export LC_ALL
umask 077

fail() { printf '%s\n' "FAIL $*" >&2; exit 1; }
valid_sha() {
    [ "${#1}" -eq 64 ] || return 1
    case "$1" in *[!0123456789abcdef]*) return 1;; esac
}
valid_commit() {
    [ "${#1}" -eq 40 ] || return 1
    case "$1" in *[!0123456789abcdef]*) return 1;; esac
}
hash_file() {
    [ -f "$1" ] && [ ! -L "$1" ] || fail "not a plain file: $1"
    if command -v sha256sum >/dev/null 2>&1; then
        out=$(sha256sum < "$1") || fail 'sha256sum failed'
        digest=${out%% *}
        { [ "$out" = "$digest  -" ] || [ "$out" = "$digest *-" ]; } || fail 'unexpected sha256sum output'
    elif command -v shasum >/dev/null 2>&1; then
        out=$(shasum -a 256 < "$1") || fail 'shasum failed'
        digest=${out%% *}
        { [ "$out" = "$digest  -" ] || [ "$out" = "$digest *-" ]; } || fail 'unexpected shasum output'
    elif command -v openssl >/dev/null 2>&1; then
        out=$(openssl dgst -sha256 < "$1") || fail 'openssl failed'
        digest=${out##* }
        case "$out" in
            "SHA256(stdin)= $digest"|"SHA2-256(stdin)= $digest"|"(stdin)= $digest") ;;
            *) fail 'unexpected openssl output';;
        esac
    else
        fail 'a SHA-256 tool is required'
    fi
    valid_sha "$digest" || fail 'malformed SHA-256 digest'
    printf '%s\n' "$digest"
}
check_hash() {
    [ "$(hash_file "$2")" = "$1" ] || fail "hash mismatch: $2"
}
field() {
    IFS= read -r row || fail "missing record field $1"
    case "$row" in "$1="*) printf '%s\n' "${row#*=}";; *) fail "bad record field $1";; esac
}
entry_file() {
    case "$1" in /*) printf '%s\n' "$1";; *) printf './%s\n' "$1";; esac
}

if [ "$#" -lt 4 ]; then
    fail 'usage: verify_action_v2_candidate.sh RECORD RECORD_SHA256 [--allow-test-only] --archive TAR | --deployment DIR --settings-sha256 HASH'
fi
record=$(entry_file "$1")
record_sha=$2
shift 2
test_only=false
if [ "$1" = '--allow-test-only' ]; then test_only=true; shift; fi
[ "$#" -ge 2 ] || fail 'missing mode or path'
mode=$1
target=$(entry_file "$2")
shift 2
case "$mode" in
    --archive) [ "$#" -eq 0 ] || fail 'unexpected archive arguments';;
    --deployment)
        [ "$#" -eq 2 ] && [ "$1" = '--settings-sha256' ] && valid_sha "$2" || fail 'supply the approved settings SHA-256'
        settings_sha=$2;;
    *) fail 'unknown mode';;
esac
valid_sha "$record_sha" || fail 'invalid approved record SHA-256'
check_hash "$record_sha" "$record"

tmp=$(mktemp -d) || fail 'cannot create temporary directory'
trap 'rm -rf -- "$tmp"' EXIT
trap 'exit 1' HUP INT TERM
# The external record has a fixed prefix, then the same per-file lines as the internal manifest.
exec 3< "$record"
status=$(field status <&3) || fail 'missing status'
case "$status" in
    OFFLINE_VERIFIED_CANDIDATE) [ "$test_only" = false ] || fail 'unexpected test-only override';;
    TEST_ONLY) [ "$test_only" = true ] || fail 'explicit test-only permission required';;
    *) fail 'invalid record status';;
esac
commit=$(field commit <&3) || fail 'missing commit'
policy=$(field policy_sha256 <&3) || fail 'missing policy hash'
archive_sha=$(field archive_sha256 <&3) || fail 'missing archive hash'
manifest_sha=$(field manifest_sha256 <&3) || fail 'missing manifest hash'
jar_sha=$(field jar_sha256 <&3) || fail 'missing JAR hash'
p7=$(field p7 <&3) || fail 'missing P7 status'
valid_commit "$commit" && valid_sha "$policy" && valid_sha "$archive_sha" &&
    valid_sha "$manifest_sha" && valid_sha "$jar_sha" && [ "$p7" = NOT_RUN ] || fail 'invalid record values'
cat <&3 > "$tmp/external-manifest" || fail 'cannot read approved inventory'
exec 3<&-

cat > "$tmp/payload-paths" <<'PATHS'
LICENSE
README.md
RobotController.jar
System.properties.example
dependencies.sha256
docs/action-v2-build.md
docs/action-v2-operations.md
docs/action-v2-p7-acceptance.md
docs/action-v2-protocol.md
native/librobotcontroller_alsa.so
verify_action_v2_candidate.sh
PATHS
cat > "$tmp/dependency-paths" <<'PATHS'
lib/core-2.2.jar
lib/gson-2.8.5.jar
lib/javase-2.2.jar
lib/jna-4.1.0.jar
lib/json-20180813.jar
lib/sotalib.jar
PATHS

validate_manifest() {
    : > "$tmp/current-paths"
    line=
    while IFS= read -r line; do
        digest=${line%% *}
        valid_sha "$digest" || fail 'manifest contains malformed hash'
        case "$line" in "$digest  "*) name=${line#"$digest  "};; *) fail 'malformed manifest delimiter';; esac
        case "$name" in ''|*[!a-zA-Z0-9_./-]*) fail 'unsafe manifest path';; esac
        grep -Fx "$name" "$2" >/dev/null || fail "unexpected manifest path: $name"
        printf '%s\n' "$name" >> "$tmp/current-paths"
    done < "$1"
    [ -z "$line" ] || fail 'manifest must end in LF'
    sort "$tmp/current-paths" > "$tmp/current-sorted" || fail 'cannot sort manifest'
    cmp -s "$tmp/current-sorted" "$2" || fail 'manifest inventory is incomplete or contains duplicates'
}
validate_manifest "$tmp/external-manifest" "$tmp/payload-paths"
check_hash "$manifest_sha" "$tmp/external-manifest"
grep -Fx "$jar_sha  RobotController.jar" "$tmp/external-manifest" >/dev/null || fail 'JAR record mismatch'

if [ "$mode" = '--archive' ]; then
    unset TAR_OPTIONS
    check_hash "$archive_sha" "$target"
    {
        printf '%s\n' RobotController/ RobotController/docs/ RobotController/lib/ RobotController/native/
        printf '%s\n' RobotController/payload.sha256
        while IFS= read -r name; do printf 'RobotController/%s\n' "$name"; done < "$tmp/payload-paths"
    } > "$tmp/expected"
    tar -tzf "$target" > "$tmp/names" || fail 'cannot enumerate archive'
    sort "$tmp/names" > "$tmp/names-sorted" || fail 'cannot sort archive paths'
    sort "$tmp/expected" > "$tmp/expected-sorted" || fail 'cannot sort expected paths'
    cmp -s "$tmp/names-sorted" "$tmp/expected-sorted" || fail 'unexpected, missing or duplicate archive member'
    tar -tvzf "$target" > "$tmp/types" || fail 'cannot enumerate archive types'
    exec 4< "$tmp/types"
    while IFS= read -r name; do
        IFS= read -r detail <&4 || fail 'missing archive member type'
        case "$name" in
            */) case "$detail" in d*) ;; *) fail 'unsafe directory type';; esac;;
            *) case "$detail" in -*) ;; *) fail 'unsafe archive member type';; esac;;
        esac
    done < "$tmp/names"
    if IFS= read -r detail <&4; then fail 'extra archive type'; fi
    exec 4<&-
    tar -xOzf "$target" RobotController/payload.sha256 > "$tmp/member" || fail 'cannot read internal manifest'
    check_hash "$manifest_sha" "$tmp/member"
    line=
    while IFS= read -r line; do
        digest=${line%% *}
        name=${line#"$digest  "}
        tar -xOzf "$target" "RobotController/$name" > "$tmp/member" || fail "cannot read $name"
        check_hash "$digest" "$tmp/member"
        if [ "$name" = dependencies.sha256 ]; then validate_manifest "$tmp/member" "$tmp/dependency-paths"; fi
    done < "$tmp/external-manifest"
    check_hash "$archive_sha" "$target"
    printf '%s\n' "PASS $status ARCHIVE P7=NOT_RUN"
else
    [ -d "$target" ] && [ ! -L "$target" ] || fail 'deployment root is not a plain directory'
    (
        cd "$target" || fail 'cannot enter deployment'
        find . ! -type f ! -type d -print > "$tmp/nonplain" || fail 'cannot enumerate deployment types'
        [ ! -s "$tmp/nonplain" ] || fail 'deployment contains a link or special entry'
        find . -print > "$tmp/deployed" || fail 'cannot enumerate deployment'
        {
            printf '%s\n' . ./lib ./docs ./native ./System.properties ./payload.sha256
            sed 's|^|./|' "$tmp/payload-paths" "$tmp/dependency-paths"
        } > "$tmp/expected"
        sort "$tmp/deployed" > "$tmp/names-sorted" || fail 'cannot sort deployed paths'
        sort "$tmp/expected" > "$tmp/expected-sorted" || fail 'cannot sort expected paths'
        cmp -s "$tmp/names-sorted" "$tmp/expected-sorted" || fail 'deployment path set differs'
        check_hash "$manifest_sha" ./payload.sha256
        check_hash "$settings_sha" ./System.properties
        while IFS= read -r line; do
            digest=${line%% *}
            check_hash "$digest" "./${line#"$digest  "}"
        done < "$tmp/external-manifest"
        validate_manifest ./dependencies.sha256 "$tmp/dependency-paths"
        while IFS= read -r line; do
            digest=${line%% *}
            check_hash "$digest" "./${line#"$digest  "}"
        done < ./dependencies.sha256
    )
    printf '%s\n' "PASS $status DEPLOYMENT P7=NOT_RUN"
fi
