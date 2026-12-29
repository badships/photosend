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

check_plist_equals() {
  local key="$1"
  local expected="$2"
  local val
  if ! val="$(/usr/libexec/PlistBuddy -c "Print :${key}" "${INFO_PLIST}" 2>/dev/null)"; then
    echo "ERROR: Info.plist missing required key: ${key}" >&2
    exit 1
  fi
  if [[ "${val}" != "${expected}" ]]; then
    echo "ERROR: Info.plist ${key} must be ${expected}, got: ${val}" >&2
    exit 1
  fi
}

check_plist_nonempty() {
  local key="$1"
  local val
  if ! val="$(/usr/libexec/PlistBuddy -c "Print :${key}" "${INFO_PLIST}" 2>/dev/null)"; then
    echo "ERROR: Info.plist missing required key: ${key}" >&2
    exit 1
  fi
  if [[ -z "${val//[[:space:]]/}" ]]; then
    echo "ERROR: Info.plist key ${key} must be non-empty" >&2
    exit 1
  fi
}

EXPECTED_BUNDLE_ID="io.photosend.receiver"
check_plist_equals "CFBundleIdentifier" "${EXPECTED_BUNDLE_ID}"
check_plist_equals "LSUIElement" "true"
check_plist_nonempty "NSPhotoLibraryUsageDescription"
check_plist_nonempty "NSPhotoLibraryAddUsageDescription"
check_plist_nonempty "NSLocalNetworkUsageDescription"

codesign --verify --deep --strict "${DEST_APP}"

SIGN_INFO=""
if ! SIGN_INFO="$(codesign -dv "${DEST_APP}" 2>&1)"; then
  echo "ERROR: codesign -dv failed for ${DEST_APP}:" >&2
  echo "${SIGN_INFO}" >&2
  exit 1
fi
if ! grep -Fxq "Signature=adhoc" <<<"${SIGN_INFO}"; then
  echo "ERROR: Expected ad-hoc signature (Signature=adhoc) for ${DEST_APP}, got:" >&2
  echo "${SIGN_INFO}" >&2
  exit 1
fi
if grep -q "^Authority=" <<<"${SIGN_INFO}"; then
  echo "ERROR: Unexpected Authority entry found in ${DEST_APP}; expected ad-hoc signature only:" >&2
  echo "${SIGN_INFO}" >&2
  exit 1
fi

ENTITLEMENTS_PLIST="${TMP_OUT}/entitlements.plist"
ENTITLEMENTS_ERR="${TMP_OUT}/entitlements.err"
if ! codesign -d --entitlements - --xml "${DEST_APP}" >"${ENTITLEMENTS_PLIST}" 2>"${ENTITLEMENTS_ERR}"; then
  echo "ERROR: codesign -d --entitlements failed for ${DEST_APP}:" >&2
  cat "${ENTITLEMENTS_ERR}" >&2
  exit 1
fi
if [[ ! -s "${ENTITLEMENTS_PLIST}" ]]; then
  echo "ERROR: Extracted entitlements XML is empty for ${DEST_APP}" >&2
  exit 1
fi

EXPECTED_ENTITLEMENT_KEY="com.apple.security.personal-information.photos-library"
ENTITLEMENT_VAL=""
if ! ENTITLEMENT_VAL="$(/usr/libexec/PlistBuddy -c "Print :${EXPECTED_ENTITLEMENT_KEY}" "${ENTITLEMENTS_PLIST}" 2>/dev/null)"; then
  echo "ERROR: Codesign entitlements missing required key: ${EXPECTED_ENTITLEMENT_KEY}" >&2
  exit 1
fi
if [[ "${ENTITLEMENT_VAL}" != "true" ]]; then
  echo "ERROR: Codesign entitlement ${EXPECTED_ENTITLEMENT_KEY} must be true, got: ${ENTITLEMENT_VAL}" >&2
  exit 1
fi

echo "==> Build and verification succeeded:"
echo "    App:    ${DEST_APP}"
echo "    Binary: ${MAIN_BIN}"
echo "    Dylib:  ${SWIFT_DYLIB}"
echo "    Plist:  ${INFO_PLIST} (CFBundleIdentifier=${EXPECTED_BUNDLE_ID}, LSUIElement=true, usage descriptions non-empty)"
echo "    Sign:   codesign --verify --deep --strict OK; Signature=adhoc verified (no Authority)"
echo "    Ents:   ${EXPECTED_ENTITLEMENT_KEY}=true verified"
