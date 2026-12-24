#!/bin/sh
set -eu

: "${ZIG:?set ZIG to the verified Zig executable}"
: "${POCKETSSH_ZIG_TARGET:?set POCKETSSH_ZIG_TARGET to the Linux-musl target}"

exec "$ZIG" c++ -target "$POCKETSSH_ZIG_TARGET" "$@"
