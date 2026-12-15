#!/usr/bin/env bash
#
# qbittorrent-enhanced-nox —— Android (bionic) 动态链接版交叉编译
#
# 背景：上游 c0re100 的 musl 静态二进制在 Android 上 DNS 全灭（musl resolver 硬编码
# /etc/resolv.conf，缺失时回退 127.0.0.1:53 无监听），且 App 内 SOCKS5 代理无
# UDP ASSOCIATE，DHT（UDP）流量被 libtorrent 交给代理后全部丢弃。
#
# 本脚本改用 NDK 工具链链接 bionic：getaddrinfo → netd（继承系统 Private DNS /
# DNS64 / VPN DNS），DHT/peer/tracker 全部直连，DNS 与 DHT 双双根治。
# 依赖链与上游 cross_build.sh 对齐（Qt6 静态 + openssl-linked + libtorrent 1.2 +
# Boost 纯头文件 + zlib-ng(compat)），仅把 musl 静态换成 bionic 动态：
# 产物是 PIE 可执行文件，动态依赖为 bionic 系统库 + libc++_shared.so
# （Qt 在 Android 强制 c++_shared；该 .so 随产物一并输出，由 App 经
# LD_LIBRARY_PATH=nativeLibraryDir 提供给子进程）。
#
# 用法（由 .github/workflows/android.yml 调用）：
#   bash build-qbt-nox-bionic.sh <ABI> <OPENSSL_TARGET> <OUT_DIR> <PREFIX_DIR>
# 例：
#   bash build-qbt-nox-bionic.sh arm64-v8a android-arm64 \
#        "$GITHUB_WORKSPACE/qbt-out" "$GITHUB_WORKSPACE/qbt-prefix"
#
# 环境变量（可选覆盖）：
#   ANDROID_NDK_HOME / ANDROID_NDK_ROOT  NDK 路径（必填其一）
#   ANDROID_PLATFORM    默认 android-24（Qt 6.8 最低支持 API 24）
#   QT_VER / OPENSSL_VER / BOOST_VER / ZLIB_NG_VER
#   QBT_REF / LT_REF    固定 commit SHA（QBT=release-5.3.1.10；LT=v1.2.20 tag）
#   PYTHON_VER          随包 CPython 3.13 补丁版本（Search 插件运行时）
#   PYTHON_RUNTIME_REV  本脚本内 Python 构建/补丁 recipe 的代数；改动 recipe、
#                       补丁、精简规则，或 CPython 依赖的 OpenSSL 构建参数时
#                       同步 bump（workflow 缓存 key 也包含它）
#   BZIP2_VER / XZ_VER  _bz2 / _lzma 静态依赖版本（NDK sysroot 不提供）
#   PYTHON_FOR_BUILD    交叉编译用的宿主 Python（必须与目标同为 3.13.x）
#   NDK_CCACHE          如 "ccache" 则启用编译缓存（NDK 工具链原生支持）
#
# 各阶段幂等（以安装产物为标记），配合 actions/cache 可断点续跑。

set -euo pipefail

ABI="${1:?usage: build-qbt-nox-bionic.sh <ABI> <OPENSSL_TARGET> <OUT_DIR> <PREFIX_DIR>}"
OPENSSL_TARGET="${2:?missing OPENSSL_TARGET}"
OUT_DIR="${3:?missing OUT_DIR}"
PREFIX_DIR="${4:?missing PREFIX_DIR}"

QT_VER="${QT_VER:-6.8.3}"
OPENSSL_VER="${OPENSSL_VER:-3.5.1}"
BOOST_VER="${BOOST_VER:-1.86.0}"
ZLIB_NG_VER="${ZLIB_NG_VER:-2.3.3}"
QBT_REPO="${QBT_REPO:-https://github.com/c0re100/qBittorrent-Enhanced-Edition.git}"
# release-5.3.1.10 分支（qbittorrent-enhanced 上游 tag）
QBT_REF="${QBT_REF:-07dd446f6a654187c5e24f6156bc934b4c6b8110}"
LT_REPO="${LT_REPO:-https://github.com/arvidn/libtorrent.git}"
# libtorrent v1.2.20（tag 固定到 commit）：不用 2.x —— 2.x 默认 mmap 磁盘
# 存储，页缓存映射会让常驻内存膨胀；1.2 系列经典磁盘 I/O 内存占用平
# 稳，qB 5.2 官方支持 1.2.19+。
LT_REF="${LT_REF:-2e537ee7afcfa92d02862d81c53db2a363bfdd1e}"
# CPython 3.13（稳定补丁版，与 OpenSSL 3.5 兼容）随 APK 发布，供 qBittorrent
# 搜索引擎的 nova2.py 插件使用。上游 qBittorrent-Enhanced 5.3 的
# src/base/utils/foreignapps.h 把 PythonInfo::MINIMUM_SUPPORTED_VERSION 固定
# 为 3.13.0（foreignapps.cpp 的 pythonInfo() 会拒绝 3.12 并打印 "Python
# failed to meet minimum version requirement"），因此运行时必须是 3.13.x。
# 只锁 3.13 系列：标准库 zip 名（python313.zip）与 getpath 的 landmark 都以
# major/minor 命名。
PYTHON_VER="${PYTHON_VER:-3.13.15}"
PYTHON_RUNTIME_REV="${PYTHON_RUNTIME_REV:-r5}"
# NDK sysroot 不提供 libbz2/liblzma，_bz2/_lzma 必须各自静态编译进解释器。
BZIP2_VER="${BZIP2_VER:-1.0.8}"
XZ_VER="${XZ_VER:-5.6.4}"
# 交叉编译要求宿主解释器与目标 major.minor 一致（configure --with-build-python）。
PYTHON_FOR_BUILD="${PYTHON_FOR_BUILD:-python3.13}"
ANDROID_PLATFORM="${ANDROID_PLATFORM:-android-24}"

NDK="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}"
if [ -z "$NDK" ] || [ ! -d "$NDK" ]; then
  echo "ERROR: ANDROID_NDK_HOME/ANDROID_NDK_ROOT 未设置或不存在: $NDK" >&2
  exit 1
fi
TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake"
NDK_HOST_PREBUILT="$NDK/toolchains/llvm/prebuilt/linux-x86_64"
API_LEVEL="${ANDROID_PLATFORM#android-}"
# CPython 使用 NDK 的 target wrapper（自动带 sysroot/--target/API level）。
# armeabi-v7a 的 clang wrapper / OpenSSL target / 宿主三元组都使用
# armv7a-linux-androideabi（注意与 libc++ sysroot 的 arm-linux-androideabi 不同）。
case "$ABI" in
  arm64-v8a)   PY_TRIPLE=aarch64-linux-android ;;
  armeabi-v7a) PY_TRIPLE=armv7a-linux-androideabi ;;
  x86_64)      PY_TRIPLE=x86_64-linux-android ;;
  *) echo "ERROR: unsupported ABI: $ABI" >&2; exit 1 ;;
esac
PY_CC="$NDK_HOST_PREBUILT/bin/${PY_TRIPLE}${API_LEVEL}-clang"
PY_CXX="$PY_CC++"
PY_AR="$NDK_HOST_PREBUILT/bin/llvm-ar"
PY_RANLIB="$NDK_HOST_PREBUILT/bin/llvm-ranlib"
PY_STRIP="$NDK_HOST_PREBUILT/bin/llvm-strip"
PY_NM="$NDK_HOST_PREBUILT/bin/llvm-nm"
for tool in "$PY_CC" "$PY_CXX" "$PY_AR" "$PY_RANLIB" "$PY_STRIP" "$PY_NM"; do
  [ -x "$tool" ] || { echo "ERROR: missing NDK tool: $tool" >&2; exit 1; }
done
# -fPIC：静态扩展模块对象最终进入 PIE 可执行文件，Android 的 CCSHARED 为空。
# 16 KB page size 与引擎一致，避免 Android 15+ 的兼容性问题。
# 不要在 flags 里重复 -D__ANDROID_API__：NDK 的 <triple><api>-clang wrapper
# 已由 builtin 定义 __ANDROID_API__（__ANDROID_MIN_SDK_VERSION__），重复定义
# 只会产生 -Wmacro-redefined 噪声（CI 日志里每个 TU 一条）。
PY_CFLAGS="-O2 -fPIC -I$PREFIX_DIR/include"
PY_CPPFLAGS="-I$PREFIX_DIR/include"
PY_LDFLAGS="-L$PREFIX_DIR/lib -Wl,-z,max-page-size=16384"
# qtbase 的 QtPlatformAndroid.cmake 要求 ANDROID_SDK_ROOT 作为 CMake 变量（无环境变量回退），
# 且目录必须存在（jar 缺失仅告警）；默认取 GH runner 预装路径。
ANDROID_SDK_ROOT="${ANDROID_SDK_ROOT:-/usr/local/lib/android/sdk}"

JOBS="$(nproc)"
[ "$JOBS" -gt 2 ] || JOBS=2

# 源码/下载/构建树放在 prefix 的同名 .build 目录（不进 actions/cache，每轮重建）
BUILD_ROOT="$PREFIX_DIR.build"
SRC_DIR="$BUILD_ROOT/src"
DL_DIR="$BUILD_ROOT/downloads"
WORK_DIR="$BUILD_ROOT/work"
HOST_QT="$PREFIX_DIR/qt-host/$QT_VER/gcc_64"   # aqt 预编译桌面版（host 工具）
QT_PREFIX="$PREFIX_DIR/qt"         # 交叉编译安装的静态 Qt
# CPython 安装到独立 prefix，避免与 Qt/OpenSSL 的 include/lib 布局混写；
# 最终只把解释器与标准库 zip 复制到 OUT_DIR（jniLibs payload）。
PYTHON_MAJOR_MINOR="${PYTHON_VER%.*}"            # 3.13
PYTHON_TAG="${PYTHON_MAJOR_MINOR//./}"           # 313
PYTHON_HOME="$PREFIX_DIR/python"                 # make install prefix
PYTHON_STDLIB="$PYTHON_HOME/lib/python$PYTHON_MAJOR_MINOR"
PYTHON_STAGE="python-$PYTHON_VER-$PYTHON_RUNTIME_REV"
# 单 ABI 体积预算：防止 test/tkinter/lib-dynload 或调试符号误入 payload。
# 标准库 zip 的“完整性”由下面的 540 条目清单、required-module、forbidden-
# prefix 和 ZipFile.testzip() 校验；压缩后大小只保留上限，避免把与压缩率
# 相关的任意下限当成完整性判据。
PY_BIN_MIN_BYTES=$((2 * 1024 * 1024))
PY_BIN_MAX_BYTES=$((24 * 1024 * 1024))
PY_ZIP_MAX_BYTES=$((24 * 1024 * 1024))
PY_TOTAL_MAX_BYTES=$((45 * 1024 * 1024))

# 阶段完成标记：仅用于「版本已由 prefix 缓存 key 锁定」的阶段（zlib-ng/OpenSSL/
# bzip2/xz/CPython/Boost/Qt host/Qt android）。libtorrent 与 qBt 的 ref 不在
# prefix 缓存 key 内，永不标记、每次重建，避免换 ref 后用到陈旧产物。
stage_done() { [ -f "$PREFIX_DIR/.stage-$1" ] && { log "$1 已完成（缓存命中），跳过"; return 0; } || return 1; }
mark_done()  { touch "$PREFIX_DIR/.stage-$1"; }

mkdir -p "$OUT_DIR" "$PREFIX_DIR" "$SRC_DIR" "$DL_DIR" "$WORK_DIR"

# 动态依赖白名单：bionic 系统库 + libc++_shared.so（Qt 在 Android 强制 c++_shared，
# 该库随产物输出并由 App 在拉起子进程时经 LD_LIBRARY_PATH 提供）
ALLOWED_NEEDED='^(libc\.so|libm\.so|libdl\.so|liblog\.so|libandroid\.so|libc\+\+_shared\.so)$'
# CPython 是纯 C、静态扩展、静态 OpenSSL/zlib/bz2/lzma，因此动态依赖只允许
# bionic 系统库；libssl/libcrypto/libz/libbz2/liblzma/libc++_shared 出现即失败。
ALLOWED_PY_NEEDED='^(libc\.so|libm\.so|libdl\.so|liblog\.so|libandroid\.so)$'

