#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
APP_DIR="${REPO_ROOT}/server/cmd/photosend-mac"
DEST_DIR="${REPO_ROOT}/dist"
DEST_APP="${DEST_DIR}/PhotoSend.app"

TMP_OUT="$(mktemp -d "${TMPDIR:-/tmp}/photosend-build.XXXXXX")"
cleanup() {
  rm -rf "${TMP_OUT}"
}
trap cleanup EXIT

echo "==> Building PhotoSend.app with ad-hoc signing..."
(
  cd "${APP_DIR}"
  go tool mygo build -skip-dmg -skip-notarize -sign - -o "${TMP_OUT}"
)

BUILT_APP="$(find "${TMP_OUT}" -maxdepth 3 -type d -name "PhotoSend.app" | head -n 1)"
if [[ -z "${BUILT_APP}" ]]; then
  echo "ERROR: mygo build did not produce PhotoSend.app under ${TMP_OUT}" >&2
  exit 1
fi

mkdir -p "${DEST_DIR}"
rm -rf "${DEST_APP}"
ditto "${BUILT_APP}" "${DEST_APP}"

echo "==> Verifying ${DEST_APP}..."

MAIN_BIN="${DEST_APP}/Contents/MacOS/PhotoSend"
if [[ ! -x "${MAIN_BIN}" ]]; then
  echo "ERROR: Missing or non-executable binary: ${MAIN_BIN}" >&2
  exit 1
fi

SWIFT_DYLIB="${DEST_APP}/Contents/Frameworks/libApplephotos.dylib"
if [[ ! -f "${SWIFT_DYLIB}" ]]; then
  echo "ERROR: Missing Swift native library: ${SWIFT_DYLIB}" >&2
  exit 1
fi

INFO_PLIST="${DEST_APP}/Contents/Info.plist"
if [[ ! -f "${INFO_PLIST}" ]]; then
  echo "ERROR: Missing Info.plist: ${INFO_PLIST}" >&2
  exit 1
fi

check_plist_key() {
  local key="$1"
  if ! /usr/libexec/PlistBuddy -c "Print :${key}" "${INFO_PLIST}" >/dev/null 2>&1; then
    echo "ERROR: Info.plist missing required key: ${key}" >&2
    exit 1
  fi
}

check_plist_key "LSUIElement"
LSUI_VAL="$(/usr/libexec/PlistBuddy -c "Print :LSUIElement" "${INFO_PLIST}")"
if [[ "${LSUI_VAL}" != "true" ]]; then
  echo "ERROR: Info.plist LSUIElement must be true, got: ${LSUI_VAL}" >&2
  exit 1
fi

check_plist_key "NSPhotoLibraryUsageDescription"
check_plist_key "NSPhotoLibraryAddUsageDescription"
check_plist_key "NSLocalNetworkUsageDescription"

codesign --verify --deep --strict "${DEST_APP}"

echo "==> Build and verification succeeded:"
echo "    App:    ${DEST_APP}"
echo "    Binary: ${MAIN_BIN}"
echo "    Dylib:  ${SWIFT_DYLIB}"
echo "    Plist:  ${INFO_PLIST} (LSUIElement=true + Photo/LocalNetwork usage keys verified)"
echo "    Sign:   codesign --verify --deep --strict OK"
