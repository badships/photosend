package core

import (
	"context"
	"net/http"
	"testing"

	"github.com/badships/photosend/server/internal/protocol"
	"github.com/badships/photosend/server/internal/store"
)

func TestPairDedupSameDeviceIDUpdatesNameAndRotatesToken(t *testing.T) {
	env := newTestEnv(t, 0, false, nil)
	ctx := context.Background()
	checkReq := protocol.FingerprintCheckRequest{Hashes: []string{sha256Hex([]byte("pair-dedup-check"))}}

	first := env.pairDevice("dev-phone-x", "Phone X")
	if first.DeviceID != "dev-phone-x" {
		t.Fatalf("first device_id=%q want=%q", first.DeviceID, "dev-phone-x")
	}

	resp, body := env.doJSON(http.MethodPost, "/api/v1/fingerprints/check", first.DeviceToken, checkReq)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("first token check failed: status=%d body=%s", resp.StatusCode, string(body))
	}

	// Re-pair the exact same device_id with a new name.
	second := env.pairDevice("dev-phone-x", "Phone X Renamed")
	if second.DeviceID != first.DeviceID {
		t.Fatalf("second device_id=%q want=%q", second.DeviceID, first.DeviceID)
	}
	if second.DeviceToken == first.DeviceToken {
		t.Fatalf("expected re-pairing to rotate device_token")
	}

	devices, err := env.engine.ListDevices(ctx)
	if err != nil {
		t.Fatalf("list devices: %v", err)
	}
	if len(devices) != 1 {
		t.Fatalf("expected 1 device after re-pair, got %d: %+v", len(devices), devices)
	}
	if devices[0].DeviceID != "dev-phone-x" {
		t.Fatalf("device_id=%q want=%q", devices[0].DeviceID, "dev-phone-x")
	}
	if devices[0].DeviceName != "Phone X Renamed" {
		t.Fatalf("device_name=%q want=%q", devices[0].DeviceName, "Phone X Renamed")
	}
	if devices[0].RevokedAt != nil {
		t.Fatalf("expected active device (revoked_at=nil), got %v", devices[0].RevokedAt)
	}

	// Old token must be invalidated immediately; new token must succeed.
	resp, body = env.doJSON(http.MethodPost, "/api/v1/fingerprints/check", first.DeviceToken, checkReq)
	assertErrorCode(t, resp, body, http.StatusUnauthorized, protocol.ErrorCodeUnauthorized)

	resp, body = env.doJSON(http.MethodPost, "/api/v1/fingerprints/check", second.DeviceToken, checkReq)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("rotated token check failed: status=%d body=%s", resp.StatusCode, string(body))
	}
}

func TestPairDedupRevokedDeviceRestoresSingleRecord(t *testing.T) {
	env := newTestEnv(t, 0, false, nil)
	ctx := context.Background()
	checkReq := protocol.FingerprintCheckRequest{Hashes: []string{sha256Hex([]byte("pair-dedup-revoked"))}}

	first := env.pairDevice("dev-phone-x", "Phone X")
	if err := env.engine.RevokeDevice(ctx, first.DeviceID); err != nil {
		t.Fatalf("revoke device: %v", err)
	}

	resp, body := env.doJSON(http.MethodPost, "/api/v1/fingerprints/check", first.DeviceToken, checkReq)
	assertErrorCode(t, resp, body, http.StatusUnauthorized, protocol.ErrorCodeUnauthorized)

	// Re-pairing a revoked device restores it in place without duplicating rows.
	restored := env.pairDevice("dev-phone-x", "Phone X Restored")
	if restored.DeviceID != first.DeviceID {
		t.Fatalf("restored device_id=%q want=%q", restored.DeviceID, first.DeviceID)
	}
	if restored.DeviceToken == first.DeviceToken {
		t.Fatalf("expected re-pairing revoked device to issue a new token")
	}

	devices, err := env.engine.ListDevices(ctx)
	if err != nil {
		t.Fatalf("list devices: %v", err)
	}
	if len(devices) != 1 {
		t.Fatalf("expected 1 device after restoring revoked device, got %d: %+v", len(devices), devices)
	}
	if devices[0].DeviceID != "dev-phone-x" {
		t.Fatalf("device_id=%q want=%q", devices[0].DeviceID, "dev-phone-x")
	}
	if devices[0].DeviceName != "Phone X Restored" {
		t.Fatalf("device_name=%q want=%q", devices[0].DeviceName, "Phone X Restored")
	}
	if devices[0].RevokedAt != nil {
		t.Fatalf("expected revoked_at to be cleared on re-pair, got %v", devices[0].RevokedAt)
	}

	resp, body = env.doJSON(http.MethodPost, "/api/v1/fingerprints/check", first.DeviceToken, checkReq)
	assertErrorCode(t, resp, body, http.StatusUnauthorized, protocol.ErrorCodeUnauthorized)

	resp, body = env.doJSON(http.MethodPost, "/api/v1/fingerprints/check", restored.DeviceToken, checkReq)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("restored token check failed: status=%d body=%s", resp.StatusCode, string(body))
	}
}

func TestPairDedupMultipleDevicesRemainIndependent(t *testing.T) {
	env := newTestEnv(t, 0, false, nil)
	ctx := context.Background()
	checkReq := protocol.FingerprintCheckRequest{Hashes: []string{sha256Hex([]byte("pair-dedup-multi"))}}

	phoneX1 := env.pairDevice("dev-phone-x", "Phone X")
	phoneY := env.pairDevice("dev-phone-y", "Phone Y")
	if phoneX1.DeviceToken == phoneY.DeviceToken {
		t.Fatalf("expected distinct tokens for different devices")
	}

	// Re-pair Phone X and rotate its token; Phone Y must remain unaffected.
	phoneX2 := env.pairDevice("dev-phone-x", "Phone X Updated")
	if phoneX2.DeviceToken == phoneX1.DeviceToken {
		t.Fatalf("expected Phone X token rotation on re-pair")
	}

	devices, err := env.engine.ListDevices(ctx)
	if err != nil {
		t.Fatalf("list devices: %v", err)
	}
	if len(devices) != 2 {
		t.Fatalf("expected 2 independent devices, got %d: %+v", len(devices), devices)
	}

	byID := make(map[string]store.Device, len(devices))
	for _, d := range devices {
		byID[d.DeviceID] = d
	}

	devX, ok := byID["dev-phone-x"]
	if !ok || devX.DeviceName != "Phone X Updated" || devX.RevokedAt != nil {
		t.Fatalf("unexpected Phone X record: %+v (found=%v)", devX, ok)
	}
	devY, ok := byID["dev-phone-y"]
	if !ok || devY.DeviceName != "Phone Y" || devY.RevokedAt != nil {
		t.Fatalf("unexpected Phone Y record: %+v (found=%v)", devY, ok)
	}

	resp, body := env.doJSON(http.MethodPost, "/api/v1/fingerprints/check", phoneX1.DeviceToken, checkReq)
	assertErrorCode(t, resp, body, http.StatusUnauthorized, protocol.ErrorCodeUnauthorized)

	resp, body = env.doJSON(http.MethodPost, "/api/v1/fingerprints/check", phoneX2.DeviceToken, checkReq)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("Phone X rotated token check failed: status=%d body=%s", resp.StatusCode, string(body))
	}

	resp, body = env.doJSON(http.MethodPost, "/api/v1/fingerprints/check", phoneY.DeviceToken, checkReq)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("Phone Y token should remain valid: status=%d body=%s", resp.StatusCode, string(body))
	}
}