log() { printf '\n========== %s ==========\n' "$*" >&2; }
fetch() {  # fetch <url> <dest>
  curl -fSL --retry 5 --retry-delay 3 --connect-timeout 20 "$1" -o "$2"
}

cmake_common=(
  -G Ninja
  -DCMAKE_BUILD_TYPE=Release
  -DCMAKE_TOOLCHAIN_FILE="$TOOLCHAIN_FILE"
  -DANDROID_ABI="$ABI"
  -DANDROID_PLATFORM="$ANDROID_PLATFORM"
  -DANDROID_STL=c++_shared
  -DCMAKE_POSITION_INDEPENDENT_CODE=ON
  -DCMAKE_INSTALL_PREFIX="$PREFIX_DIR"
)

# NDK 工具链的 ccache 接入：必须作为 CMake 变量传递（-DNDK_CCACHE），环境变量不生效
NDK_CCACHE_ARGS=()
if command -v ccache >/dev/null 2>&1; then
  NDK_CCACHE_ARGS=(-DNDK_CCACHE=ccache)
  cmake_common+=("${NDK_CCACHE_ARGS[@]}")
fi

log "环境：ABI=$ABI OPENSSL_TARGET=$OPENSSL_TARGET API=$API_LEVEL"
log "版本：Qt=$QT_VER OpenSSL=$OPENSSL_VER Boost=$BOOST_VER zlib-ng=$ZLIB_NG_VER"
log "refs：qBt=$QBT_REF libtorrent=$LT_REF"
log "NDK=$NDK  jobs=$JOBS"
df -h "$PREFIX_DIR" >&2 || true

# ---------------------------------------------------------------- zlib-ng
build_zlib_ng() {
  stage_done zlib-ng && return
  log "构建 zlib-ng $ZLIB_NG_VER（ZLIB_COMPAT）"
  local src="$SRC_DIR/zlib-ng-$ZLIB_NG_VER"
  if [ ! -d "$src" ]; then
    fetch "https://github.com/zlib-ng/zlib-ng/archive/refs/tags/$ZLIB_NG_VER.tar.gz" \
      "$DL_DIR/zlib-ng-$ZLIB_NG_VER.tar.gz"
    mkdir -p "$src"
    tar -xzf "$DL_DIR/zlib-ng-$ZLIB_NG_VER.tar.gz" --strip-components=1 -C "$src"
  fi
  rm -rf "$WORK_DIR/zlib-ng"
  cmake -S "$src" -B "$WORK_DIR/zlib-ng" "${cmake_common[@]}" \
    -DBUILD_SHARED_LIBS=OFF -DZLIB_COMPAT=ON -DWITH_GTEST=OFF
  cmake --build "$WORK_DIR/zlib-ng" --parallel "$JOBS"
  cmake --install "$WORK_DIR/zlib-ng"
  rm -rf "$WORK_DIR/zlib-ng"
  mark_done zlib-ng
}

# ---------------------------------------------------------------- OpenSSL
build_openssl() {
  stage_done openssl && return
  log "构建 OpenSSL $OPENSSL_VER（$OPENSSL_TARGET 静态）"
  local src="$SRC_DIR/openssl-$OPENSSL_VER"
  if [ ! -d "$src" ]; then
    fetch "https://github.com/openssl/openssl/releases/download/openssl-$OPENSSL_VER/openssl-$OPENSSL_VER.tar.gz" \
      "$DL_DIR/openssl-$OPENSSL_VER.tar.gz"
    mkdir -p "$src"
    tar -xzf "$DL_DIR/openssl-$OPENSSL_VER.tar.gz" --strip-components=1 -C "$src"
  fi
  (
    cd "$src"
    export PATH="$NDK_HOST_PREBUILT/bin:$PATH"
    # 不要传 OpenSSL Configure 的 -static：它表示“生成完全静态链接的可执行
    # 文件”，会执行 disable('static', 'pic', 'threads')（见 Configure 中
    # grep -static 分支及文档），于是即使 android target 本身是 pthreads，
    # libssl/libcrypto 也会被配置成 no-threads，生成的头文件里没有
    # OPENSSL_THREADS。qBittorrent/Qt 不检查该宏所以旧构建能用，但 CPython
    # 的 _ssl.c/_hashopenssl.c 会直接 #error。静态库由 no-shared 保证即可；
    # -fPIC 保证对象可链入 PIE 解释器；enable-threads 显式锁定线程安全。
    ./Configure "$OPENSSL_TARGET" \
      -fPIC no-tests no-shared no-docs enable-threads \
      -D__ANDROID_API__="$API_LEVEL" \
      --prefix="$PREFIX_DIR"
    # Fail before the (long) OpenSSL compile if configure still disabled
    # threads; this is the same header CPython's _ssl/_hashlib will include.
    if ! grep -Eq '^#[[:space:]]*define[[:space:]]+OPENSSL_THREADS([[:space:]]|$)' \
        include/openssl/configuration.h; then
      echo "ERROR: OpenSSL Configure produced a no-threads build (OPENSSL_THREADS missing)" >&2
      echo "       Check that '-static' is not passed to OpenSSL Configure (it implies no-threads)." >&2
      exit 1
    fi
    make -j"$JOBS" >/dev/null
    make install_sw
  )
  mark_done openssl
}

# 尽早校验 OpenSSL 的线程安全配置：既检查安装后的 configuration.h 确实
# 定义了 OPENSSL_THREADS，也用 NDK 编译器对安装头文件做一次预处理检查。
# 该函数在 build_openssl 的 stage 缓存命中时也会运行（build_openssl 自身
# 会提前 return），因此旧的错误 prefix 无法静默通过。
verify_openssl_threads() {
  log "校验 OpenSSL $OPENSSL_VER 的 OPENSSL_THREADS 配置"
  local header="$PREFIX_DIR/include/openssl/configuration.h"
  test -s "$header" || { echo "ERROR: missing $header" >&2; exit 1; }
  if ! grep -Eq '^#[[:space:]]*define[[:space:]]+OPENSSL_THREADS([[:space:]]|$)' "$header"; then
    echo "ERROR: installed OpenSSL configuration.h does not define OPENSSL_THREADS" >&2
    echo "       OpenSSL was configured without thread support; CPython _ssl/_hashlib require it." >&2
    echo "---- OPENSSL_THREADS / OPENSSL_NO_* in configuration.h ----" >&2
    grep -E 'OPENSSL_(THREADS|NO_)' "$header" >&2 || true
    exit 1
  fi
  local check="$WORK_DIR/openssl-threads-check.c"
  cat > "$check" <<'EOF'
/* Mirror what CPython's Modules/_ssl.c and _hashopenssl.c include. */
#include <openssl/ssl.h>
#include <openssl/evp.h>
#ifndef OPENSSL_THREADS
#error "OPENSSL_THREADS missing from installed OpenSSL headers"
#endif
EOF
  if ! "$PY_CC" -E -I"$PREFIX_DIR/include" "$check" >/dev/null; then
    echo "ERROR: installed OpenSSL headers fail the OPENSSL_THREADS preprocessor check" >&2
    exit 1
  fi
  # Removing Configure's -static must not drop the static archives: `no-shared`
  # is what guarantees libssl.a/libcrypto.a for the static CPython link.
  local lib
  for lib in libssl.a libcrypto.a; do
    test -s "$PREFIX_DIR/lib/$lib" || {
      echo "ERROR: missing static OpenSSL archive $PREFIX_DIR/lib/$lib" >&2
      exit 1
    }
  done
  echo "OpenSSL OPENSSL_THREADS and static-archive checks passed" >&2
}

# ---------------------------------------------------------------- bzip2 / xz
#
# CPython 的 _bz2 / _lzma 是对外部库的薄绑定，NDK r27 的 sysroot 不含
# libbz2/liblzma，系统里也没有可用的目标架构版本。搜索插件会碰到
# .torrent.gz / .torrent.bz2 / .torrent.xz，因此两者都必须提供；这里静态
# 编进解释器（不产生 lib-dynload/*.so，也不新增 APK 的 NEEDED 依赖）。
build_bzip2() {
  stage_done "bzip2-$BZIP2_VER" && return
  log "构建 bzip2 $BZIP2_VER（静态 libbz2.a）"
  local src="$SRC_DIR/bzip2-$BZIP2_VER"
  if [ ! -d "$src" ]; then
    local tarball="$DL_DIR/bzip2-$BZIP2_VER.tar.gz"
    # sourceware 偶尔对 CI 出口返回 403；GitHub 的 libarchive/bzip2 镜像
    # 有同一 tag，解包后的目录布局一致（--strip-components=1）。
    fetch "https://sourceware.org/pub/bzip2/bzip2-$BZIP2_VER.tar.gz" "$tarball" ||
      fetch "https://github.com/libarchive/bzip2/archive/refs/tags/bzip2-$BZIP2_VER.tar.gz" "$tarball"
    mkdir -p "$src"
    tar -xzf "$tarball" --strip-components=1 -C "$src"
  fi
  # bzip2 没有 configure；直接覆盖 Makefile 变量。BIGFILES 的
  # -D_FILE_OFFSET_BITS=64 原本由 $(BIGFILES) 注入，覆盖 CFLAGS 时必须带上。
  # 源码树不在缓存内，但同一次 job 内重跑仍先 clean，避免旧 .o 掩盖参数变化。
  make -C "$src" clean >/dev/null 2>&1 || true
  # __ANDROID_API__ comes from the NDK target wrapper; only _FILE_OFFSET_BITS
  # is ours (bzip2's BIGFILES adds it to CFLAGS in the stock Makefile).
  make -C "$src" -j"$JOBS" \
    CC="$PY_CC" AR="$PY_AR" RANLIB="$PY_RANLIB" \
    CFLAGS="-O2 -fPIC -D_FILE_OFFSET_BITS=64" \
    libbz2.a
  install -d "$PREFIX_DIR/include" "$PREFIX_DIR/lib"
  install -m 644 "$src/bzlib.h" "$PREFIX_DIR/include/bzlib.h"
  install -m 644 "$src/libbz2.a" "$PREFIX_DIR/lib/libbz2.a"
  mark_done "bzip2-$BZIP2_VER"
}

build_xz() {
  stage_done "xz-$XZ_VER" && return
  log "构建 XZ Utils $XZ_VER（静态 liblzma.a）"
  local src="$SRC_DIR/xz-$XZ_VER"
  if [ ! -d "$src" ]; then
    fetch "https://github.com/tukaani-project/xz/releases/download/v$XZ_VER/xz-$XZ_VER.tar.gz" \
      "$DL_DIR/xz-$XZ_VER.tar.gz"
    mkdir -p "$src"
    tar -xzf "$DL_DIR/xz-$XZ_VER.tar.gz" --strip-components=1 -C "$src"
  fi
  local bdir="$WORK_DIR/xz"
  rm -rf "$bdir"
  mkdir -p "$bdir"
  (
    cd "$bdir"
    # 只装 liblzma + 头文件 + liblzma.pc；命令行工具/文档与静态库无关。
    # --disable-assembler 避开 32-bit ARM 交叉汇编的额外不确定性，压缩速度
    # 对种子解码无关紧要。
    CC="$PY_CC" AR="$PY_AR" RANLIB="$PY_RANLIB" \
    NM="$PY_NM" STRIP="$PY_STRIP" \
    CFLAGS="$PY_CFLAGS" LDFLAGS="$PY_LDFLAGS" \
      "$src/configure" \
        --host="$PY_TRIPLE" --build=x86_64-pc-linux-gnu \
        --prefix="$PREFIX_DIR" \
        --disable-shared --enable-static \
        --disable-xz --disable-xzdec --disable-lzmadec --disable-lzmainfo \
        --disable-scripts --disable-doc --disable-nls --disable-assembler
    make -j"$JOBS"
    make install
  )
  rm -rf "$bdir"
  mark_done "xz-$XZ_VER"
}

