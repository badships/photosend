#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
MYGO_JSON="${REPO_ROOT}/server/cmd/photosend-mac/mygo.json"
DIST_DIR="${REPO_ROOT}/dist"
APP_PATH="${DIST_DIR}/PhotoSend.app"

SIGNING_IDENTITY="${APPLE_SIGNING_IDENTITY:-}"
NOTARY_PROFILE="${APPLE_NOTARY_PROFILE:-}"

if [[ -n "${SIGNING_IDENTITY}" && -z "${SIGNING_IDENTITY//[[:space:]]/}" ]]; then
  echo "ERROR: APPLE_SIGNING_IDENTITY is set but blank" >&2
  exit 1
fi
if [[ -n "${NOTARY_PROFILE}" && -z "${NOTARY_PROFILE//[[:space:]]/}" ]]; then
  echo "ERROR: APPLE_NOTARY_PROFILE is set but blank" >&2
  exit 1
fi
if [[ -n "${NOTARY_PROFILE}" && -z "${SIGNING_IDENTITY}" ]]; then
  echo "ERROR: APPLE_NOTARY_PROFILE requires APPLE_SIGNING_IDENTITY to be set" >&2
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

ZIP_NAME="PhotoSend-${EFFECTIVE_VERSION}-macos.zip"
DMG_NAME="PhotoSend-${EFFECTIVE_VERSION}-macos.dmg"
ZIP_PATH="${DIST_DIR}/${ZIP_NAME}"
DMG_PATH="${DIST_DIR}/${DMG_NAME}"
SUMS_PATH="${DIST_DIR}/SHA256SUMS.txt"

TMP_STAGE="$(mktemp -d "${TMPDIR:-/tmp}/photosend-release.XXXXXX")"
cleanup() {
  rm -rf "${TMP_STAGE}"
}
trap cleanup EXIT

make_zip() {
  rm -f "${ZIP_PATH}"
  ditto -c -k --sequesterRsrc --keepParent "${APP_PATH}" "${ZIP_PATH}"
}

echo "==> Running build-macos.sh for version ${EFFECTIVE_VERSION}..."
APPLE_SIGNING_IDENTITY="${SIGNING_IDENTITY}" \
  RELEASE_VERSION="${EFFECTIVE_VERSION}" \
  bash "${SCRIPT_DIR}/build-macos.sh"

if [[ ! -d "${APP_PATH}" ]]; then
  echo "ERROR: Expected app bundle not found: ${APP_PATH}" >&2
  exit 1
fi

echo "==> Creating archive ${ZIP_PATH}..."
make_zip

if [[ -n "${NOTARY_PROFILE}" ]]; then
  echo "==> Submitting ${ZIP_NAME} for notarization..."
  xcrun notarytool submit "${ZIP_PATH}" --keychain-profile "${NOTARY_PROFILE}" --wait

  echo "==> Stapling and validating ${APP_PATH}..."
  xcrun stapler staple "${APP_PATH}"
  xcrun stapler validate "${APP_PATH}"
  spctl -a -vv --type execute "${APP_PATH}"

  echo "==> Re-packing stapled app into ${ZIP_PATH}..."
  make_zip
fi

echo "==> Creating DMG ${DMG_PATH}..."
DMG_STAGE="${TMP_STAGE}/dmg-root"
mkdir -p "${DMG_STAGE}"
ditto "${APP_PATH}" "${DMG_STAGE}/PhotoSend.app"
ln -s /Applications "${DMG_STAGE}/Applications"

rm -f "${DMG_PATH}"
hdiutil create -volname "PhotoSend" -srcfolder "${DMG_STAGE}" -ov -format UDZO "${DMG_PATH}"

if [[ -n "${SIGNING_IDENTITY}" ]]; then
  echo "==> Signing DMG ${DMG_PATH}..."
  codesign --force --timestamp --sign "${SIGNING_IDENTITY}" "${DMG_PATH}"
  codesign --verify --strict "${DMG_PATH}"
fi

if [[ -n "${NOTARY_PROFILE}" ]]; then
  echo "==> Submitting ${DMG_NAME} for notarization..."
  xcrun notarytool submit "${DMG_PATH}" --keychain-profile "${NOTARY_PROFILE}" --wait

  echo "==> Stapling and validating ${DMG_PATH}..."
  xcrun stapler staple "${DMG_PATH}"
  xcrun stapler validate "${DMG_PATH}"
  spctl -a -vv --type open --context context:primary-signature "${DMG_PATH}"
fi

echo "==> Generating ${SUMS_PATH}..."
(
  cd "${DIST_DIR}"
  shasum -a 256 "${ZIP_NAME}" "${DMG_NAME}" > "${SUMS_PATH}"
)

echo "==> Release artifacts ready:"
echo "    App:  ${APP_PATH}"
echo "    Zip:  ${ZIP_PATH}"
echo "    DMG:  ${DMG_PATH}"
echo "    Sums: ${SUMS_PATH}"
if [[ -z "${SIGNING_IDENTITY}" ]]; then
  echo "    Note: Built with ad-hoc signature (signing and notarization skipped)"
elif [[ -z "${NOTARY_PROFILE}" ]]; then
  echo "    Note: Signed with Developer ID (notarization skipped; APPLE_NOTARY_PROFILE not set)"
else
  echo "    Note: Signed, notarized, stapled, and Gatekeeper-verified"
fi
