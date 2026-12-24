#!/bin/sh
# SPDX-License-Identifier: 0BSD
# Rebuild the PocketSSH static native runtime on macOS.

set -eu

ROOT=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)

: "${ZIG:?set ZIG to the verified Zig 0.16.0 executable}"
: "${ANDROID_NDK:?set ANDROID_NDK to the extracted Android NDK r30 directory}"
: "${GNU_SED:?set GNU_SED to the GNU sed 4.9 executable}"

JOBS=${JOBS:-8}
NDK_HOST_TAG=${NDK_HOST_TAG:-darwin-x86_64}
LLVM="$ANDROID_NDK/toolchains/llvm/prebuilt/$NDK_HOST_TAG/bin"
OUT_DIR="$ROOT/prebuilt"

if [ -n "${BUILD_ROOT:-}" ]; then
    mkdir "$BUILD_ROOT"
else
    BUILD_ROOT=$(mktemp -d "${TMPDIR:-/tmp}/pocketssh-native.XXXXXX")
fi

WRAPPERS="$BUILD_ROOT/wrappers"
HOST_TOOLS="$BUILD_ROOT/host-tools"
mkdir -p "$WRAPPERS" "$HOST_TOOLS" "$OUT_DIR/arm64-v8a" "$OUT_DIR/armeabi-v7a"

SOURCE_DATE_EPOCH=1790028095
TZ=UTC
ZIG_GLOBAL_CACHE_DIR="$BUILD_ROOT/zig-global-cache"
ZIG_LOCAL_CACHE_DIR="$BUILD_ROOT/zig-local-cache"
export SOURCE_DATE_EPOCH TZ ZIG ZIG_GLOBAL_CACHE_DIR ZIG_LOCAL_CACHE_DIR

die() {
    echo "build.sh: $*" >&2
    exit 1
}

check_file() {
    [ -f "$1" ] || die "missing file: $1"
}

check_sha256() {
    file=$1
    expected=$2
    actual=$(shasum -a 256 "$file" | awk '{print $1}')
    [ "$actual" = "$expected" ] || die "SHA-256 mismatch for $file: $actual"
}

[ "$("$ZIG" version)" = "0.16.0" ] || die "Zig 0.16.0 is required"
grep -q '^Pkg.ReleaseName = r30$' "$ANDROID_NDK/source.properties" || die "Android NDK r30 is required"
[ -x "$GNU_SED" ] || die "GNU_SED is not executable: $GNU_SED"

for tool in llvm-ar llvm-objcopy llvm-objdump llvm-ranlib llvm-readelf llvm-strip \
    aarch64-linux-android26-clang armv7a-linux-androideabi26-clang; do
    [ -x "$LLVM/$tool" ] || die "missing NDK tool: $LLVM/$tool"
done

check_sha256 "$ROOT/sources/busybox-1.38.0.tar.bz2" \
    34f9ea6ff8636f2c9241153b9114eefa9e65674a45318ae1ef95bb5f31c53bb2
check_sha256 "$ROOT/sources/proot-5.1.107.92.zip" \
    29385d1ddb619a9c4449ab512bfd55032034b22f724ddf98fc95ff300ea32135
check_sha256 "$ROOT/sources/rsync-3.5.2.tar.gz" \
    a10d591825251e070f74c98df3daad195def4ed81b4a2de16169026aea33f6c8
check_sha256 "$ROOT/sources/talloc-2.4.3.tar.gz" \
    dc46c40b9f46bb34dd97fe41f548b0e8b247b77a918576733c528e83abd854dd
check_sha256 "$ROOT/sources/toybox-0.8.15.tar.gz" \
    44e2bab43dfe2c171743297631ce558c6d9ed38b87a66fd751cef617574b375e

HOST_CC=${HOST_CC:-cc}
command -v "$HOST_CC" >/dev/null 2>&1 || die "missing host C compiler: $HOST_CC"