# ---------------------------------------------------------------- CPython
#
# 为什么需要补丁（CPython 3.13 的 getpath.py 与 3.12 不同，不能照搬旧补丁）：
# POSIX 上 getpath 对 prefix 和 exec_prefix 做两次独立搜索：
#   prefix 的 landmark 是 ZIP_LANDMARK =
#     f'{platlibdir}/python{VERSION_MAJOR}{VERSION_MINOR}{ABI_THREAD}.zip'
#     （默认 lib/python313.zip）；
#   exec_prefix 的 landmark 是 PLATSTDLIB_LANDMARK =
#     f'{platlibdir}/python{VERSION_MAJOR}.{VERSION_MINOR}{ABI_THREAD}/lib-dynload'
#     （默认 lib/python3.13/lib-dynload 目录）。
# Android 的 nativeLibraryDir 是扁平目录，安装器只从 APK 的 lib/<abi>/ 抽取
# 文件名以 lib 开头、以 .so 结尾的条目（非 debuggable 包没有 gdbserver
# 例外），所以标准库 zip 在 APK 内必须叫 libpython313.zip.so 才会被解压到
# 解释器旁边。补丁一：把 ZIP_LANDMARK 改成这个精确文件名；getpath 随后通过
# search_up(executable_dir, ZIP_LANDMARK) 把 prefix 设为 nativeLibraryDir，
# 并把该 zip 追加到 module_search_paths，因此 -I（无 PYTHONHOME/PYTHONPATH）
# 也能导入标准库。
#
# 补丁二（3.13 新增的必要修复）：本构建是静态扩展、刻意不生成 lib-dynload，
# 扁平目录里也不存在 lib/python3.13/lib-dynload，所以 3.13 的 exec_prefix
# 搜索必然失败；退回到 configure 时的 EXEC_PREFIX（构建机上的安装路径）后
# 仍不满足 isdir()，于是冻结的 getpath.py 打印
# "Could not find platform dependent libraries <exec_prefix>"。即使导入可用，
# --capabilities / self-test 也会把这条警告打到 stderr。补丁在 exec_prefix
# 搜索之前加入：若 prefix 正是由旁边的 libpython313.zip.so 确定的，则令
# exec_prefix = prefix。这样 3.13 的 `if PLATSTDLIB_LANDMARK and not
# exec_prefix:` 分支整体跳过，prefix 与 exec_prefix 都是 nativeLibraryDir，
# lib-dynload 警告不再出现（静态 ssl/hashlib/socket/select 等仍在 inittab
# 中）。没有 lib-dynload 只会留下一个无害的 sys.path 项。
#
# getpath.py 由 Makefile 里的 _freeze_module 规则生成
# Python/frozen_modules/getpath.h；删除源树/构建树里的旧 header 强制用
# 打补丁后的脚本重新冻结，避免 tarball 内预生成 header 被误用。
patch_cpython_android() {
  local src="$1"
  "$PYTHON_FOR_BUILD" - "$src" <<'PYEOF'
import ast
import sys

root = sys.argv[1]
path = f"{root}/Modules/getpath.py"
with open(path, encoding="utf-8") as f:
    text = f.read()

# 3.13 adds ABI_THREAD to the POSIX zip landmark; the 3.12 pattern no longer
# matches, so a stale patch fails loudly instead of silently doing nothing.
old_zip = "    ZIP_LANDMARK = f'{platlibdir}/python{VERSION_MAJOR}{VERSION_MINOR}{ABI_THREAD}.zip'\n"
new_zip = (
    "    # [Android bundled runtime] The interpreter is packaged as\n"
    "    # libpython3.13.so in the app's nativeLibraryDir. Android's installer\n"
    "    # only extracts lib*.so entries from lib/<abi>/, so the stdlib archive\n"
    "    # is shipped as libpython313.zip.so next to the executable. Use that\n"
    "    # exact flat name as the prefix landmark (POSIX would otherwise look\n"
    "    # for lib/python313.zip under a prefix that does not exist here).\n"
    "    ZIP_LANDMARK = f'libpython{VERSION_MAJOR}{VERSION_MINOR}.zip.so'\n"
)

# getpath.py (3.13) detects exec_prefix separately via PLATSTDLIB_LANDMARK
# (platlibdir/pythonX.Y/lib-dynload), not from the stdlib zip landmark. In a
# flat static Android build that directory does not exist and the compiled-in
# EXEC_PREFIX is a build-host path, so getpath warns
# "Could not find platform dependent libraries <exec_prefix>". Initialize
# exec_prefix from the same adjacent zip that located prefix, before the
# exec_prefix search (and its warning) runs.
exec_anchor = (
    "\n\n"
    "    # Detect exec_prefix by searching from executable for the platstdlib_dir\n"
)
exec_block = (
    "    # [Android bundled runtime] The flat stdlib zip also marks the whole\n"
    "    # bundled tree. A static build has no lib/python3.13/lib-dynload, so\n"
    "    # the search below can never satisfy PLATSTDLIB_LANDMARK in a flat\n"
    "    # nativeLibraryDir and would only warn 'Could not find platform\n"
    "    # dependent libraries <exec_prefix>' (and leave exec_prefix at the\n"
    "    # build-time prefix). Initialize exec_prefix from the same adjacent\n"
    "    # zip landmark that located prefix; symlinked/intermediate prefixes\n"
    "    # are already canonicalized because prefix came from search_up().\n"
    "    if prefix and not exec_prefix and isfile(joinpath(prefix, ZIP_LANDMARK)):\n"
    "        exec_prefix = prefix\n"
    "        # Build-time marker: the frozen payload verification below asserts\n"
    "        # this name is present, proving this fix (not only the zip\n"
    "        # landmark) is linked into the shipped interpreter. No runtime effect.\n"
    "        android_exec_prefix_zip = True\n"
    "\n"
    "    # Detect exec_prefix by searching from executable for the platstdlib_dir\n"
)

changed = False
if new_zip in text:
    pass
elif text.count(old_zip) == 1:
    text = text.replace(old_zip, new_zip, 1)
    changed = True
else:
    sys.exit(
        "cpython android getpath patch: unexpected ZIP_LANDMARK layout "
        f"(pattern count={text.count(old_zip)})"
    )

if exec_block in text:
    pass
elif text.count(exec_anchor) == 1:
    text = text.replace(exec_anchor, "\n\n" + exec_block, 1)
    changed = True
else:
    sys.exit(
        "cpython android getpath patch: unexpected exec_prefix search layout "
        f"(pattern count={text.count(exec_anchor)})"
    )

if changed:
    with open(path, "w", encoding="utf-8") as f:
        f.write(text)
    print("cpython android getpath patch: Modules/getpath.py OK")
else:
    print("cpython android getpath patch: already applied")

ast.parse(text, path)
if "ZIP_LANDMARK = f'libpython{VERSION_MAJOR}{VERSION_MINOR}.zip.so'" not in text:
    sys.exit("cpython android getpath patch: postcondition failed (prefix landmark)")
if "if prefix and not exec_prefix and isfile(joinpath(prefix, ZIP_LANDMARK)):" not in text:
    sys.exit("cpython android getpath patch: postcondition failed (exec_prefix)")
PYEOF
  # Out-of-tree builds require a clean source tree (check-clean-src rejects
  # any pre-generated frozen headers); make regenerates all of them from the
  # patched getpath.py and pristine Lib/.
  rm -rf "$src/Python/frozen_modules"
}

