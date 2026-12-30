#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
ANDROID_DIR="${REPO_ROOT}/android"
BUILD_GRADLE="${ANDROID_DIR}/app/build.gradle.kts"
DIST_DIR="${REPO_ROOT}/dist"

SIGNING_VARS=(
  ANDROID_KEYSTORE_PATH
  ANDROID_KEYSTORE_PASSWORD
  ANDROID_KEY_ALIAS
  ANDROID_KEY_PASSWORD
)

set_count=0
missing_vars=()
for var_name in "${SIGNING_VARS[@]}"; do
  if [[ -n "${!var_name+x}" ]]; then
    value="${!var_name}"
    if [[ -z "${value//[[:space:]]/}" ]]; then
      echo "ERROR: ${var_name} is set but empty or blank." >&2
      exit 1
    fi
    set_count=$((set_count + 1))
  else
    missing_vars+=("${var_name}")
  fi
done
unset value

if (( set_count > 0 && set_count < ${#SIGNING_VARS[@]} )); then
  echo "ERROR: Incomplete Android signing configuration. Missing: ${missing_vars[*]}" >&2
  echo "Provide all 4 signing variables or leave all 4 unset for an unsigned build." >&2
  exit 1
fi

if (( set_count == 4 )); then
  if [[ ! -f "${ANDROID_KEYSTORE_PATH}" || ! -r "${ANDROID_KEYSTORE_PATH}" ]]; then
    echo "ERROR: ANDROID_KEYSTORE_PATH does not exist or is not a readable file." >&2
    exit 1
  fi
  IS_SIGNED=true
else
  IS_SIGNED=false
fi

if [[ -n "${RELEASE_VERSION:-}" ]]; then
  EFFECTIVE_VERSION="${RELEASE_VERSION#v}"
else
  if [[ ! -f "${BUILD_GRADLE}" ]]; then
    echo "ERROR: Gradle build file not found: ${BUILD_GRADLE}" >&2
    exit 1
  fi
  EFFECTIVE_VERSION="$(
    awk '
      /^[[:space:]]*versionName[[:space:]]*=[[:space:]]*"/ {
        line = $0
        sub(/^[^"]*"/, "", line)
        sub(/".*$/, "", line)
        print line
        exit
      }
    ' "${BUILD_GRADLE}"
  )"
  if [[ -z "${EFFECTIVE_VERSION}" ]]; then
    echo "ERROR: Failed to parse versionName from ${BUILD_GRADLE}" >&2
    exit 1
  fi
fi

if [[ -z "${EFFECTIVE_VERSION}" || ! "${EFFECTIVE_VERSION}" =~ ^[0-9A-Za-z._+-]+$ || "${EFFECTIVE_VERSION}" == .* || "${EFFECTIVE_VERSION}" == *..* ]]; then
  echo "ERROR: Invalid release version: '${EFFECTIVE_VERSION}'" >&2
  exit 1
fi

compute_sha256() {
  local file_name="$1"
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "${file_name}"
  elif command -v shasum >/dev/null 2>&1; then
    shasum -a 256 "${file_name}"
  else
    echo "ERROR: Neither sha256sum nor shasum is available." >&2
    exit 1
  fi
}

if ! command -v sha256sum >/dev/null 2>&1 && ! command -v shasum >/dev/null 2>&1; then
  echo "ERROR: Neither sha256sum nor shasum is available." >&2
  exit 1
fi

if [[ ! -x "${ANDROID_DIR}/gradlew" ]]; then
  echo "ERROR: Gradle wrapper not found or not executable: ${ANDROID_DIR}/gradlew" >&2
  exit 1
fi

if [[ "${IS_SIGNED}" == "true" ]]; then
  APK_NAME="PhotoSend-${EFFECTIVE_VERSION}-android-direct.apk"
  AAB_NAME="PhotoSend-${EFFECTIVE_VERSION}-android-play.aab"
  SRC_APK="${ANDROID_DIR}/app/build/outputs/apk/direct/release/app-direct-release.apk"
else
  APK_NAME="PhotoSend-${EFFECTIVE_VERSION}-android-direct-unsigned.apk"
  AAB_NAME="PhotoSend-${EFFECTIVE_VERSION}-android-play-unsigned.aab"
  SRC_APK="${ANDROID_DIR}/app/build/outputs/apk/direct/release/app-direct-release-unsigned.apk"
fi
SRC_AAB="${ANDROID_DIR}/app/build/outputs/bundle/playRelease/app-play-release.aab"

APK_PATH="${DIST_DIR}/${APK_NAME}"
AAB_PATH="${DIST_DIR}/${AAB_NAME}"
APK_SUM_PATH="${DIST_DIR}/${APK_NAME}.sha256"
SUMS_PATH="${DIST_DIR}/SHA256SUMS-android.txt"

echo "==> Running Android unit tests and Play manifest compliance check..."
(
  cd "${ANDROID_DIR}"
  ./gradlew testDirectDebugUnitTest testPlayDebugUnitTest verifyPlayManifestNoInstallPackages
)

echo "==> Building direct release APK and play release AAB (version ${EFFECTIVE_VERSION})..."
(
  cd "${ANDROID_DIR}"
  ./gradlew assembleDirectRelease bundlePlayRelease
)

if [[ ! -f "${SRC_APK}" ]]; then
  echo "ERROR: Expected APK output not found: ${SRC_APK}" >&2
  exit 1
fi
if [[ ! -f "${SRC_AAB}" ]]; then
  echo "ERROR: Expected AAB output not found: ${SRC_AAB}" >&2
  exit 1
fi

mkdir -p "${DIST_DIR}"
rm -f "${APK_PATH}" "${AAB_PATH}" "${APK_SUM_PATH}" "${SUMS_PATH}"
cp "${SRC_APK}" "${APK_PATH}"
cp "${SRC_AAB}" "${AAB_PATH}"

echo "==> Generating SHA-256 checksums..."
(
  cd "${DIST_DIR}"
  compute_sha256 "${APK_NAME}" > "${APK_SUM_PATH}"
  {
    cat "${APK_SUM_PATH}"
    compute_sha256 "${AAB_NAME}"
  } > "${SUMS_PATH}"
)

echo "==> Android release artifacts ready:"
echo "    APK:     ${APK_PATH}"
echo "    AAB:     ${AAB_PATH}"
echo "    APK Sum: ${APK_SUM_PATH}"
echo "    Sums:    ${SUMS_PATH}"
if [[ "${IS_SIGNED}" == "true" ]]; then
  echo "    Signing: Signed with configured Android release keystore"
else
  echo "    WARNING: UNSIGNED release artifacts generated!"
  echo "             Do NOT distribute these as a signed production release."
  echo "             Set ANDROID_KEYSTORE_PATH, ANDROID_KEYSTORE_PASSWORD, ANDROID_KEY_ALIAS,"
  echo "             and ANDROID_KEY_PASSWORD to produce signed artifacts."
fi
