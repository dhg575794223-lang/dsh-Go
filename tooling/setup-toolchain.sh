#!/usr/bin/env bash
# Installs the Android build toolchain for dsh-app into $DEV_ROOT (user-level, no sudo):
# Temurin JDK 17, Flutter stable, Android SDK (cmdline-tools, platform, build-tools, NDK,
# emulator + x86_64 system image). Re-runnable: finished steps are skipped.
set -euo pipefail

DEV_ROOT="${DEV_ROOT:-$HOME/dev}"
[[ $DEV_ROOT == /* ]] || DEV_ROOT="$PWD/$DEV_ROOT"
FLUTTER_VERSION="${FLUTTER_VERSION:-3.47.7}"
FLUTTER_SHA256="${FLUTTER_SHA256:-af7455f540df951184c7953fbe3cf884766e7541dacf8571f9f582db03dd6230}"
CMDLINE_TOOLS_BUILD="${CMDLINE_TOOLS_BUILD:-13114758}"
SYSTEM_IMAGE="${SYSTEM_IMAGE:-system-images;android-35;google_apis;x86_64}"

JDK_DIR="$DEV_ROOT/jdk-17"
FLUTTER_DIR="$DEV_ROOT/flutter"
SDK_DIR="$DEV_ROOT/android-sdk"
DL="$DEV_ROOT/.downloads"
mkdir -p "$DEV_ROOT" "$DL"

log() { printf '[toolchain %s] %s\n' "$(date +%H:%M:%S)" "$*"; }

download_cached() (
  local destination="$1" url="$2" pending_download
  if [ -f "$destination" ]; then return; fi
  pending_download=$(mktemp "$destination.part.XXXXXX")
  trap 'rm -f -- "$pending_download"' EXIT
  trap 'exit 130' INT
  trap 'exit 143' TERM
  curl -fL --retry 5 --retry-delay 3 --retry-all-errors -o "$pending_download" "$url"
  mv -T -- "$pending_download" "$destination"
)

# A 184 MB tarball keeps dying on a single flaky TLS connection (curl error 22 / HTTP 522):
# `--retry 3` alone does not retry a mid-transfer connection drop. Resume in a loop with
# --retry-all-errors --continue-at until the byte count matches, then verify the archive is
# readable. Each mirror is tried in turn; a mirror that cannot finish hands off to the next.
#
# Validation must match the archive type: cmdline-tools is a .zip (tar cannot read zip, so
# `tar -tf` on it always fails and discards a perfectly good 164 MB download), while the JDK and
# Flutter tarballs are tar-based. A wrong validator here nukes a good file and returns failure.
archive_readable() {
  local file="$1"
  [ -s "$file" ] || return 1
  case "$file" in
    *.zip) unzip -tqq "$file" >/dev/null 2>&1 ;;
    *) tar -tf "$file" >/dev/null 2>&1 ;;
  esac
}

fetch_resilient() {
  local destination="$1"; shift
  for url in "$@"; do
    log "fetch: $url"
    local attempt=0
    while [ "$attempt" -lt 8 ]; do
      attempt=$((attempt + 1))
      if curl -fL --retry 5 --retry-delay 2 --retry-all-errors \
              --connect-timeout 20 --speed-time 60 --speed-limit 1024 \
              --continue-at - -o "$destination" "$url" 2>/dev/null; then
        break
      fi
      log "  retry $attempt for $(basename "$url")"
      sleep $((attempt * 2))
    done
    if archive_readable "$destination"; then
      return 0
    fi
    log "  mirror failed; trying next"
    rm -f "$destination"
  done
  return 1
}

install_jdk() {
  if [ -x "$JDK_DIR/bin/java" ] && [ ! -f "$JDK_DIR/.dsh-toolchain-incomplete" ]; then log "JDK present"; return; fi
  # Pin a concrete Adoptium 17 LTS build. Resolving via the Adoptium API on every run scraped a
  # TUNA index whose 184 MB tarball dropped on a flaky connection; a fixed release with the API's
  # 302 asset redirect (which lands on the GitHub release CDN) is far steadier on a hosted runner.
  local name="OpenJDK17U-jdk_x64_linux_hotspot_17.0.21.1_2.tar.gz"
  # Lead with hosts that are stable from GitHub-hosted runners (Adoptium API asset redirect and
  # the GitHub release CDN). The TUNA mirror is kept as a last-resort fallback; on a hosted runner
  # it is the one that dropped mid-transfer and cost the first build.
  local urls=(
    "https://api.adoptium.net/v3/binary/version/jdk-17.0.21.1%2B2/linux/x64/jdk/hotspot/normal/eclipse?project=jdk"
    "https://github.com/adoptium/temurin17-binaries/releases/download/jdk-17.0.21.1%2B2/$name"
    "https://mirrors.tuna.tsinghua.edu.cn/Adoptium/17/jdk/x64/linux/$name"
  )
  log "JDK: $name"
  fetch_resilient "$DL/$name" "${urls[@]}" || { log "all JDK mirrors failed"; return 1; }
  mkdir -p "$JDK_DIR"
  touch "$JDK_DIR/.dsh-toolchain-incomplete"
  tar -xzf "$DL/$name" -C "$JDK_DIR" --strip-components=1
  "$JDK_DIR/bin/java" -version
  rm -f "$JDK_DIR/.dsh-toolchain-incomplete"
}

install_flutter() {
  if [ -x "$FLUTTER_DIR/bin/flutter" ] && [ ! -f "$FLUTTER_DIR/.dsh-toolchain-incomplete" ]; then log "Flutter present"; return; fi
  local name="flutter_linux_${FLUTTER_VERSION}-stable.tar.xz"
  # googleapis (served from GitHub-runner-friendly GCS) first; flutter-io.cn is the China CDN and
  # stalled through all 8 retries on build #2 (~18 min wasted) before googleapis served in 50s.
  local mirror="https://storage.googleapis.com/flutter_infra_release/releases/stable/linux/$name"
  local primary="https://storage.flutter-io.cn/flutter_infra_release/releases/stable/linux/$name"
  log "Flutter: $name"
  fetch_resilient "$DL/$name" "$mirror" "$primary" || { log "all Flutter mirrors failed"; return 1; }
  echo "$FLUTTER_SHA256  $DL/$name" | sha256sum -c -
  mkdir -p "$FLUTTER_DIR"
  touch "$FLUTTER_DIR/.dsh-toolchain-incomplete"
  tar -xJf "$DL/$name" -C "$DEV_ROOT"
  rm -f "$FLUTTER_DIR/.dsh-toolchain-incomplete"
}

install_cmdline_tools() {
  if [ -x "$SDK_DIR/cmdline-tools/latest/bin/sdkmanager" ]; then log "cmdline-tools present"; return; fi
  local name="commandlinetools-linux-${CMDLINE_TOOLS_BUILD}_latest.zip"
  log "cmdline-tools: $name"
  fetch_resilient "$DL/$name" "https://dl.google.com/android/repository/$name" \
    "https://mirrors.cloud.tencent.com/AndroidSDK/$name" || { log "cmdline-tools download failed"; return 1; }
  unzip -tqq "$DL/$name" >/dev/null 2>&1 || { log "cmdline-tools zip corrupt"; return 1; }
  rm -rf "$DL/cmdline-tools" && mkdir -p "$SDK_DIR/cmdline-tools"
  (cd "$DL" && unzip -q -o "$name")
  rm -rf "$SDK_DIR/cmdline-tools/latest"
  mv "$DL/cmdline-tools" "$SDK_DIR/cmdline-tools/latest"
}

install_jdk & p1=$!
install_flutter & p2=$!
install_cmdline_tools & p3=$!
install_status=0
for installer_pid in "$p1" "$p2" "$p3"; do
  wait "$installer_pid" || install_status=$?
done
((install_status == 0)) || exit "$install_status"

export JAVA_HOME="$JDK_DIR"
export ANDROID_HOME="$SDK_DIR" ANDROID_SDK_ROOT="$SDK_DIR"
export PATH="$JDK_DIR/bin:$FLUTTER_DIR/bin:$SDK_DIR/cmdline-tools/latest/bin:$SDK_DIR/platform-tools:$SDK_DIR/emulator:$PATH"
# pub (the Dart registry) serves reliably from pub.flutter-io.cn; keep it. But the *storage* mirror
# (engine artifacts: flutter_embedding_debug jar, gen_snapshot, etc.) stalled with HTTP 522 on the
# foreign hosted runner, so lead storage at the official GCS host the vanilla Flutter toolchain uses.
export PUB_HOSTED_URL="https://pub.flutter-io.cn" FLUTTER_STORAGE_BASE_URL="https://storage.googleapis.com"

# Versions Flutter's Gradle plugin defaults to (compileSdk / NDK).
GRADLE_EXT=$(find "$FLUTTER_DIR/packages/flutter_tools/gradle/src/main" -name 'FlutterExtension.*' -print -quit)
NDK_VERSION=$(grep -oE 'ndkVersion[^"]*"[0-9.]+"' "$GRADLE_EXT" | grep -oE '[0-9]+\.[0-9]+\.[0-9]+' | head -1)
COMPILE_SDK=$(grep -oE 'compileSdkVersion[^0-9]*[0-9]+' "$GRADLE_EXT" | grep -oE '[0-9]+$' | head -1)
log "Flutter defaults: compileSdk=$COMPILE_SDK ndk=$NDK_VERSION"

# Building the app requires accepting the Android SDK licenses.
yes | sdkmanager --sdk_root="$SDK_DIR" --licenses >/dev/null || true
sdkmanager --sdk_root="$SDK_DIR" \
  "platform-tools" "platforms;android-${COMPILE_SDK:-36}" "build-tools;${COMPILE_SDK:-36}.0.0" \
  "ndk;${NDK_VERSION}" "cmake;3.22.1" "emulator" "$SYSTEM_IMAGE"

flutter config --no-analytics --android-sdk "$SDK_DIR" --jdk-dir "$JDK_DIR" >/dev/null
flutter precache --android
yes | flutter doctor --android-licenses >/dev/null || true
flutter doctor -v || true

cat > "$(dirname "$0")/env.sh" <<EOF
# Source this to get the dsh-app toolchain on PATH.
export JAVA_HOME="$JDK_DIR"
export ANDROID_HOME="$SDK_DIR"
export ANDROID_SDK_ROOT="$SDK_DIR"
# GitHub's ubuntu image pre-sets ANDROID_NDK_HOME/ANDROID_NDK_ROOT to its bundled NDK (27.3) under
# /usr/local/lib/android/sdk — which the "free disk space" step deletes. The native library builds
# (tawcroot, root-pty) honor ANDROID_NDK_HOME *before* ANDROID_HOME, so the stale pointer wins and
# they fail with "No such file ... /ndk/27.3.../source.properties", silently dropping
# libtawcroot.so + libdsh-pty.so from the APK. Pin both to the NDK this script actually installed.
export ANDROID_NDK_HOME="$SDK_DIR/ndk/$NDK_VERSION"
export ANDROID_NDK_ROOT="$SDK_DIR/ndk/$NDK_VERSION"
export PUB_HOSTED_URL="https://pub.flutter-io.cn"
export FLUTTER_STORAGE_BASE_URL="https://storage.googleapis.com"
export DSH_MAVEN_MIRRORS="0"
export PATH="$JDK_DIR/bin:$FLUTTER_DIR/bin:$SDK_DIR/cmdline-tools/latest/bin:$SDK_DIR/platform-tools:$SDK_DIR/emulator:\$PATH"
EOF
log "done; source tooling/env.sh"