build_python() {
  stage_done "$PYTHON_STAGE" && return
  log "构建 CPython $PYTHON_VER（$ABI，静态扩展 + bionic PIE）"

  if ! command -v "$PYTHON_FOR_BUILD" >/dev/null 2>&1; then
    echo "ERROR: PYTHON_FOR_BUILD=$PYTHON_FOR_BUILD 不在 PATH（交叉编译需要同 minor 的宿主解释器）" >&2
    exit 1
  fi
  "$PYTHON_FOR_BUILD" - "$PYTHON_MAJOR_MINOR" <<'PYEOF'
import sys
expected = tuple(int(part) for part in sys.argv[1].split("."))
if sys.version_info[:2] != expected:
    sys.exit(
        f"PYTHON_FOR_BUILD must be CPython {sys.argv[1]}.x, "
        f"got {sys.version.split()[0]}"
    )
PYEOF

  local src="$SRC_DIR/cpython-$PYTHON_VER"
  if [ ! -d "$src" ]; then
    fetch "https://www.python.org/ftp/python/$PYTHON_VER/Python-$PYTHON_VER.tar.xz" \
      "$DL_DIR/Python-$PYTHON_VER.tar.xz"
    mkdir -p "$src"
    tar -xJf "$DL_DIR/Python-$PYTHON_VER.tar.xz" --strip-components=1 -C "$src"
  fi

  patch_cpython_android "$src"

  # Android/bionic 交叉编译的 configure 探测值（与 Termux 的 CPython recipe
  # 同源）：cross compiling 时无法运行测试程序，设备文件/终端/链接/时区等
  # 探测必须显式给出；API 24 不存在的较新 bionic 入口点要强制 no，否则
  # 会按 NDK 声明的函数编译但在旧设备上运行失败。
  local config_site="$BUILD_ROOT/config.site-python-$ABI"
  cat > "$config_site" <<EOF
ac_cv_file__dev_ptmx=yes
ac_cv_file__dev_ptc=no
ac_cv_buggy_getaddrinfo=no
ac_cv_little_endian_double=yes
ac_cv_func_wcsftime=no
ac_cv_func_ftime=no
ac_cv_func_faccessat=no
ac_cv_func_link=no
ac_cv_func_linkat=no
ac_cv_header_sys_xattr_h=no
# bionic API 24 exposes the POSIX semaphore entry points, so _multiprocessing
# is auto-enabled. nova2.py is patched to a thread pool and never uses it, but
# keeping the module importable avoids breaking any plugin that imports
# multiprocessing. _posixshmem/shm_open is left to auto-detection (not needed
# and absent from API 24 headers).
ac_cv_posix_semaphores_enabled=yes
ac_cv_func_sem_open=yes
ac_cv_func_sem_timedwait=yes
ac_cv_func_sem_getvalue=yes
ac_cv_func_sem_unlink=yes
# API 24: entry points introduced by later bionic releases.
ac_cv_func_fexecve=no
ac_cv_func_getlogin_r=no
ac_cv_func_getloadavg=no
ac_cv_func_sem_clockwait=no
ac_cv_func_preadv2=no
ac_cv_func_pwritev2=no
ac_cv_func_close_range=no
ac_cv_func_copy_file_range=no
# _decimal is not needed by search plugins and its 32-bit ARM build is the
# most fragile optional module; decimal.py falls back to pure Python.
py_cv_module__decimal=n/a
# grp is auto-enabled because bionic provides getgrgid()/getgrgid_r(), but
# grpmodule.c also compiles grp.getgrall() unconditionally calling
# setgrent()/getgrent()/endgrent(). Those symbols are not in bionic's libc
# (they exist only as deprecated, feature-gated declarations and are
# meaningless on Android), so the build fails with implicit declarations
# under -Werror=implicit-function-declaration. Search plugins never need the
# Unix group database; disable it via the official py_cv_module_<name>
# configure cache mechanism (same one PY_STDLIB_MOD_SET_NA uses).
py_cv_module_grp=n/a
# pwd auto-detection is fine: CPython guards the iterator behind
# HAVE_GETPWENT, which configure reported as "no" on bionic, and the
# uid/name lookups (getpwuid/getpwnam) are present. Keep pwd available.
#
# xxlimited/xxlimited_35 are Limited-API demo modules. CPython 3.13 gates
# them on TEST_MODULES (already off via --disable-test-modules), but keep the
# explicit n/a override so no lib-dynload/*.so can appear if that gate ever
# changes: Android app data cannot dlopen them and install_python_runtime()
# rejects them; no search plugin uses them.
py_cv_module_xxlimited=n/a
py_cv_module_xxlimited_35=n/a
EOF

  # qbt-prefix also contains this install tree. On a PYTHON_STAGE miss the
  # restored prefix may still hold CPython from an older recipe, so remove
  # only prefix/python before configure/install; Qt/Boost/OpenSSL/zlib/bzip2/xz
  # installs elsewhere in the shared prefix stay intact. This prevents removed
  # or renamed stdlib files from lingering instead of relying on the 540-entry
  # zip count gate to fail afterwards.
  rm -rf "$PYTHON_HOME"

  local bdir="$WORK_DIR/cpython"
  rm -rf "$bdir"
  mkdir -p "$bdir"
  (
    cd "$bdir"
    # MODULE_BUILDTYPE=static 必须在 configure 时注入：Modules/Setup.stdlib
    # 由 config.status 依据它生成 *static* 标记；只在 make 命令行覆盖不够。
    # PY_UNSUPPORTED_OPENSSL_BUILD=static 让 configure 把 -lssl/-lcrypto 改写成
    # -l:libssl.a/-l:libcrypto.a + --exclude-libs（CPython 官方称该组合不受支持，
    # 但 Android 上静态 OpenSSL 是避免 APK 额外 NEEDED 的唯一可行路径）。
    CONFIG_SITE="$config_site" \
    MODULE_BUILDTYPE=static \
    PY_UNSUPPORTED_OPENSSL_BUILD=static \
    CC="$PY_CC" CXX="$PY_CXX" AR="$PY_AR" RANLIB="$PY_RANLIB" \
    STRIP="$PY_STRIP" NM="$PY_NM" \
    CFLAGS="$PY_CFLAGS" CPPFLAGS="$PY_CPPFLAGS" LDFLAGS="$PY_LDFLAGS" \
    PKG_CONFIG_PATH="$PREFIX_DIR/lib/pkgconfig" \
    PKG_CONFIG_LIBDIR="$PREFIX_DIR/lib/pkgconfig" \
    "$src/configure" \
      --host="$PY_TRIPLE" \
      --build=x86_64-pc-linux-gnu \
      --prefix="$PYTHON_HOME" \
      --with-build-python="$(command -v "$PYTHON_FOR_BUILD")" \
      --disable-shared \
      --without-ensurepip \
      --disable-test-modules \
      --with-openssl="$PREFIX_DIR" \
      --with-openssl-rpath=no \
      --without-readline \
      --with-system-libmpdec=no

    # Fail before the long compile if configure did not put the required
    # modules in the static table (e.g. missing bzlib.h/lzma.h/OpenSSL).
    grep -q '^\*static\*' Modules/Setup.stdlib || {
      echo "ERROR: Modules/Setup.stdlib is not *static*" >&2; exit 1;
    }
    for mod in _ssl _hashlib _socket select zlib _bz2 _lzma _json pyexpat _elementtree; do
      grep -Eq "^${mod}([[:space:]]|$)" Modules/Setup.stdlib || {
        echo "ERROR: required CPython module not enabled: $mod" >&2
        echo "---- Modules/Setup.stdlib ----" >&2
        cat Modules/Setup.stdlib >&2
        exit 1
      }
    done
    # Fail before the long compile if the grp disable knob was not honored.
    # bionic lacks setgrent/getgrent/endgrent, so an enabled grp module can
    # never compile (see CONFIG_SITE comment above). MODULE_GRP_STATE is the
    # authoritative configure result embedded in the generated Makefile.
    grp_state="$(sed -n 's/^MODULE_GRP_STATE=//p' Makefile | head -1 | tr -d "'\"")"
    if [ "$grp_state" != "n/a" ]; then
      echo "ERROR: MODULE_GRP_STATE is '$grp_state' (expected n/a); py_cv_module_grp override failed" >&2
      grep '^MODULE_GRP_STATE=' Makefile >&2 || true
      exit 1
    fi
    if grep -Eq '^grp([[:space:]]|$)' Modules/Setup.stdlib; then
      echo "ERROR: grp is still listed as a static module in Modules/Setup.stdlib" >&2
      exit 1
    fi
    # No active *shared* module may remain either: those install as
    # lib-dynload/*.so, which Android app data cannot dlopen and which
    # install_python_runtime() rejects at the very end of the build.
    bad_shared="$(awk '
      /^[[:space:]]*\*shared\*[[:space:]]*$/ { shared = 1; next }
      /^[[:space:]]*\*static\*[[:space:]]*$/ { shared = 0; next }
      shared && $0 !~ /^[[:space:]]*(#|$)/ { print }
    ' Modules/Setup.stdlib)"
    if [ -n "$bad_shared" ]; then
      echo "ERROR: Modules/Setup.stdlib still enables shared modules:" >&2
      printf '%s\n' "$bad_shared" >&2
      exit 1
    fi
    echo "grp module disabled as expected (MODULE_GRP_STATE=n/a); no shared modules" >&2
    make -j"$JOBS" MODULE_BUILDTYPE=static
    make install MODULE_BUILDTYPE=static
  )

  # 证明 getpath 补丁确实进入最终解释器。Python/frozen_modules/getpath.h
  # 不是文本：Programs/_freeze_module.py 会 compile() 再 marshal.dumps()，
  # 写成十进制字节数组 _Py_M__getpath[]（见该脚本 write_code()），所以直接
  # grep 字符串必然失败。这里按真正的格式验证：
  #   1. 解析 header 中的 _Py_M__getpath[]，marshal.loads 成 code object；
  #   2. 用 configure --with-build-python 指定的同一宿主解释器，按
  #      _freeze_module.py 完全相同的参数（mode="exec"、optimize=0、
  #      dont_inherit=True、filename="<frozen getpath>"）重新编译当前
  #      Modules/getpath.py，比较 code object 语义签名。这样 header 必须
  #      就是打过补丁的源码的冻结结果，不可能是 tarball 里的旧 header；
  #   3. 在 make install 后的解释器二进制中查找这段冻结字节。Modules/
  #      getpath.c 直接 #include 该 header，并通过
  #      PyMarshal_ReadObjectFromString 执行该数组，因此字节出现在二进制
  #      里即证明补丁已链接进最终交付的 libpython3.13.so。
  "$PYTHON_FOR_BUILD" - "$bdir/Python/frozen_modules/getpath.h" \
      "$src/Modules/getpath.py" "$PYTHON_HOME/bin/python$PYTHON_MAJOR_MINOR" <<'PYEOF'
import marshal
import re
import sys
import types

header_path, source_path, binary_path = sys.argv[1:4]

with open(header_path, "r", encoding="utf-8") as f:
    header = f.read()

match = re.search(
    r"const unsigned char _Py_M__getpath\[\]\s*=\s*\{(.*?)\}\s*;",
    header,
    re.S,
)
if match is None:
    sys.exit(f"ERROR: {header_path}: _Py_M__getpath[] array not found")

values = [int(item) for item in re.findall(r"\d+", match.group(1))]
if not values or any(value > 255 for value in values):
    sys.exit(f"ERROR: {header_path}: invalid _Py_M__getpath[] byte array")
frozen = bytes(values)

try:
    frozen_code = marshal.loads(frozen)
except Exception as exc:
    sys.exit(f"ERROR: cannot unmarshal frozen getpath payload: {exc}")
if not isinstance(frozen_code, types.CodeType):
    sys.exit("ERROR: frozen getpath payload is not a code object")
if frozen_code.co_filename != "<frozen getpath>":
    sys.exit(f"ERROR: unexpected frozen filename: {frozen_code.co_filename!r}")


def const_signature(value):
    # Compare code objects semantically (bytecode/names/line tables/consts),
    # not raw marshal bytes: marshal ref flags may legitimately differ.
    if isinstance(value, types.CodeType):
        return code_signature(value)
    if isinstance(value, tuple):
        return tuple(const_signature(item) for item in value)
    if isinstance(value, frozenset):
        return frozenset(const_signature(item) for item in value)
    if isinstance(value, slice):
        return ("slice", const_signature(value.start),
                const_signature(value.stop), const_signature(value.step))
    return value


def code_signature(code):
    return (
        code.co_argcount,
        code.co_posonlyargcount,
        code.co_kwonlyargcount,
        code.co_nlocals,
        code.co_stacksize,
        code.co_flags,
        code.co_code,
        code.co_names,
        code.co_varnames,
        code.co_freevars,
        code.co_cellvars,
        code.co_name,
        code.co_qualname,
        code.co_filename,
        code.co_firstlineno,
        code.co_linetable,
        code.co_exceptiontable,
        tuple(const_signature(item) for item in code.co_consts),
    )


# _freeze_module.py reads the source as bytes and passes them to compile().
with open(source_path, "rb") as f:
    source = f.read()
expected_code = compile(
    source, "<frozen getpath>", "exec", optimize=0, dont_inherit=True
)
if code_signature(frozen_code) != code_signature(expected_code):
    sys.exit(
        "ERROR: frozen getpath.h does not match the patched Modules/getpath.py "
        f"(re-frozen with CPython {sys.version.split()[0]})"
    )

# The semantic comparison above proves the frozen payload was built from the
# current patched source. The marker name is added by the exec_prefix hunk, so
# the header cannot be a 3.13 tarball header that only has the zip landmark
# (or a partial application); it is linked into the binary below.
if "android_exec_prefix_zip" not in frozen_code.co_names:
    sys.exit(
        "ERROR: frozen getpath does not contain the Android exec_prefix fix "
        "(android_exec_prefix_zip marker missing)"
    )

strings = set()


def collect_strings(code):
    for const in code.co_consts:
        if isinstance(const, str):
            strings.add(const)
        elif isinstance(const, types.CodeType):
            collect_strings(const)


collect_strings(frozen_code)
missing = [
    fragment for fragment in ("libpython", ".zip.so") if fragment not in strings
]
if missing:
    sys.exit(f"ERROR: frozen getpath constants miss Android zip landmark: {missing}")

with open(binary_path, "rb") as f:
    binary = f.read()
if frozen not in binary:
    sys.exit(
        "ERROR: frozen getpath bytecode is not embedded in the installed "
        f"interpreter {binary_path}"
    )

print(
    "frozen getpath verified: Android zip landmark + exec_prefix fix present, "
    f"{len(frozen)} frozen bytes embedded in {binary_path}",
    file=sys.stderr,
)
PYEOF
  mark_done "$PYTHON_STAGE"
}

# ---------------------------------------------------------------- Boost（纯头文件）
install_boost_headers() {
  stage_done boost && return
  log "安装 Boost $BOOST_VER 头文件"
  local src="$SRC_DIR/boost-$BOOST_VER"
  if [ ! -d "$src" ]; then
    local dest="$DL_DIR/boost-$BOOST_VER.tar.bz2"
    fetch "https://archives.boost.io/release/$BOOST_VER/source/boost_${BOOST_VER//./_}.tar.bz2" "$dest" ||
      fetch "https://sourceforge.net/projects/boost/files/boost/$BOOST_VER/boost_${BOOST_VER//./_}.tar.bz2/download" "$dest"
    mkdir -p "$src"
    tar -xjf "$dest" --strip-components=1 -C "$src"
  fi
  mkdir -p "$PREFIX_DIR/include"
  rm -rf "$PREFIX_DIR/include/boost"
  cp -r "$src/boost" "$PREFIX_DIR/include/"
  mark_done boost
}

# ---------------------------------------------------------------- Qt host 工具（aqt 预编译）
install_qt_host() {
  stage_done qt-host && return
  log "安装 Qt $QT_VER 桌面版 host 工具（aqt）"
  local aqt_bin=""
  if command -v aqt >/dev/null 2>&1; then
    aqt_bin="$(command -v aqt)"
  else
    # 用独立 venv 安装（路径确定；pipx 的 PIPX_BIN_DIR 在 runner 上可能不在 ~/.local/bin）
    local venv="$BUILD_ROOT/aqt-venv"
    python3 -m venv "$venv"
    "$venv/bin/pip" -q install aqtinstall
    aqt_bin="$venv/bin/aqt"
  fi
  echo "aqt: $aqt_bin" >&2
  "$aqt_bin" install-qt -O "$PREFIX_DIR/qt-host" linux desktop "$QT_VER" \
    --archives qtbase qttools icu
  # Qt 6.8 起 host 工具（moc/rcc 等）安装在 libexec/；旧版本在 bin/
  test -x "$HOST_QT/libexec/moc" || test -x "$HOST_QT/bin/moc"
  mark_done qt-host
}

# ---------------------------------------------------------------- Qt（Android 静态）
# qtbase Android 裸进程补丁：nox 以子进程运行（无 JVM），而 qtbase 的 Android
# 专属后端直接 JNI 调用 Java API，QJniEnvironment 挂接 NULL JavaVM → 空指针
# SIGSEGV（真机 code=139，已在 qemu-user + Android 系统镜像下双重复现定位）。
# 两处地雷（与 Termux qt6-qtbase 无 JVM 补丁同思路，均改为 Unix 实现）：
#
# 1. 时区：Q_OS_ANDROID 强制 QAndroidTimeZonePrivate（JNI 调
#    java/util/TimeZone.getDefault）；任何 systemTimeZone 查询必炸。
#    补丁：
#      - qtimezone.cpp          后端选择去掉 ANDROID 分支（落到 Q_OS_UNIX→QTz）
#      - qtimezoneprivate_p.h   QTzTimeZonePrivate 声明不再排除 Android
#      - corelib/CMakeLists.txt Android 也编译 qtimezoneprivate_tz.cpp
#    运行时 TZ=UTC（App 侧注入）→ POSIX 规则→有效 UTC 时区。
#
# 2. QStandardPaths：Android 实现全部经 QAndroidApplication::context() JNI；
#    QCoreApplication 构造期 Android 专属 QLoggingRegistry::initializeRules()
#    必调 QStandardPaths::locate(GenericConfigLocation, ...)（找 qtlogging.ini）
#    → 启动即炸。补丁：corelib/CMakeLists.txt 的 ANDROID 块改编译
#    qstandardpaths_unix.cpp（纯 XDG 环境变量/$HOME 实现，无 JNI）。
#
# 3. QJniObject/QJniEnvironment 空引用守卫（首炸点，三轮同源）：
#    QCoreApplicationPrivate::init() → appVersion()（Android 路径）构造临时
#    QJniObject 包裹 NULL context → 作用域结束析构时 ~QJniObjectPrivate()
#    无条件调 getJniEnv()，而 getJniEnv() 不检查 javaVM() 空指针 →
#    `vm->GetEnv()` 空指针解引用（实测 crash PC 即此处，JNI_VERSION_1_6）。
#    补丁：
#      - qjnienvironment.cpp getJniEnv()：javaVM() 为空直接返回 nullptr；
#        TLS 析构 DetachCurrentThread 同样加空守卫
#      - qjniobject.cpp ~QJniObjectPrivate()：无全局引用可释放时早退，
#        不再触碰 JNI
#
# 两个 android 原实现文件仍编译但无引用（静态库成员不进最终链接）。
patch_qt_bare_process() {
  local src="$1"
  python3 - "$src" <<'PYEOF'
import sys

root = sys.argv[1]

def patch(rel_path, replacements):
    path = f"{root}/{rel_path}"
    with open(path, encoding="utf-8") as f:
        text = f.read()
    for old, new in replacements:
        count = text.count(old)
        if count == 0:
            sys.exit(f"qtbase bare-process patch: pattern not found in {rel_path}: {old!r}")
        text = text.replace(old, new)
    with open(path, "w", encoding="utf-8") as f:
        f.write(text)
    print(f"qtbase bare-process patch: {rel_path} OK ({len(replacements)} hunk(s))")

patch("src/corelib/time/qtimezone.cpp", [
    # 两处后端选择（默认时区 + 指定 IANA id）都去掉 Android/JNI 分支
    ("#elif defined(Q_OS_ANDROID)\n    return new QAndroidTimeZonePrivate();\n", ""),
    ("#elif defined(Q_OS_ANDROID)\n    return new QAndroidTimeZonePrivate(ianaId);\n", ""),
])

patch("src/corelib/time/qtimezoneprivate_p.h", [
    ("#if defined(Q_OS_UNIX) && !defined(Q_OS_DARWIN) && !defined(Q_OS_ANDROID)\n",
     "#if defined(Q_OS_UNIX) && !defined(Q_OS_DARWIN)\n"),
])

patch("src/corelib/CMakeLists.txt", [
    # 时区：Android 也编译 tzfile 后端
    ("qt_internal_extend_target(Core CONDITION QT_FEATURE_timezone AND UNIX AND NOT ANDROID AND NOT APPLE\n    SOURCES\n        time/qtimezoneprivate_tz.cpp\n",
     "qt_internal_extend_target(Core CONDITION QT_FEATURE_timezone AND UNIX AND NOT APPLE\n    SOURCES\n        time/qtimezoneprivate_tz.cpp\n"),
    # QStandardPaths：ANDROID 块改用 Unix 实现（XDG 环境变量，无 JNI）
    ("io/qstandardpaths_android.cpp\n", "io/qstandardpaths_unix.cpp\n"),
])

patch("src/corelib/kernel/qjnienvironment.cpp", [
    # getJniEnv()：无 JVM（裸 exec）时 javaVM() 为 NULL，直接解引用 vm->GetEnv 必炸；
    # 返回 nullptr，由调用方按需判空（无 JVM 时不存在有效的 jobject/jclass，
    # 合法调用路径不会走到 env 解引用）
    ("    JavaVM *vm = QtAndroidPrivate::javaVM();\n    const jint ret = vm->GetEnv((void**)&jniEnv, JNI_VERSION_1_6);\n",
     "    JavaVM *vm = QtAndroidPrivate::javaVM();\n    if (!vm)\n        return nullptr; // bare exec (no JVM): JNI unavailable\n    const jint ret = vm->GetEnv((void**)&jniEnv, JNI_VERSION_1_6);\n"),
    # TLS 析构的 DetachCurrentThread 同样可能拿到 NULL vm（未 attach 过时不会
    # 到这，但守卫无害）
    ("        QtAndroidPrivate::javaVM()->DetachCurrentThread();\n",
     "        if (JavaVM *vm = QtAndroidPrivate::javaVM())\n            vm->DetachCurrentThread();\n"),
])

patch("src/corelib/kernel/qjniobject.cpp", [
    # ~QJniObjectPrivate()：原实现无条件 getJniEnv()（在判空之前）——
    # 包裹 NULL 对象的临时 QJniObject（如 QCoreApplication::appVersion() 的
    # context）析构即炸；无全局引用可释放时早退，不触碰 JNI
    ("    ~QJniObjectPrivate() {\n        JNIEnv *env = QJniEnvironment::getJniEnv();\n        if (m_jobject)\n            env->DeleteGlobalRef(m_jobject);\n        if (m_jclass && m_own_jclass)\n            env->DeleteGlobalRef(m_jclass);\n    }\n",
     "    ~QJniObjectPrivate() {\n        if (!m_jobject && !(m_jclass && m_own_jclass))\n            return; // nothing to release; avoids JNI (bare exec has no JVM)\n        JNIEnv *env = QJniEnvironment::getJniEnv();\n        if (!env)\n            return;\n        if (m_jobject)\n            env->DeleteGlobalRef(m_jobject);\n        if (m_jclass && m_own_jclass)\n            env->DeleteGlobalRef(m_jclass);\n    }\n"),
])

patch("src/plugins/tls/openssl/qtlsbackend_openssl.cpp", [
    # systemCaCertificates()：Android 分支经 JNI 调 QtNative.getSSLCertificates
    # （qsslsocket_openssl_android.cpp fetchSslCertificateData），Session 初始化
    # 即触发（qemu 实测第 4 崩点）。裸进程无 JVM → 改为加载 App 侧从
    # AndroidCAStore（KeyStore Java API，含用户自装证书）导出的 PEM 信任束，
    # 路径由 SSL_CERT_FILE 环境变量传入；libtorrent 的 OpenSSL 默认验证路径
    # 读同一变量（HTTPS tracker 证书校验一并修复）。变量缺失时回退空列表
    # （与旧 musl 静态版行为一致，不劣化）。
    ("#elif defined(Q_OS_ANDROID)\n    const QList<QByteArray> certData = fetchSslCertificateData();\n    for (auto certDatum : certData)\n        systemCerts.append(QSslCertificate::fromData(certDatum, QSsl::Der));\n",
     "#elif defined(Q_OS_ANDROID)\n"
     "    // bare exec (no JVM): fetchSslCertificateData() requires JNI. Load the\n"
     "    // PEM trust bundle exported by the embedding app from AndroidCAStore\n"
     "    // instead (SSL_CERT_FILE env; OpenSSL's default verify paths -- e.g.\n"
     "    // libtorrent HTTPS tracker validation -- honor the same variable).\n"
     "    const QString caBundlePath = qEnvironmentVariable(\"SSL_CERT_FILE\");\n"
     "    if (!caBundlePath.isEmpty())\n"
     "        systemCerts.append(QSslCertificate::fromPath(caBundlePath, QSsl::Pem));\n"),
])

patch("src/network/kernel/qnetworkproxy_android.cpp", [
    # QNetworkProxyFactory::systemProxyForQuery()：Android 实现经 JNI 注册/
    # 查询系统代理（ProxyInfoObject ctor callStaticMethod registerReceiver）；
    # QNetworkAccessManager 首个请求（favicon/RSS/GeoIP 下载）必触发。裸进程
    # 无 JVM → 直接报告无代理（NoProxy = 直连，与本应用无代理策略一致）
    ("    QList<QNetworkProxy> proxyList;\n    if (!proxyInfoInstance)\n        return proxyList;\n",
     "    QList<QNetworkProxy> proxyList;\n    // bare exec (no JVM): Android system proxy requires JNI; report no proxy\n    return {QNetworkProxy::NoProxy};\n    if (!proxyInfoInstance)\n        return proxyList;\n"),
])
PYEOF
}

# ---------------------------------------------------------------- libtorrent 补丁
#
# Android 假「监听 IP 失败」告警抑制：
# libtorrent 1.2 在 TORRENT_ANDROID && __ANDROID_API__ >= 24 时，enum_routes()
# 为硬编码存根（enum_net.cpp 尾部：netlink 对 app 进程不可用，上游有意放弃），
# 恒返回 operation_not_supported；reopen_listen_sockets() 把这个预期内失败发成
# listen_failed_alert（device 为空、endpoint 默认构造），qBittorrent 侧即误报：
#   Failed to listen on IP. IP: "0.0.0.0". Port: "TCP/0".
#   Reason: "Operation not supported on transport endpoint"
# 实际监听经 unspecified-address 回退正常工作（同函数 Android 分支本就以
# routes 为空为前提保留 0.0.0.0 绑定，qb WebUI/DHT/传输均正常）。补丁：Android
# 下跳过枚举且不发告警，其他平台行为不变。
patch_libtorrent_android() {
  local src="$1"
  python3 - "$src" <<'PYEOF'
import sys

root = sys.argv[1]

def patch(rel_path, replacements):
    path = f"{root}/{rel_path}"
    with open(path, encoding="utf-8") as f:
        text = f.read()
    applied = 0
    for old, new in replacements:
        if new in text:
            applied += 1
            continue  # 已应用（幂等：脚本可能对同一源码树多次执行）
        count = text.count(old)
        if count != 1:
            # libtorrent 2.x 代码布局不同：该告警抑制补丁为 1.2 专属，
            # 模式未命中时跳过（仅为噪声抑制，不影响功能），不阻断构建。
            print(f"libtorrent android patch: pattern count={count} in {rel_path}, skipped")
            continue
        text = text.replace(old, new, 1)
        applied += 1
    with open(path, "w", encoding="utf-8") as f:
        f.write(text)
    print(f"libtorrent android patch: {rel_path} {applied}/{len(replacements)} applied")

patch("src/session_impl.cpp", [
    ("\t\t\tauto const routes = enum_routes(m_io_service, ec);\n"
     "\t\t\tif (ec && m_alerts.should_post<listen_failed_alert>())\n"
     "\t\t\t{\n"
     "\t\t\t\tm_alerts.emplace_alert<listen_failed_alert>(\"\"\n"
     "\t\t\t\t\t, operation_t::enum_route, ec, socket_type_t::tcp);\n"
     "\t\t\t}\n",
     "#if defined TORRENT_ANDROID && __ANDROID_API__ >= 24\n"
     "\t\t\t// Android API >= 24: enum_routes() is a hardcoded stub that always\n"
     "\t\t\t// returns operation_not_supported (netlink is unavailable to app\n"
     "\t\t\t// processes; see enum_net.cpp). Listening still works via the\n"
     "\t\t\t// unspecified-address fallback, so this failure is expected and\n"
     "\t\t\t// benign -- suppress the listen_failed_alert that qBittorrent\n"
     "\t\t\t// otherwise logs as a CRITICAL \"Failed to listen on IP\" error.\n"
     "\t\t\tauto const routes = std::vector<ip_route>();\n"
     "#else\n"
     "\t\t\tauto const routes = enum_routes(m_io_service, ec);\n"
     "\t\t\tif (ec && m_alerts.should_post<listen_failed_alert>())\n"
     "\t\t\t{\n"
     "\t\t\t\tm_alerts.emplace_alert<listen_failed_alert>(\"\"\n"
     "\t\t\t\t\t, operation_t::enum_route, ec, socket_type_t::tcp);\n"
     "\t\t\t}\n"
     "#endif\n"),
])
PYEOF
}

build_qt_android() {
  # stage 名含补丁代数：qtbase 裸进程补丁改动后必须强制重建（源码树在
  # $PREFIX_DIR.build 不进缓存，每轮全新解压，补丁总是对 pristine 源码应用；
  # 但已安装产物与标记随 prefix 缓存恢复，仅 bump stage 名可破除跳过）
  stage_done qt-android-v2 && return
  log "构建 qtbase $QT_VER（Android $ABI 静态：Core/Network/Sql/Xml）"
  local src="$SRC_DIR/qtbase-$QT_VER"
  rm -rf "$src"
  if [ ! -d "$src" ]; then
    local major="${QT_VER%.*}"
    local tarball="qtbase-everywhere-src-$QT_VER.tar.xz"
    # Qt 会把停止维护的版本从 official_releases 挪到 archive（6.8.3 的
    # official_releases 路径已返回 404）：先取 official_releases，404 时回退 archive
    fetch "https://download.qt.io/official_releases/qt/$major/$QT_VER/submodules/$tarball" \
      "$DL_DIR/qtbase-$QT_VER.tar.xz" ||
      fetch "https://download.qt.io/archive/qt/$major/$QT_VER/submodules/$tarball" \
        "$DL_DIR/qtbase-$QT_VER.tar.xz"
    mkdir -p "$src"
    tar -xJf "$DL_DIR/qtbase-$QT_VER.tar.xz" --strip-components=1 -C "$src"
  fi
  # Android 无 JVM 的裸进程必须避开 JNI 时区/QStandardPaths 后端（见 patch_qt_bare_process 注释）
  patch_qt_bare_process "$src"
  # 用 qtbase 自带 configure 包装脚本（与上游 cross_build.sh 同源）：
  # 特性旗标由脚本翻译成正确的 QT_FEATURE_*，避免手写变量出错；
  # -- 之后是透传给 CMake 的参数（NDK 工具链 + Android 三件套）。
  local bdir="$WORK_DIR/qt"
  rm -rf "$bdir"
  mkdir -p "$bdir"
  (
    cd "$bdir"
    "$src/configure" \
      -prefix "$QT_PREFIX" \
      -qt-host-path "$HOST_QT" \
      -release -static -c++std c++17 \
      -optimize-size \
      -feature-optimize_full \
      -openssl -openssl-linked \
      -no-gui -no-dbus -no-widgets \
      -no-feature-testlib \
      -no-feature-animation \
      -nomake examples -nomake tests \
      -- \
      -DCMAKE_TOOLCHAIN_FILE="$TOOLCHAIN_FILE" \
      -DANDROID_ABI="$ABI" \
      -DANDROID_PLATFORM="$ANDROID_PLATFORM" \
      -DANDROID_STL=c++_shared \
      -DANDROID_SDK_ROOT="$ANDROID_SDK_ROOT" \
      -DCMAKE_FIND_ROOT_PATH="$PREFIX_DIR" \
      -DCMAKE_POSITION_INDEPENDENT_CODE=ON \
      -DOPENSSL_ROOT_DIR="$PREFIX_DIR" \
      -DCMAKE_PREFIX_PATH="$PREFIX_DIR" \
      "${NDK_CCACHE_ARGS[@]}"
  )
  cmake --build "$bdir" --parallel "$JOBS"
  cmake --install "$bdir"
  rm -rf "$bdir"
  mark_done qt-android-v2
}

# ---------------------------------------------------------------- libtorrent
build_libtorrent() {
  log "构建 libtorrent-rasterbar（$LT_REF）"
  local src="$SRC_DIR/libtorrent"
  if [ ! -d "$src/.git" ]; then
    git init -q "$src"
    git -C "$src" remote add origin "$LT_REPO"
    git -C "$src" fetch -q --depth 1 origin "$LT_REF"
    git -C "$src" checkout -q FETCH_HEAD
    git -C "$src" log -1 --oneline >&2 || true
  fi
  # libtorrent 2.x 的源码树含 git 子模块（deps/try_signal 等被
  # CMakeLists 直接 add_library），浅 fetch 检出不会带上它们，缺失时
  # configure 即报 "Cannot find source file: deps/try_signal/…"。
  # 1.2 系列无子模块，.gitmodules 不存在时直接跳过。
  if [ -f "$src/.gitmodules" ]; then
    git -C "$src" submodule update --init --depth 1 -- deps/try_signal deps/asio-gnutls >&2 || \
      git -C "$src" submodule update --init --depth 1 >&2
  fi
  # Android 假「监听 IP 失败」告警抑制（enum_routes 存根，见函数头注释）
  patch_libtorrent_android "$src"
  rm -rf "$WORK_DIR/libtorrent"
  # NDK 工具链把 FIND_ROOT_PATH_MODE_* 设为 ONLY（find 仅在 NDK 内搜索），
  # 必须把依赖 prefix 追加进 CMAKE_FIND_ROOT_PATH（工具链会 APPEND NDK），
  # 否则 CMAKE_PREFIX_PATH 被重根、FindBoost 等模块模式搜索全部落空。
  cmake -S "$src" -B "$WORK_DIR/libtorrent" "${cmake_common[@]}" \
    -DBUILD_SHARED_LIBS=OFF \
    -Dstatic_runtime=ON \
    -DCMAKE_CXX_STANDARD=17 \
    -DCMAKE_CXX_FLAGS="-Wno-c++11-narrowing-const-reference -Wno-c++11-narrowing" \
    -DCMAKE_PREFIX_PATH="$PREFIX_DIR" \
    -DCMAKE_FIND_ROOT_PATH="$PREFIX_DIR" \
    -DBoost_ROOT="$PREFIX_DIR" \
    -DBoost_NO_SYSTEM_PATHS=ON \
    -Dbuild_tests=OFF -Dbuild_examples=OFF -Dbuild_tools=OFF -Dpython-bindings=OFF
  cmake --build "$WORK_DIR/libtorrent" --parallel "$JOBS"
  cmake --install "$WORK_DIR/libtorrent"
  rm -rf "$WORK_DIR/libtorrent"
}

# ---------------------------------------------------------------- qbittorrent 补丁
#
# peer 黑白名单文件缺失噪声抑制：
# qbittorrent-enhanced 的 peer_filter_session_plugin 在启动时对 data 目录下的
# peer_blacklist.txt / peer_whitelist.txt 逐一检查，缺失即各记一条 NORMAL 日志：
#   'peer_blacklist.txt' doesn't exist. The corresponding filter is disabled.
#   'peer_whitelist.txt' doesn't exist. The corresponding filter is disabled.
# 该两文件为可选的进阶功能（regex 规则过滤 peer，须 adb 手工放置到应用私有
# data 目录），绝大多数用户永不创建，文件缺失即禁用本就是预期默认态——每次
# 启动刷两条日志属纯噪声。补丁：缺失时静默禁用（不发日志）；文件存在时的
# 提示（规则数 INFO / 无有效规则 WARNING）保持不变，不影响真正使用该功能的
# 用户。缓存 key 须随本补丁代数同步 bump（见 build.yml -bare-v8）。
patch_qbt_android() {
  local src="$1"
  python3 - "$src" <<'PYEOF'
import sys

root = sys.argv[1]

def patch(rel_path, replacements):
    path = f"{root}/{rel_path}"
    with open(path, encoding="utf-8") as f:
        text = f.read()
    for old, new in replacements:
        if new in text:
            continue  # 已应用（幂等：脚本可能对同一源码树多次执行）
        count = text.count(old)
        if count != 1:
            sys.exit(f"qbt android patch: pattern count={count} in {rel_path}: {old[:72]!r}")
        text = text.replace(old, new, 1)
    with open(path, "w", encoding="utf-8") as f:
        f.write(text)
    print(f"qbt android patch: {rel_path} OK")

patch("src/base/bittorrent/peer_filter_session_plugin.hpp", [
    ("  if (!QFile::exists(filter_file)) {\n"
     "    LogMsg(u\"'%1' doesn't exist. The corresponding filter is disabled.\"_s.arg(filename), Log::NORMAL);\n"
     "\n"
     "    return nullptr;\n"
     "  }\n",
     "  if (!QFile::exists(filter_file)) {\n"
     "    // [OpenListAndroid] absence is the expected default state (optional\n"
     "    // power-user feature; requires manually placing the file in the app\n"
     "    // private data dir); stay silent instead of logging on every startup.\n"
     "    // Messages for existing files (rule count / no-valid-rules warning)\n"
     "    // are unchanged.\n"
     "    return nullptr;\n"
     "  }\n"),
])
PYEOF
}

# ---------------------------------------------------------------- nova2 线程池补丁
#
# qBittorrent 的搜索编排（src/searchengine/nova3/nova2.py）默认用
# multiprocessing 的 spawn + Pool。Android 普通应用进程通常没有可写的
# /dev/shm，Pool 初始化时的 SemLock（sem_open）会以
# "OSError: [Errno 38] Function not implemented" 失败；spawn 还要求子进程
# 重新导入 __main__。搜索本身是网络 I/O 密集，线程池语义等价、启动更快、
# 内存更省，也不依赖 /dev/shm。
#
# 补丁用精确的 old/new 串并校验每处 count=1，随后做 AST 编译与禁用串检查；
# 不是未校验的 sed。若上游 nova2.py 改版导致模式失配，构建会立即失败，
# 而不是悄悄产出“看起来成功”的二进制。
patch_qbt_python_search() {
  local src="$1"
  "$PYTHON_FOR_BUILD" - "$src" <<'PYEOF'
import ast
import sys

root = sys.argv[1]
path = f"{root}/src/searchengine/nova3/nova2.py"
with open(path, encoding="utf-8") as f:
    text = f.read()

replacements = [
    (
        "import multiprocessing as MP\n",
        "import os\n",
    ),
    (
        "from collections.abc import Iterable\n",
        "from collections.abc import Iterable\n"
        "from concurrent.futures import ThreadPoolExecutor\n",
    ),
    (
        "    MAX_THREADS: int = MP.cpu_count()\n",
        "    MAX_THREADS: int = os.cpu_count() or 1\n",
    ),
    (
        "            # cannot use `forkserver` as it will interfere with `helpers.enable_socks_proxy()`\n",
        "            # Threads share the proxy setup installed by helpers.enable_socks_proxy();\n"
        "            # a spawn Pool would need /dev/shm semaphores unavailable to Android apps.\n",
    ),
    (
        "            with MP.get_context(\"spawn\").Pool(processes) as pool:\n",
        "            with ThreadPoolExecutor(max_workers=processes) as pool:\n",
    ),
]

if all(new in text for old, new in replacements):
    print("qbt nova2 thread-pool patch: already applied")
else:
    for old, new in replacements:
        count = text.count(old)
        if count != 1:
            sys.exit(
                "qbt nova2 thread-pool patch: pattern count="
                f"{count} for {old.splitlines()[0]!r}"
            )
        text = text.replace(old, new, 1)
    with open(path, "w", encoding="utf-8") as f:
        f.write(text)
    print("qbt nova2 thread-pool patch: src/searchengine/nova3/nova2.py OK")

# Postconditions: valid Python, no leftover multiprocessing API, thread pool in
# the exact map site. compile() parses only; nothing is executed.
ast.parse(text, path)
compile(text, path, "exec")
for forbidden in ("multiprocessing", "MP."):
    if forbidden in text:
        sys.exit(f"qbt nova2 thread-pool patch: leftover {forbidden!r}")
if "ThreadPoolExecutor(max_workers=processes)" not in text:
    sys.exit("qbt nova2 thread-pool patch: ThreadPoolExecutor call missing")
if "os.cpu_count() or 1" not in text:
    sys.exit("qbt nova2 thread-pool patch: os.cpu_count fallback missing")
PYEOF
}

# ---------------------------------------------------------------- qbittorrent-nox
build_qbittorrent() {
  log "构建 qbittorrent-enhanced-nox（$QBT_REF）"
  local src="$SRC_DIR/qbt"
  if [ ! -d "$src/.git" ]; then
    git init -q "$src"
    git -C "$src" remote add origin "$QBT_REPO"
    git -C "$src" fetch -q --depth 1 origin "$QBT_REF"
    git -C "$src" checkout -q FETCH_HEAD
    git -C "$src" log -1 --oneline >&2 || true
  fi
  # peer 黑白名单文件缺失噪声抑制（见 patch_qbt_android 头注释）
  patch_qbt_android "$src"
  # 搜索插件运行时：nova2.py 的 spawn Pool -> ThreadPoolExecutor（见函数头注释）
  patch_qbt_python_search "$src"
  rm -rf "$WORK_DIR/qbt"
  # PLUGINS=OFF：关闭上游 5.3 起默认开启的 Lua 插件引擎。插件只能从引擎数据
  # 目录的 plugins/*.lua 加载，而该目录是应用私有目录，WebUI / Web API 与 App
  # 都没有安装入口，Android 上无法使用；关掉省去 Lua + LuaBridge 的编译与体积。
  # 注意 nox 产物缓存 key 不含构建参数：只改这里的开关时须同步 bump android.yml
  # 里 nox 缓存 key 的版本后缀（或 QBT_REF），否则会命中旧产物。
  cmake -S "$src" -B "$WORK_DIR/qbt" \
    -G Ninja \
    -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_CXX_STANDARD=17 \
    -DCMAKE_CXX_FLAGS="-Wno-c++11-narrowing-const-reference -Wno-c++11-narrowing" \
    -DGUI=OFF -DSTACKTRACE=OFF -DTESTING=OFF -DPLUGINS=OFF \
    -DBUILD_SHARED_LIBS=OFF \
    -DCMAKE_TOOLCHAIN_FILE="$TOOLCHAIN_FILE" \
    -DANDROID_ABI="$ABI" \
    -DANDROID_PLATFORM="$ANDROID_PLATFORM" \
    -DANDROID_STL=c++_shared \
    -DCMAKE_POSITION_INDEPENDENT_CODE=ON \
    -DCMAKE_INSTALL_PREFIX="$PREFIX_DIR" \
    -DQT_HOST_PATH="$HOST_QT" \
    -DCMAKE_PREFIX_PATH="$PREFIX_DIR;$QT_PREFIX" \
    -DCMAKE_FIND_ROOT_PATH="$PREFIX_DIR;$QT_PREFIX" \
    -DBoost_ROOT="$PREFIX_DIR" \
    -DBoost_NO_SYSTEM_PATHS=ON \
    -DZLIB_ROOT="$PREFIX_DIR" \
    -DOPENSSL_ROOT_DIR="$PREFIX_DIR" \
    -DCMAKE_EXE_LINKER_FLAGS="-Wl,-z,max-page-size=16384" \
    "${NDK_CCACHE_ARGS[@]}"
  cmake --build "$WORK_DIR/qbt" --parallel "$JOBS"
  cmake --install "$WORK_DIR/qbt"
  test -f "$PREFIX_DIR/bin/qbittorrent-nox"
  rm -rf "$WORK_DIR/qbt"
}

# ---------------------------------------------------------------- 产物校验与落盘
install_output() {
  local bin="$PREFIX_DIR/bin/qbittorrent-nox"
  local out="$OUT_DIR/$ABI/libqbittorrent-nox.so"
  mkdir -p "$OUT_DIR/$ABI"

  # 捆绑 libc++_shared.so（Qt 强制 c++_shared；App 侧以 LD_LIBRARY_PATH 指向同目录）
  # 注意 sysroot 库目录名：armeabi-v7a 是 arm-linux-androideabi（无 v7a 前缀）
  local triple
  case "$ABI" in
    arm64-v8a) triple=aarch64-linux-android ;;
    armeabi-v7a) triple=arm-linux-androideabi ;;
    x86_64) triple=x86_64-linux-android ;;
  esac
  local stl="$NDK/toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/lib/$triple/libc++_shared.so"
  if [ ! -f "$stl" ]; then
    stl="$(find "$NDK/toolchains/llvm/prebuilt" -type f -name libc++_shared.so | grep "/$triple/" | head -1)"
  fi
  test -n "$stl" && test -f "$stl" || { echo "ERROR: libc++_shared.so not found in NDK ($triple)" >&2; exit 1; }
  install -m 644 "$stl" "$OUT_DIR/$ABI/libc++_shared.so"

  # strip 缩体积（无调试需求的发行形态）
  "$NDK_HOST_PREBUILT/bin/llvm-strip" "$bin"

  echo "---- file ----"
  file "$bin" >&2 || true
  echo "---- ELF header ----"
  "$NDK_HOST_PREBUILT/bin/llvm-readelf" -h "$bin" | grep -E 'Class:|Machine:|Type:' >&2 || true
  echo "---- NEEDED ----"
  "$NDK_HOST_PREBUILT/bin/llvm-readelf" -d "$bin" | grep NEEDED >&2 || echo '(no NEEDED)' >&2

  # 契约校验 1：e_type=DYN（jniLibs 打包要求）+ 含 PT_INTERP 段（证明是可执行文件；
  # PIE 与共享库的 e_type 同为 DYN，readelf 无法区分，须以 INTERP 段判别）
  local etype
  etype="$("$NDK_HOST_PREBUILT/bin/llvm-readelf" -h "$bin" | awk '/Type:/{print $2}')"
  if [ "$etype" != "DYN" ]; then
    echo "ERROR: 期望 e_type=DYN，实际: $etype" >&2
    exit 1
  fi
  if ! "$NDK_HOST_PREBUILT/bin/llvm-readelf" -l "$bin" | grep -q INTERP; then
    echo "ERROR: 无 PT_INTERP 段（是共享库而非可执行文件，无法 exec）" >&2
    exit 1
  fi
  "$NDK_HOST_PREBUILT/bin/llvm-readelf" -l "$bin" | grep -A1 INTERP >&2 || true

  # 契约校验 2：动态依赖只能是 bionic 系统库 + libc++_shared.so（出现 Qt/ssl 等即失败）
  local bad=""
  bad="$("$NDK_HOST_PREBUILT/bin/llvm-readelf" -d "$bin" \
    | sed -n 's/.*Shared library: \[\(.*\)\]/\1/p' \
    | grep -Ev "$ALLOWED_NEEDED" || true)"
  if [ -n "$bad" ]; then
    echo "ERROR: 存在非 bionic 系统库依赖：$bad" >&2
    exit 1
  fi

  # 信息项：getaddrinfo 应以动态符号导入（bionic → netd 的 DNS 通路；带版本后缀如 @LIBC）
  if "$NDK_HOST_PREBUILT/bin/llvm-readelf" --dyn-syms "$bin" 2>/dev/null | grep -q "getaddrinfo"; then
    echo "getaddrinfo: 动态导入 ✓（DNS 走 bionic/netd）" >&2
  else
    echo "WARN: 未发现 getaddrinfo 动态导入，请人工核查 QtNetwork 的 DNS 路径" >&2
  fi

  install -m 755 "$bin" "$out"
  sha256sum "$out" >&2
  ls -l "$out" >&2
}

