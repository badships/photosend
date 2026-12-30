#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
APP_DIR="${REPO_ROOT}/server/cmd/photosend-mac"
MYGO_JSON="${APP_DIR}/mygo.json"
ENTITLEMENTS_FILE="${APP_DIR}/entitlements.plist"
DEST_DIR="${REPO_ROOT}/dist"
DEST_APP="${DEST_DIR}/PhotoSend.app"

EXPECTED_BUNDLE_ID="com.badships.photosend"
EXPECTED_ENTITLEMENT_KEY="com.apple.security.personal-information.photos-library"

SIGNING_IDENTITY="${APPLE_SIGNING_IDENTITY:-}"
if [[ -n "${SIGNING_IDENTITY}" && -z "${SIGNING_IDENTITY//[[:space:]]/}" ]]; then
  echo "ERROR: APPLE_SIGNING_IDENTITY is set but blank" >&2
  exit 1
fi

if [[ -n "${RELEASE_VERSION:-}" ]]; then
  EFFECTIVE_VERSION="${RELEASE_VERSION#v}"
else
  if ! EFFECTIVE_VERSION="$(/usr/bin/plutil -extract version raw "${MYGO_JSON}" 2>/dev/null)"; then
    echo "ERROR: Failed to read version from ${MYGO_JSON}" >&2
    exit 1
  fi
fi

if [[ -z "${EFFECTIVE_VERSION}" || ! "${EFFECTIVE_VERSION}" =~ ^[0-9A-Za-z._+-]+$ || "${EFFECTIVE_VERSION}" == .* || "${EFFECTIVE_VERSION}" == *..* ]]; then
  echo "ERROR: Invalid release version: '${EFFECTIVE_VERSION}'" >&2
  exit 1
fi

if [[ -n "${SIGNING_IDENTITY}" && ! -f "${ENTITLEMENTS_FILE}" ]]; then
  echo "ERROR: Missing entitlements file: ${ENTITLEMENTS_FILE}" >&2
  exit 1
fi

TMP_OUT="$(mktemp -d "${TMPDIR:-/tmp}/photosend-build.XXXXXX")"
cleanup() {
  rm -rf "${TMP_OUT}"
}
trap cleanup EXIT

if [[ -n "${SIGNING_IDENTITY}" ]]; then
  echo "==> Building PhotoSend.app v${EFFECTIVE_VERSION} with Developer ID signing..."
  MYGO_SIGN_ARG="${SIGNING_IDENTITY}"
else
  echo "==> Building PhotoSend.app v${EFFECTIVE_VERSION} with ad-hoc signing..."
  MYGO_SIGN_ARG="-"
fi

(
  cd "${APP_DIR}"
  go tool mygo build -skip-dmg -skip-notarize -version "${EFFECTIVE_VERSION}" -sign "${MYGO_SIGN_ARG}" -o "${TMP_OUT}"
)

BUILT_APP="$(find "${TMP_OUT}" -maxdepth 3 -type d -name "PhotoSend.app" | head -n 1)"
if [[ -z "${BUILT_APP}" ]]; then
  echo "ERROR: mygo build did not produce PhotoSend.app under ${TMP_OUT}" >&2
  exit 1
fi

mkdir -p "${DEST_DIR}"
rm -rf "${DEST_APP}"
ditto "${BUILT_APP}" "${DEST_APP}"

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

if [[ -n "${SIGNING_IDENTITY}" ]]; then
  echo "==> Re-signing nested dylibs and app bundle with hardened runtime and timestamp..."
  while IFS= read -r -d '' nested_dylib; do
    codesign --force --options runtime --timestamp --sign "${SIGNING_IDENTITY}" "${nested_dylib}"
  done < <(find "${DEST_APP}/Contents/Frameworks" -type f -name "*.dylib" -print0 2>/dev/null)

  codesign --force --options runtime --timestamp \
    --entitlements "${ENTITLEMENTS_FILE}" \
    --sign "${SIGNING_IDENTITY}" "${DEST_APP}"
fi

echo "==> Verifying ${DEST_APP}..."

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

check_plist_equals "CFBundleIdentifier" "${EXPECTED_BUNDLE_ID}"
check_plist_equals "CFBundleShortVersionString" "${EFFECTIVE_VERSION}"
check_plist_equals "LSUIElement" "true"
check_plist_nonempty "NSPhotoLibraryUsageDescription"
check_plist_nonempty "NSPhotoLibraryAddUsageDescription"
check_plist_nonempty "NSLocalNetworkUsageDescription"

codesign --verify --deep --strict "${DEST_APP}"

verify_developer_id_signature() {
  local target="$1"
  local info
  if ! info="$(codesign -dv --verbose=4 "${target}" 2>&1)"; then
    echo "ERROR: codesign -dv failed for ${target}:" >&2
    echo "${info}" >&2
    exit 1
  fi
  if grep -Fxq "Signature=adhoc" <<<"${info}"; then
    echo "ERROR: Unexpected ad-hoc signature on ${target}; expected Developer ID signature:" >&2
    echo "${info}" >&2
    exit 1
  fi
  if ! grep -q "^Authority=" <<<"${info}"; then
    echo "ERROR: Missing Authority entry in signature for ${target}:" >&2
    echo "${info}" >&2
    exit 1
  fi
  if ! grep -Eq "flags=.*\(([^)]*,)?runtime(,[^)]*)?\)" <<<"${info}"; then
    echo "ERROR: Hardened runtime flag missing for ${target}:" >&2
    echo "${info}" >&2
    exit 1
  fi
  if ! grep -q "^Timestamp=" <<<"${info}"; then
    echo "ERROR: Secure timestamp missing for ${target}:" >&2
    echo "${info}" >&2
    exit 1
  fi
}

if [[ -n "${SIGNING_IDENTITY}" ]]; then
  codesign --verify --strict "${SWIFT_DYLIB}"
  verify_developer_id_signature "${SWIFT_DYLIB}"
  verify_developer_id_signature "${DEST_APP}"
  SIGN_SUMMARY="codesign --verify --deep --strict OK; Developer ID Authority + hardened runtime + timestamp verified"
else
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
  SIGN_SUMMARY="codesign --verify --deep --strict OK; Signature=adhoc verified (no Authority)"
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
echo "    Plist:  ${INFO_PLIST} (CFBundleIdentifier=${EXPECTED_BUNDLE_ID}, CFBundleShortVersionString=${EFFECTIVE_VERSION}, LSUIElement=true, usage descriptions non-empty)"
echo "    Sign:   ${SIGN_SUMMARY}"
echo "    Ents:   ${EXPECTED_ENTITLEMENT_KEY}=true verified"