ln -s "$ROOT/tools/zig-cc-wrapper.sh" "$WRAPPERS/aarch64-linux-musl-clang"
ln -s "$ROOT/tools/zig-cc-wrapper.sh" "$WRAPPERS/arm-linux-musleabihf-clang"
ln -s "$ROOT/tools/zig-cxx-wrapper.sh" "$WRAPPERS/aarch64-linux-musl-clang++"
ln -s "$ROOT/tools/zig-cxx-wrapper.sh" "$WRAPPERS/arm-linux-musleabihf-clang++"
ln -s "$LLVM/llvm-readelf" "$WRAPPERS/readelf"
ln -s "$GNU_SED" "$HOST_TOOLS/sed"
ln -s "$GNU_SED" "$HOST_TOOLS/gsed"

ORIGINAL_PATH=$PATH
PATH="$HOST_TOOLS:$WRAPPERS:$LLVM:$ORIGINAL_PATH"
export PATH

apply_series() {
    source_dir=$1
    patch_dir=$2
    for patch_file in "$patch_dir"/*.patch; do
        patch -d "$source_dir" -p1 -i "$patch_file"
    done
}

build_talloc() (
    abi=$1
    zig_target=$2
    answers=$3
    work="$BUILD_ROOT/talloc-$abi"
    mkdir "$work"
    tar -xzf "$ROOT/sources/talloc-2.4.3.tar.gz" -C "$work"
    src="$work/talloc-2.4.3"
    cp "$ROOT/config/$answers" "$src/cross-answers.txt"

    POCKETSSH_ZIG_TARGET=$zig_target
    CC="$WRAPPERS/$zig_target-clang"
    AR="$LLVM/llvm-ar"
    RANLIB="$LLVM/llvm-ranlib"
    export POCKETSSH_ZIG_TARGET CC AR RANLIB

    if [ "$abi" = arm64-v8a ]; then
        stack_clash_flag=-fstack-clash-protection
    else
        stack_clash_flag=
    fi

    (
        cd "$src"
        ./configure \
            --prefix="$work/sysroot" \
            --disable-rpath \
            --disable-python \
            --cross-compile \
            --cross-answers="$src/cross-answers.txt"
    )
    # Compile from inside the source directory with a relative input name.
    # talloc deliberately includes __FILE__ in diagnostics; passing its
    # absolute extraction path would make the final PRoot bytes path-dependent.
    (
        cd "$src"
        "$CC" -O2 -fPIC $stack_clash_flag \
            -D_GNU_SOURCE=1 \
            -D_XOPEN_SOURCE_EXTENDED=1 \
            -D_DARWIN_C_SOURCE=1 \
            -D_DARWIN_UNLIMITED_GETGROUPS=1 \
            -D__STDC_WANT_LIB_EXT1__=1 \
            -Ibin/default -I. -Ilib/replace \
            -c talloc.c -o "$work/talloc.o"
    )
    "$LLVM/llvm-ar" crs "$src/libtalloc.a" "$work/talloc.o"
)

build_busybox() (
    abi=$1
    zig_target=$2
    work="$BUILD_ROOT/busybox-$abi"
    mkdir "$work"
    tar -xjf "$ROOT/sources/busybox-1.38.0.tar.bz2" -C "$work"
    src="$work/busybox-1.38.0"

    apply_series "$src" "$ROOT/reference/termux-packages/packages/busybox"
    patch -d "$src" -p1 -i "$ROOT/patches/busybox/0001-add-vim-alias.patch"

    generated="$work/pocketssh.config"
    "$GNU_SED" \
        -e "s|@CROSS_COMPILE@|$WRAPPERS/$zig_target-|g" \
        -e 's|@SYSROOT@||g' \
        "$ROOT/config/busybox-minimal.config" > "$generated"

    POCKETSSH_ZIG_TARGET=$zig_target
    export POCKETSSH_ZIG_TARGET
    make -C "$src" allnoconfig
    python3 "$ROOT/tools/merge_kconfig.py" "$src/.config" "$generated"
    make -C "$src" oldconfig < /dev/null
    make -C "$src" -j "$JOBS"

    cp "$src/busybox" "$OUT_DIR/$abi/libpocketssh_busybox.so"
    "$LLVM/llvm-strip" "$OUT_DIR/$abi/libpocketssh_busybox.so"
)

build_toybox() (
    abi=$1
    zig_target=$2
    work="$BUILD_ROOT/toybox-$abi"
    mkdir "$work"
    tar -xzf "$ROOT/sources/toybox-0.8.15.tar.gz" -C "$work"
    src="$work/toybox-0.8.15"
    apply_series "$src" "$ROOT/patches/toybox"

    POCKETSSH_ZIG_TARGET=$zig_target
    CC="$WRAPPERS/$zig_target-clang"
    export POCKETSSH_ZIG_TARGET CC
    VERSION=0.8.15
    LDFLAGS=-static
    NOSTRIP=1
    export VERSION LDFLAGS NOSTRIP

    make -C "$src" clean
    make -C "$src" defconfig
    python3 "$ROOT/tools/merge_kconfig.py" \
        "$src/.config" "$ROOT/config/toybox-full-overrides.config"
    "$GNU_SED" '1d' "$src/.config" > "$work/resolved.config"
    cmp -s "$work/resolved.config" "$ROOT/config/toybox-full.config" || \
        die "Toybox defconfig or PocketSSH overrides differ from config/toybox-full.config"
    cp "$ROOT/config/toybox-full.config" "$src/.config"
    make -C "$src" -j "$JOBS" toybox

    (
        cd "$src"
        "$HOST_CC" -I . scripts/install.c -o "$work/install-list"
    )
    {
        "$work/install-list"
        printf '%s\n' toybox
    } | LC_ALL=C sort -u > "$work/full-applets.txt"
    cmp -s "$work/full-applets.txt" "$ROOT/manifests/toybox-full-applets.txt" || \
        die "Toybox applets differ from manifests/toybox-full-applets.txt"

    cp "$src/toybox" "$OUT_DIR/$abi/libpocketssh_toybox.so"
    "$LLVM/llvm-strip" "$OUT_DIR/$abi/libpocketssh_toybox.so"
)

build_rsync() (
    abi=$1
    zig_target=$2
    work="$BUILD_ROOT/rsync-$abi"
    mkdir "$work"
    tar -xzf "$ROOT/sources/rsync-3.5.2.tar.gz" -C "$work"
    src="$work/rsync-3.5.2"
    apply_series "$src" "$ROOT/patches/rsync"

    POCKETSSH_ZIG_TARGET=$zig_target
    CC="$WRAPPERS/$zig_target-clang"
    CXX="$WRAPPERS/$zig_target-clang++"
    AR="$LLVM/llvm-ar"
    RANLIB="$LLVM/llvm-ranlib"
    STRIP="$LLVM/llvm-strip"
    if [ "$abi" = arm64-v8a ]; then
        CFLAGS='-O2 -fstack-clash-protection'
    else
        CFLAGS=-O2
    fi
    CXXFLAGS=$CFLAGS
    LDFLAGS='-static -Wl,--build-id=none'
    export POCKETSSH_ZIG_TARGET CC CXX AR RANLIB STRIP CFLAGS CXXFLAGS LDFLAGS

    set -a
    . "$ROOT/config/rsync-cross.txt"
    set +a

    (
        cd "$src"
        build_triplet=$(CC="$HOST_CC" CC_FOR_BUILD="$HOST_CC" sh ./config.guess)
        [ -n "$build_triplet" ] || die "rsync config.guess returned an empty build triplet"
        ./configure \
            --build="$build_triplet" \
            --host="$zig_target" \
            --prefix=/ \
            --with-included-popt \
            --with-included-zlib \
            --with-nobody-user=nobody \
            --with-nobody-group=nobody \
            --disable-debug \
            --disable-openat2 \
            --disable-md2man \
            --disable-openssl \
            --disable-xxhash \
            --disable-zstd \
            --disable-lz4 \
            --disable-idn \
            --disable-roll-simd \
            --disable-roll-asm \
            --disable-md5-asm \
            --disable-acl-support \
            --disable-xattr-support
    )
    make -C "$src" -j "$JOBS" rsync

    cp "$src/rsync" "$OUT_DIR/$abi/libpocketssh_rsync.so"
    "$LLVM/llvm-strip" "$OUT_DIR/$abi/libpocketssh_rsync.so"
)

build_proot() (
    abi=$1
    zig_target=$2
    ndk_cc=$3
    loader_address=$4
    talloc_src="$BUILD_ROOT/talloc-$abi/talloc-2.4.3"
    work="$BUILD_ROOT/proot-$abi"
    mkdir "$work"
    unzip -q "$ROOT/sources/proot-5.1.107.92.zip" -d "$work"
    src="$work/proot-5.1.107.92"

    apply_series "$src" "$ROOT/patches/proot"
    mkdir -p "$src/pocketssh-compat/sys" "$src/pocketssh-talloc"
    cp "$ROOT/compat/proot-musl.h" "$src/pocketssh-compat/proot-musl.h"
    cp "$ROOT/compat/sys/queue.h" "$src/pocketssh-compat/sys/queue.h"
    cp "$talloc_src/talloc.h" "$src/pocketssh-talloc/talloc.h"
    cp "$talloc_src/libtalloc.a" "$src/pocketssh-talloc/libtalloc.a"

    POCKETSSH_ZIG_TARGET=$zig_target
    CC="$WRAPPERS/$zig_target-clang"
    CPPFLAGS='-include ../pocketssh-compat/proot-musl.h -I../pocketssh-compat -I../pocketssh-talloc'
    CFLAGS=-fno-stack-protector
    LDFLAGS='-static -L../pocketssh-talloc'
    OBJCOPY="$LLVM/llvm-objcopy"
    OBJDUMP="$LLVM/llvm-objdump"
    STRIP="$LLVM/llvm-strip"
    export POCKETSSH_ZIG_TARGET CC CPPFLAGS CFLAGS LDFLAGS OBJCOPY OBJDUMP STRIP

    if [ "$abi" = arm64-v8a ]; then
        make -C "$src/src" V=1 PROOT_UNBUNDLE_LOADER=pocketssh-env \
            loader/loader.o loader/assembly.o \
            loader/loader-m32.o loader/assembly-m32.o
        "$LLVM/armv7a-linux-androideabi26-clang" \
            -static -nostdlib \
            -Wl,--build-id=none,-Ttext=0x20000000,--rosegment,-z,noexecstack \
            -o "$src/src/loader/loader-m32" \
            "$src/src/loader/loader-m32.o" "$src/src/loader/assembly-m32.o"
    else
        make -C "$src/src" V=1 PROOT_UNBUNDLE_LOADER=pocketssh-env \
            loader/loader.o loader/assembly.o
    fi

    "$LLVM/$ndk_cc" \
        -static -nostdlib \
        -Wl,--build-id=none,-Ttext="$loader_address",--rosegment,-z,noexecstack \
        -o "$src/src/loader/loader" \
        "$src/src/loader/loader.o" "$src/src/loader/assembly.o"

    # The arm64 build generates its PTRACE_POKEDATA offset from this unstripped
    # loader.  Strip only the packaged copy after the main executable links.
    make -C "$src/src" -j "$JOBS" V=1 PROOT_UNBUNDLE_LOADER=pocketssh-env
    if [ "$abi" = arm64-v8a ]; then
        grep -q 'offset_to_pokedata_workaround=1120;' \
            "$src/src/loader/loader-info.c" || die "invalid PRoot loader offset"
    fi

    cp "$src/src/proot" "$OUT_DIR/$abi/libpocketssh_proot.so"
    cp "$src/src/loader/loader" "$OUT_DIR/$abi/libpocketssh_proot_loader.so"
    "$LLVM/llvm-strip" "$OUT_DIR/$abi/libpocketssh_proot.so"
    "$LLVM/llvm-strip" "$OUT_DIR/$abi/libpocketssh_proot_loader.so"
)

build_exec_limiter() {
    abi=$1
    zig_target=$2
    "$ZIG" cc -target "$zig_target" -static -O2 -Wall -Wextra -Werror \
        -Wl,--build-id=none \
        -o "$OUT_DIR/$abi/libpocketssh_exec_limiter.so" \
        "$ROOT/src/exec_limiter.c"
    "$LLVM/llvm-strip" "$OUT_DIR/$abi/libpocketssh_exec_limiter.so"
}

verify_static_exec() {
    file=$1
    expected_machine=$2
    minimum_alignment=$3
    "$LLVM/llvm-readelf" -h "$file" | grep -q 'Type:.*EXEC' || die "not ET_EXEC: $file"
    "$LLVM/llvm-readelf" -h "$file" | grep -q "Machine:.*$expected_machine" || \
        die "wrong machine type for $file; expected $expected_machine"
    if "$LLVM/llvm-readelf" -l "$file" | grep -q 'INTERP'; then
        die "has PT_INTERP: $file"
    fi
    if "$LLVM/llvm-readelf" -d "$file" | grep -q 'NEEDED'; then
        die "has DT_NEEDED: $file"
    fi
    "$LLVM/llvm-readelf" -lW "$file" | awk -v minimum="$minimum_alignment" '
        function hex_value(text, index_, digit, total) {
            sub(/^0[xX]/, "", text)
            total = 0
            for (index_ = 1; index_ <= length(text); index_++) {
                digit = index("0123456789abcdef", \
                    tolower(substr(text, index_, 1))) - 1
                if (digit < 0) return -1
                total = total * 16 + digit
            }
            return total
        }
        $1 == "LOAD" {
            found = 1
            if (hex_value($NF) < minimum) bad = 1
        }
        END { exit (!found || bad) }
    ' || die "LOAD segment alignment is below $minimum_alignment bytes: $file"
}

verify_output_set() {
    abi=$1
    count=0
    for name in \
        libpocketssh_busybox.so \
        libpocketssh_exec_limiter.so \
        libpocketssh_proot.so \
        libpocketssh_proot_loader.so \
        libpocketssh_rsync.so \
        libpocketssh_toybox.so; do
        check_file "$OUT_DIR/$abi/$name"
        count=$((count + 1))
    done
    actual=0
    for file in "$OUT_DIR/$abi"/*.so; do
        [ -f "$file" ] || continue
        actual=$((actual + 1))
    done
    [ "$actual" -eq "$count" ] || \
        die "unexpected native executable set for $abi: found $actual, expected $count"
}

build_talloc arm64-v8a aarch64-linux-musl talloc-cross-arm64.txt
build_busybox arm64-v8a aarch64-linux-musl
build_toybox arm64-v8a aarch64-linux-musl
build_rsync arm64-v8a aarch64-linux-musl
build_proot arm64-v8a aarch64-linux-musl aarch64-linux-android26-clang 0x2000000000
build_exec_limiter arm64-v8a aarch64-linux-musl

build_talloc armeabi-v7a arm-linux-musleabihf talloc-cross-armv7.txt
build_busybox armeabi-v7a arm-linux-musleabihf
build_toybox armeabi-v7a arm-linux-musleabihf
build_rsync armeabi-v7a arm-linux-musleabihf
build_proot armeabi-v7a arm-linux-musleabihf armv7a-linux-androideabi26-clang 0x20000000
build_exec_limiter armeabi-v7a arm-linux-musleabihf

verify_output_set arm64-v8a
verify_output_set armeabi-v7a
for file in "$OUT_DIR"/arm64-v8a/*.so; do
    verify_static_exec "$file" AArch64 16384
done
for file in "$OUT_DIR"/armeabi-v7a/*.so; do
    verify_static_exec "$file" ARM 4096
done

(
    cd "$ROOT"
    shasum -a 256 \
        prebuilt/arm64-v8a/*.so \
        prebuilt/armeabi-v7a/*.so \
        sources/busybox-1.38.0.tar.bz2 \
        sources/proot-5.1.107.92.zip \
        sources/rsync-3.5.2.tar.gz \
        sources/talloc-2.4.3.tar.gz \
        sources/toybox-0.8.15.tar.gz | LC_ALL=C sort -k 2
) > "$ROOT/SHA256SUMS"

echo "Native runtime rebuilt in $OUT_DIR"
echo "Intermediate build tree retained at $BUILD_ROOT"