# ---------------------------------------------------------------- CPython payload
#
# 静态扩展开关的正确性必须在这里显式验证：
#   1. makesetup 生成的 Modules/config.c 里 _PyImport_Inittab 必须有
#      {"_ssl", PyInit__ssl} 等条目（静态 builtin 表，而不是 lib-dynload）；
#   2. 对应的 PyInit_* 必须真的定义在解释器 ELF 里（链接证据）。
# 符号检查要从 llvm-nm 一次性写入文件再 grep：直接 `llvm-nm | grep -q`
# 时 grep 命中即退出，llvm-nm 收到 SIGPIPE（141），顶层 set -o pipefail 会把
# “找到了”误判成失败（CI 上十个符号全报缺失就是这个原因）。
# 优先检查未 strip 的构建树 python，安装副本仅作回退（make install 在
# Linux 分支只做 install -c，不会 strip；macOS/framework 分支才有 -s）。
verify_python_static_modules() {
  local bin="$1"
  local config_c="${2:-}"
  local modules=(
    _ssl _hashlib _socket select zlib _bz2 _lzma _json pyexpat _elementtree
  )
  local missing_inittab=()
  local missing_symbols=()
  local mod sym nm_lines
  local nm_out="$WORK_DIR/python-nm-$ABI.txt"
  local nm_err="$WORK_DIR/python-nm-$ABI.err"
  mkdir -p "$WORK_DIR"

  test -x "$bin" || { echo "ERROR: missing CPython binary: $bin" >&2; exit 1; }

  if [ -n "$config_c" ] && [ -f "$config_c" ]; then
    for mod in "${modules[@]}"; do
      if ! grep -Fq "{\"$mod\", PyInit_$mod}," "$config_c"; then
        missing_inittab+=("$mod")
      fi
    done
  else
    echo "NOTE: 生成的 Modules/config.c 不在当前构建树/prefix 中；本次以未 strip 解释器的符号表为准。" >&2
  fi

  if ! "$PY_NM" --defined-only "$bin" >"$nm_out" 2>"$nm_err"; then
    echo "ERROR: llvm-nm 无法读取 $bin" >&2
    sed -n '1,20p' "$nm_err" >&2 || true
    exit 1
  fi
  nm_lines="$(wc -l < "$nm_out")"
  if [ "$nm_lines" -eq 0 ]; then
    # .symtab 被 strip 时仍可从 .dynsym 证明符号被定义在二进制里（链接时
    # LINKFORSHARED 带 -Xlinker -export-dynamic）。这只作为缓存回退。
    if "$PY_NM" --dynamic --defined-only "$bin" >"$nm_out" 2>"$nm_err"; then
      nm_lines="$(wc -l < "$nm_out")"
    fi
  fi
  if [ "$nm_lines" -eq 0 ]; then
    echo "ERROR: $bin 没有符号表（可能已被 strip），无法证明静态扩展已链接。" >&2
    file "$bin" >&2 || true
    exit 1
  fi

  for mod in "${modules[@]}"; do
    sym="PyInit_$mod"
    if ! grep -Eq "[[:space:]][TtWw][[:space:]]${sym}$" "$nm_out"; then
      missing_symbols+=("$sym")
    fi
  done

  if [ "${#missing_inittab[@]}" -ne 0 ] || [ "${#missing_symbols[@]}" -ne 0 ]; then
    echo "ERROR: CPython 静态扩展验证失败（拒绝产出 payload）" >&2
    if [ "${#missing_inittab[@]}" -ne 0 ]; then
      echo "  未进入静态 _PyImport_Inittab: ${missing_inittab[*]}" >&2
    fi
    if [ "${#missing_symbols[@]}" -ne 0 ]; then
      echo "  解释器未定义符号: ${missing_symbols[*]}" >&2
    fi
    echo "---- file ($bin) ----" >&2
    file "$bin" >&2 || true
    echo "---- llvm-nm: $nm_lines symbols; PyInit_* (first 60) ----" >&2
    grep -m 60 -E "[[:space:]][TtWw][[:space:]]PyInit_" "$nm_out" >&2 || true
    if [ -n "$config_c" ] && [ -f "$config_c" ]; then
      echo "---- static inittab in $config_c (first 60) ----" >&2
      grep -m 60 -E '\{"[^"]+", PyInit_' "$config_c" >&2 || true
    fi
    exit 1
  fi
  echo "CPython 静态扩展检查通过（静态 inittab + 未 strip 符号表: ssl/hashlib/socket/select/zlib/bz2/lzma/json/xml）" >&2
}

install_python_runtime() {
  log "安装 CPython $PYTHON_VER 运行时（$ABI）"
  local raw="$PYTHON_HOME/bin/python$PYTHON_MAJOR_MINOR"
  local stdlib="$PYTHON_STDLIB"
  test -x "$raw" || { echo "ERROR: missing $raw" >&2; exit 1; }
  test -d "$stdlib" || { echo "ERROR: missing $stdlib" >&2; exit 1; }

  # 静态扩展构建失败时 make install 仍可能留下 lib-dynload/*.so；这类文件
  # 在 Android 上无法 dlopen（应用数据目录 W^X），必须让 CI 失败而不是
  # 带着一个“部分可用”的解释器发布。
  local dyn
  dyn="$(find "$stdlib" -type f -name '*.so' -print -quit)"
  if [ -n "$dyn" ]; then
    echo "ERROR: 发现动态扩展模块（应为静态链接）: $dyn" >&2
    exit 1
  fi

  # 优先用构建树里未 strip 的 python；config.c 也用构建树生成的那份。
  # prefix 缓存命中时构建树可能不存在，回退到安装副本和已安装的 config.c
  # （调用放在裁剪 config-* 之前，缓存里有该文件时可作为权威 inittab 证据）。
  local verify_bin="$raw"
  local verify_config="$stdlib/config-$PYTHON_MAJOR_MINOR/config.c"
  if [ -x "$WORK_DIR/cpython/python" ]; then
    verify_bin="$WORK_DIR/cpython/python"
  fi
  if [ -f "$WORK_DIR/cpython/Modules/config.c" ]; then
    verify_config="$WORK_DIR/cpython/Modules/config.c"
  fi
  verify_python_static_modules "$verify_bin" "$verify_config"

  # 精简标准库（搜索插件不需要测试、GUI、打包工具）。venv/ensurepip 依赖
  # pip/wheel；site-packages 是空目录/污染源；config-* 是构建元数据。
  local junk
  for junk in test tests idlelib tkinter turtledemo ensurepip venv lib2to3 \
              site-packages dist-packages lib-dynload; do
    rm -rf "$stdlib/$junk"
  done
  rm -f "$stdlib/turtle.py"
  rm -rf "$stdlib"/config-*
  find "$stdlib" -type d \( -name test -o -name tests \) -prune -exec rm -rf {} +
  find "$stdlib" -type d -name '__pycache__' -prune -exec rm -rf {} +
  find "$stdlib" -type f \( -name '*.pyc' -o -name '*.pyo' \) -delete

  local out="$OUT_DIR/$ABI/libpython$PYTHON_MAJOR_MINOR.so"
  mkdir -p "$OUT_DIR/$ABI"
  install -m 755 "$raw" "$out"
  "$PY_STRIP" "$out"

  echo "---- file ($out) ----" >&2
  file "$out" >&2 || true
  echo "---- ELF header ----" >&2
  "$NDK_HOST_PREBUILT/bin/llvm-readelf" -h "$out" | grep -E 'Class:|Machine:|Type:' >&2 || true
  echo "---- NEEDED ----" >&2
  "$NDK_HOST_PREBUILT/bin/llvm-readelf" -d "$out" | grep NEEDED >&2 || echo '(no NEEDED)' >&2

  # 契约：PIE 可执行文件（与引擎相同：e_type=DYN + PT_INTERP），NEEDED 仅
  # bionic 系统库。libssl/libcrypto/libz/libbz2/liblzma/libc++_shared 出现
  # 即说明静态链接假设被破坏。
  local etype
  etype="$("$NDK_HOST_PREBUILT/bin/llvm-readelf" -h "$out" | awk '/Type:/{print $2}')"
  if [ "$etype" != "DYN" ]; then
    echo "ERROR: 期望 CPython e_type=DYN，实际: $etype" >&2
    exit 1
  fi
  if ! "$NDK_HOST_PREBUILT/bin/llvm-readelf" -l "$out" | grep -q INTERP; then
    echo "ERROR: CPython 无 PT_INTERP 段（不是可 exec 的 PIE）" >&2
    exit 1
  fi
  local bad
  bad="$("$NDK_HOST_PREBUILT/bin/llvm-readelf" -d "$out" \
    | sed -n 's/.*Shared library: \[\(.*\)\]/\1/p' \
    | grep -Ev "$ALLOWED_PY_NEEDED" || true)"
  if [ -n "$bad" ]; then
    echo "ERROR: CPython 存在非 bionic 系统库依赖: $bad" >&2
    exit 1
  fi

  local bin_size
  bin_size="$(stat -c%s "$out")"
  if [ "$bin_size" -lt "$PY_BIN_MIN_BYTES" ] || [ "$bin_size" -gt "$PY_BIN_MAX_BYTES" ]; then
    echo "ERROR: libpython$PYTHON_MAJOR_MINOR.so 体积 $bin_size 不在预算 [$PY_BIN_MIN_BYTES, $PY_BIN_MAX_BYTES]" >&2
    exit 1
  fi

  # 标准库 zip：只收普通文件、固定时间戳/权限、按路径排序，得到与宿主机
  # 文件系统顺序/时间无关的稳定归档；顶层必须是 os.py/encodings，而不能
  # 多包一层 python3.13/。校验必需模块并拒绝 test/tkinter/.pyc。
  local zip="$OUT_DIR/$ABI/python$PYTHON_TAG.zip"
  "$PYTHON_FOR_BUILD" - "$stdlib" "$zip" <<'PYEOF'
import os
import sys
import zipfile

src, dst = sys.argv[1], sys.argv[2]
root = os.path.abspath(src)
entries = []
for dirpath, dirnames, filenames in os.walk(root):
    dirnames[:] = sorted(d for d in dirnames if d != "__pycache__")
    for name in sorted(filenames):
        if name.endswith((".pyc", ".pyo")):
            continue
        full = os.path.join(dirpath, name)
        if not os.path.isfile(full):
            continue
        rel = os.path.relpath(full, root).replace(os.sep, "/")
        entries.append((rel, full))
entries.sort()

required = {
    "os.py",
    "encodings/__init__.py",
    "json/__init__.py",
    "xml/etree/__init__.py",
    "xml/etree/ElementTree.py",
    "concurrent/futures/__init__.py",
    "gzip.py",
    "bz2.py",
    "lzma.py",
    "ssl.py",
    "hashlib.py",
    "socket.py",
    "selectors.py",
    "urllib/request.py",
    "http/client.py",
    "tempfile.py",
    "logging/__init__.py",
}
names = {rel for rel, _ in entries}
missing = sorted(required - names)
if missing:
    sys.exit(f"python stdlib zip: missing required modules: {missing}")

forbidden_prefixes = (
    "test/", "tests/", "idlelib/", "tkinter/", "turtledemo/",
    "ensurepip/", "venv/", "lib2to3/", "site-packages/",
    "dist-packages/", "lib-dynload/",
)
for rel in names:
    if rel.startswith("python3.") or rel.endswith((".pyc", ".pyo")):
        sys.exit(f"python stdlib zip: unexpected entry: {rel}")
    if rel.startswith(forbidden_prefixes):
        sys.exit(f"python stdlib zip: forbidden entry: {rel}")
    if any(part in ("test", "tests") for part in rel.split("/")[:-1]):
        sys.exit(f"python stdlib zip: nested test entry: {rel}")

# Pinned CPython 3.13.15 + --disable-test-modules: libinstall copies Lib/*.py
# plus the direct files of every Makefile LIBSUBDIRS entry (it does not recurse
# into __phello__/ham, idlelib/Icons, ensurepip/_bundled or venv/scripts), and
# installs LICENSE.txt + one generated _sysconfigdata_*.py. After the prune
# list above that is exactly 540 regular files (532 .py + 8 non-.py). The 3.13
# LIBSUBDIRS adds pathlib/sysconfig/_pyrepl/__phello__, and the non-.py set is
# LICENSE.txt, _pyrepl/mypy.ini, tomllib/mypy.ini, three ctypes/macholib files,
# email/architecture.rst and pydoc_data/_pydoc.css. This is the tamper-evident
# completeness check; compressed byte size is compression-dependent and is not
# a lower bound on content.
expected_entries = 540
if len(entries) != expected_entries:
    sys.exit(
        "python stdlib zip: unexpected file count after install/prune: "
        f"{len(entries)} (expected {expected_entries})"
    )

with zipfile.ZipFile(dst, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=9) as zf:
    for rel, full in entries:
        info = zipfile.ZipInfo(rel, date_time=(1980, 1, 1, 0, 0, 0))
        info.compress_type = zipfile.ZIP_DEFLATED
        info.create_system = 3
        info.external_attr = 0o100644 << 16
        with open(full, "rb") as f:
            zf.writestr(info, f.read())

# Reopen in read mode: ZipFile.testzip() is not valid on a write-mode handle.
with zipfile.ZipFile(dst, "r") as zf:
    bad = zf.testzip()
    if bad:
        sys.exit(f"python stdlib zip: corrupt entry: {bad}")
    written = set(zf.namelist())
    if "os.py" not in written or "encodings/__init__.py" not in written:
        sys.exit("python stdlib zip: archive root is not the stdlib directory")

print(f"python stdlib zip: {len(entries)} entries, top-level os.py/encodings OK")
PYEOF

  local zip_size
  zip_size="$(stat -c%s "$zip")"
  if [ "$zip_size" -gt "$PY_ZIP_MAX_BYTES" ]; then
    echo "ERROR: python$PYTHON_TAG.zip 体积 $zip_size 超过上限 $PY_ZIP_MAX_BYTES" >&2
    exit 1
  fi
  if [ $((bin_size + zip_size)) -gt "$PY_TOTAL_MAX_BYTES" ]; then
    echo "ERROR: Python payload 合计 $((bin_size + zip_size)) 超过预算 $PY_TOTAL_MAX_BYTES" >&2
    exit 1
  fi

  # APK 内 payload 名：Android 安装器只抽取 lib*.so，故标准库归档以
  # libpython313.zip.so 随 APK 分发；getpath 补丁正是找这个名字。
  install -m 644 "$zip" "$OUT_DIR/$ABI/libpython$PYTHON_TAG.zip.so"

  # 安装后的构建元数据不再需要（prefix 缓存瘦身）；运行时只需 bin + stdlib。
  rm -rf "$PYTHON_HOME/share" "$PYTHON_HOME/include" "$PYTHON_HOME/lib/pkgconfig"
  rm -f "$PYTHON_HOME/lib/libpython$PYTHON_MAJOR_MINOR.a"

  sha256sum "$out" "$zip" >&2
  ls -l "$out" "$zip" "$OUT_DIR/$ABI/libpython$PYTHON_TAG.zip.so" >&2
}

build_zlib_ng
build_openssl
verify_openssl_threads
build_bzip2
build_xz
build_python
install_boost_headers
install_qt_host
build_qt_android
build_libtorrent
build_qbittorrent
install_output
install_python_runtime

log "完成：$OUT_DIR/$ABI/libqbittorrent-nox.so + libpython$PYTHON_MAJOR_MINOR.so + python$PYTHON_TAG.zip"
