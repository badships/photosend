package core

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/badships/photosend/server/internal/protocol"
	"github.com/badships/photosend/server/internal/sink"
	"github.com/badships/photosend/server/internal/staging"
	"github.com/badships/photosend/server/internal/store"
	"github.com/badships/photosend/server/native/applephotos"
	"github.com/egoist/mygo/native"
)

type testEnv struct {
	t       *testing.T
	engine  *Engine
	store   *store.Store
	staging *staging.Manager
	sink    *sink.LocalFolderSink
	destDir string
	baseURL string
	client  *http.Client
	clock   *fakeClock
}

type fakeClock struct {
	mu  sync.Mutex
	now time.Time
}

func (c *fakeClock) Now() time.Time {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.now
}

func (c *fakeClock) Advance(d time.Duration) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.now = c.now.Add(d)
}

func newTestEnv(t *testing.T, quotaBytes int64, useDeviceSubdir bool, overrideDest sink.Destination) *testEnv {
	t.Helper()
	tmp := t.TempDir()
	dbPath := filepath.Join(tmp, "photosend.db")
	stageDir := filepath.Join(tmp, "staging")
	destDir := filepath.Join(tmp, "dest")

	clock := &fakeClock{now: time.Now()}

	st, err := store.Open(dbPath)
	if err != nil {
		t.Fatalf("open store: %v", err)
	}
	t.Cleanup(func() { _ = st.Close() })

	mgr, err := staging.NewManager(staging.Options{
		Dir:        stageDir,
		QuotaBytes: quotaBytes,
		Now:        clock.Now,
	})
	if err != nil {
		t.Fatalf("new staging manager: %v", err)
	}

	localSink, err := sink.NewLocalFolderSink(destDir, useDeviceSubdir)
	if err != nil {
		t.Fatalf("new local folder sink: %v", err)
	}

	dest := sink.Destination(localSink)
	if overrideDest != nil {
		dest = overrideDest
	}

	eng, err := NewEngine(Config{
		ReceiverName: "Living Room Receiver",
		Store:        st,
		Staging:      mgr,
		Destination:  dest,
		Now:          clock.Now,
	})
	if err != nil {
		t.Fatalf("new engine: %v", err)
	}

	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("listen: %v", err)
	}

	done := make(chan error, 1)
	go func() {
		done <- eng.Serve(ln)
	}()

	t.Cleanup(func() {
		ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		_ = eng.Shutdown(ctx)
		if err := <-done; err != nil && !errors.Is(err, http.ErrServerClosed) {
			t.Errorf("server exited with unexpected error: %v", err)
		}
	})

	return &testEnv{
		t:       t,
		engine:  eng,
		store:   st,
		staging: mgr,
		sink:    localSink,
		destDir: destDir,
		baseURL: "http://" + ln.Addr().String(),
		client:  &http.Client{Timeout: 10 * time.Second},
		clock:   clock,
	}
}

func sha256Hex(data []byte) string {
	sum := sha256.Sum256(data)
	return hex.EncodeToString(sum[:])
}

func (e *testEnv) doJSON(method, path, token string, body any) (*http.Response, []byte) {
	e.t.Helper()
	var reader io.Reader
	if body != nil {
		raw, err := json.Marshal(body)
		if err != nil {
			e.t.Fatalf("marshal request: %v", err)
		}
		reader = bytes.NewReader(raw)
	}
	return e.doRaw(method, path, token, protocol.ContentTypeJSON, reader)
}

func (e *testEnv) doRaw(method, path, token, contentType string, body io.Reader) (*http.Response, []byte) {
	e.t.Helper()
	req, err := http.NewRequest(method, e.baseURL+path, body)
	if err != nil {
		e.t.Fatalf("new request %s %s: %v", method, path, err)
	}
	if contentType != "" {
		req.Header.Set("Content-Type", contentType)
	}
	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
	}
	resp, err := e.client.Do(req)
	if err != nil {
		e.t.Fatalf("do request %s %s: %v", method, path, err)
	}
	defer resp.Body.Close()
	data, err := io.ReadAll(resp.Body)
	if err != nil {
		e.t.Fatalf("read response %s %s: %v", method, path, err)
	}
	if got := resp.Header.Get("Content-Type"); got != protocol.ContentTypeJSON {
		e.t.Errorf("%s %s: got Content-Type %q, want %q", method, path, got, protocol.ContentTypeJSON)
	}
	return resp, data
}

func assertErrorCode(t *testing.T, resp *http.Response, body []byte, wantStatus int, wantCode protocol.ErrorCode) protocol.ErrorResponse {
	t.Helper()
	if resp.StatusCode != wantStatus {
		t.Fatalf("status=%d want=%d body=%s", resp.StatusCode, wantStatus, string(body))
	}
	var errResp protocol.ErrorResponse
	if err := json.Unmarshal(body, &errResp); err != nil {
		t.Fatalf("unmarshal error response: %v body=%s", err, string(body))
	}
	if errResp.Error.Code != wantCode {
		t.Fatalf("error.code=%q want=%q body=%s", errResp.Error.Code, wantCode, string(body))
	}
	if errResp.Error.Message == "" {
		t.Fatalf("error.message must be non-empty: %s", string(body))
	}
	return errResp
}

func (e *testEnv) pairDevice(deviceID, deviceName string) protocol.PairResponse {
	e.t.Helper()
	resp, body := e.doJSON(http.MethodPost, "/api/v1/pair", "", protocol.PairRequest{
		PairingToken: e.engine.PairingToken(),
		DeviceID:     deviceID,
		DeviceName:   deviceName,
	})
	if resp.StatusCode != http.StatusOK {
		e.t.Fatalf("pair failed: status=%d body=%s", resp.StatusCode, string(body))
	}
	var out protocol.PairResponse
	if err := json.Unmarshal(body, &out); err != nil {
		e.t.Fatalf("unmarshal pair response: %v", err)
	}
	if len(out.DeviceToken) != 64 {
		e.t.Fatalf("expected 64-char hex device token, got len=%d", len(out.DeviceToken))
	}
	return out
}

func (e *testEnv) uploadBytes(token, uploadID string, part protocol.UploadPart, offset int64, data []byte) (*http.Response, []byte) {
	e.t.Helper()
	path := fmt.Sprintf("/api/v1/uploads/%s/chunks?part=%s&offset=%d", uploadID, part, offset)
	return e.doRaw(http.MethodPut, path, token, protocol.ContentTypeOctetStream, bytes.NewReader(data))
}

func TestPairAuthRevocationAndRotation(t *testing.T) {
	env := newTestEnv(t, 0, false, nil)

	var mu sync.Mutex
	var events []Event
	unsub := env.engine.Subscribe(func(ev Event) {
		mu.Lock()
		events = append(events, ev)
		mu.Unlock()
	})
	defer unsub()

	// Health requires no auth.
	resp, body := env.doJSON(http.MethodGet, "/api/v1/health", "", nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("health status=%d body=%s", resp.StatusCode, string(body))
	}
	var health protocol.HealthResponse
	if err := json.Unmarshal(body, &health); err != nil {
		t.Fatalf("unmarshal health: %v", err)
	}
	if health.Status != "ok" || health.Version != protocol.ProtocolVersion || health.ReceiverName != "Living Room Receiver" {
		t.Fatalf("unexpected health response: %+v", health)
	}

	// Wrong pairing token -> 401.
	resp, body = env.doJSON(http.MethodPost, "/api/v1/pair", "", protocol.PairRequest{
		PairingToken: "wrong-token",
		DeviceID:     "dev-bad",
		DeviceName:   "Rogue",
	})
	assertErrorCode(t, resp, body, http.StatusUnauthorized, protocol.ErrorCodeUnauthorized)

	// Pair two independent devices.
	dev1 := env.pairDevice("dev-1", "Phone One")
	dev2 := env.pairDevice("dev-2", "Phone Two")
	if dev1.DeviceToken == dev2.DeviceToken {
		t.Fatalf("expected independent device tokens")
	}

	// Unauthenticated / malformed bearer / unknown token -> 401.
	checkReq := protocol.FingerprintCheckRequest{Hashes: []string{sha256Hex([]byte("x"))}}
	resp, body = env.doJSON(http.MethodPost, "/api/v1/fingerprints/check", "", checkReq)
	assertErrorCode(t, resp, body, http.StatusUnauthorized, protocol.ErrorCodeUnauthorized)

	resp, body = env.doRaw(http.MethodPost, "/api/v1/fingerprints/check", "", protocol.ContentTypeJSON, bytes.NewReader([]byte(`{}`)))
	assertErrorCode(t, resp, body, http.StatusUnauthorized, protocol.ErrorCodeUnauthorized)

	resp, body = env.doJSON(http.MethodPost, "/api/v1/fingerprints/check", "nonexistent-token", checkReq)
	assertErrorCode(t, resp, body, http.StatusUnauthorized, protocol.ErrorCodeUnauthorized)

	// Both devices succeed initially.
	resp, body = env.doJSON(http.MethodPost, "/api/v1/fingerprints/check", dev1.DeviceToken, checkReq)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("dev1 check status=%d body=%s", resp.StatusCode, string(body))
	}
	resp, body = env.doJSON(http.MethodPost, "/api/v1/fingerprints/check", dev2.DeviceToken, checkReq)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("dev2 check status=%d body=%s", resp.StatusCode, string(body))
	}

	// Revoke dev1 -> immediately 401; dev2 unaffected.
	if err := env.engine.RevokeDevice(context.Background(), dev1.DeviceID); err != nil {
		t.Fatalf("revoke dev1: %v", err)
	}
	resp, body = env.doJSON(http.MethodPost, "/api/v1/fingerprints/check", dev1.DeviceToken, checkReq)
	assertErrorCode(t, resp, body, http.StatusUnauthorized, protocol.ErrorCodeUnauthorized)
	resp, body = env.doJSON(http.MethodPost, "/api/v1/fingerprints/check", dev2.DeviceToken, checkReq)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("dev2 should remain authorized, got status=%d body=%s", resp.StatusCode, string(body))
	}

	// Rotate pairing token invalidates old token and updates PairingPayload.
	oldToken := env.engine.PairingToken()
	newToken, err := env.engine.RotatePairingToken()
	if err != nil {
		t.Fatalf("rotate token: %v", err)
	}
	if newToken == oldToken || len(newToken) != 64 {
		t.Fatalf("unexpected rotated token: %q", newToken)
	}
	resp, body = env.doJSON(http.MethodPost, "/api/v1/pair", "", protocol.PairRequest{
		PairingToken: oldToken,
		DeviceID:     "dev-3",
		DeviceName:   "Phone Three",
	})
	assertErrorCode(t, resp, body, http.StatusUnauthorized, protocol.ErrorCodeUnauthorized)

	payload, err := env.engine.PairingPayload("192.168.1.20", "100.64.0.10", 47831)
	if err != nil {
		t.Fatalf("pairing payload: %v", err)
	}
	if payload.V != 1 || payload.PairingToken != newToken || payload.LANHost != "192.168.1.20" || payload.TailscaleHost != "100.64.0.10" {
		t.Fatalf("unexpected pairing payload: %+v", payload)
	}
	if _, err := env.engine.PairingPayload("198.51.100.1", "", 47831); err == nil {
		t.Fatalf("expected public IP in pairing payload to be rejected")
	}

	devices, err := env.engine.ListDevices(context.Background())
	if err != nil {
		t.Fatalf("list devices: %v", err)
	}
	if len(devices) != 2 {
		t.Fatalf("expected 2 devices, got %d", len(devices))
	}

	mu.Lock()
	defer mu.Unlock()
	var pairedCount, revokedCount int
	for _, ev := range events {
		switch ev.Type {
		case EventDevicePaired:
			pairedCount++
		case EventDeviceRevoked:
			revokedCount++
			if ev.DeviceID != dev1.DeviceID {
				t.Errorf("unexpected revoked device_id=%q", ev.DeviceID)
			}
		}
	}
	if pairedCount != 2 || revokedCount != 1 {
		t.Fatalf("expected 2 paired and 1 revoked events, got paired=%d revoked=%d", pairedCount, revokedCount)
	}
}

func TestValidationAndStrictJSONDecoding(t *testing.T) {
	env := newTestEnv(t, 0, false, nil)
	dev := env.pairDevice("dev-val", "Validator Phone")

	// Trailing garbage JSON.
	resp, body := env.doRaw(http.MethodPost, "/api/v1/pair", "", protocol.ContentTypeJSON,
		strings.NewReader(`{"pairing_token":"x","device_id":"a","device_name":"b"}{"extra":1}`))
	assertErrorCode(t, resp, body, http.StatusBadRequest, protocol.ErrorCodeInvalidRequest)

	// Oversized request body.
	big := fmt.Sprintf(`{"pairing_token":"%s","device_id":"a","device_name":"b"}`, strings.Repeat("a", int(maxPairBodyBytes)+1024))
	resp, body = env.doRaw(http.MethodPost, "/api/v1/pair", "", protocol.ContentTypeJSON, strings.NewReader(big))
	assertErrorCode(t, resp, body, http.StatusBadRequest, protocol.ErrorCodeInvalidRequest)

	// Invalid hash (uppercase).
	resp, body = env.doJSON(http.MethodPost, "/api/v1/fingerprints/check", dev.DeviceToken, protocol.FingerprintCheckRequest{
		Hashes: []string{strings.ToUpper(sha256Hex([]byte("a")))},
	})
	assertErrorCode(t, resp, body, http.StatusBadRequest, protocol.ErrorCodeInvalidRequest)

	// Exceeding 1000 batch limit.
	tooMany := make([]string, protocol.MaxFingerprintBatchSize+1)
	for i := range tooMany {
		tooMany[i] = sha256Hex([]byte(fmt.Sprintf("item-%d", i)))
	}
	resp, body = env.doJSON(http.MethodPost, "/api/v1/fingerprints/check", dev.DeviceToken, protocol.FingerprintCheckRequest{
		Hashes: tooMany,
	})
	assertErrorCode(t, resp, body, http.StatusBadRequest, protocol.ErrorCodeInvalidRequest)

	// Invalid upload_id.
	resp, body = env.doJSON(http.MethodGet, "/api/v1/uploads/bad..id!", dev.DeviceToken, nil)
	assertErrorCode(t, resp, body, http.StatusBadRequest, protocol.ErrorCodeInvalidRequest)

	// Invalid part and negative offset.
	resp, body = env.doRaw(http.MethodPut, "/api/v1/uploads/up-1/chunks?part=invalid&offset=0", dev.DeviceToken, protocol.ContentTypeOctetStream, bytes.NewReader([]byte("a")))
	assertErrorCode(t, resp, body, http.StatusBadRequest, protocol.ErrorCodeInvalidRequest)

	resp, body = env.doRaw(http.MethodPut, "/api/v1/uploads/up-1/chunks?part=primary&offset=-1", dev.DeviceToken, protocol.ContentTypeOctetStream, bytes.NewReader([]byte("a")))
	assertErrorCode(t, resp, body, http.StatusBadRequest, protocol.ErrorCodeInvalidRequest)

	resp, body = env.doRaw(http.MethodPut, "/api/v1/uploads/up-1/chunks?part=primary", dev.DeviceToken, protocol.ContentTypeOctetStream, bytes.NewReader([]byte("a")))
	assertErrorCode(t, resp, body, http.StatusBadRequest, protocol.ErrorCodeInvalidRequest)

	// Non-live_photo_pair carrying companion fields.
	h := sha256Hex([]byte("photo"))
	resp, body = env.doJSON(http.MethodPost, "/api/v1/uploads/up-1/commit", dev.DeviceToken, protocol.CommitRequest{
		MediaType:               protocol.MediaTypePhoto,
		Filename:                "IMG_1.jpg",
		OriginalSHA256:          h,
		PayloadSHA256:           h,
		CompanionFilename:       "IMG_1.mov",
		CompanionOriginalSHA256: sha256Hex([]byte("mov")),
		CompanionPayloadSHA256:  sha256Hex([]byte("mov")),
		TakenAt:                 "2026-06-15T10:00:00Z",
		DeviceName:              "Validator Phone",
	})
	assertErrorCode(t, resp, body, http.StatusBadRequest, protocol.ErrorCodeInvalidRequest)

	// Missing upload on commit -> 404.
	resp, body = env.doJSON(http.MethodPost, "/api/v1/uploads/missing-upload/commit", dev.DeviceToken, protocol.CommitRequest{
		MediaType:      protocol.MediaTypePhoto,
		Filename:       "IMG_1.jpg",
		OriginalSHA256: h,
		PayloadSHA256:  h,
		TakenAt:        "2026-06-15T10:00:00Z",
		DeviceName:     "Validator Phone",
	})
	assertErrorCode(t, resp, body, http.StatusNotFound, protocol.ErrorCodeNotFound)

	// Unknown route & wrong method return JSON error envelope.
	resp, body = env.doJSON(http.MethodGet, "/api/v1/unknown", "", nil)
	assertErrorCode(t, resp, body, http.StatusNotFound, protocol.ErrorCodeNotFound)
	resp, body = env.doJSON(http.MethodPost, "/api/v1/health", "", nil)
	assertErrorCode(t, resp, body, http.StatusMethodNotAllowed, protocol.ErrorCodeInvalidRequest)
}

func TestResumableChunkUploadAndOffsetMismatch(t *testing.T) {
	env := newTestEnv(t, 0, true, nil)
	dev := env.pairDevice("dev-resume", "Resume Phone")

	full := []byte("hello-resumable-world-0123456789")
	part1 := full[:10]
	part2 := full[10:]
	hash := sha256Hex(full)
	uploadID := "upload-resume-1"

	resp, body := env.uploadBytes(dev.DeviceToken, uploadID, protocol.UploadPartPrimary, 0, part1)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("chunk 1 failed: %d %s", resp.StatusCode, string(body))
	}

	// Wrong offset returns 409 with received_bytes and preserves staged data.
	resp, body = env.uploadBytes(dev.DeviceToken, uploadID, protocol.UploadPartPrimary, 4, []byte("BADDATA"))
	errResp := assertErrorCode(t, resp, body, http.StatusConflict, protocol.ErrorCodeOffsetMismatch)
	if errResp.Error.ReceivedBytes == nil || *errResp.Error.ReceivedBytes != int64(len(part1)) {
		t.Fatalf("expected received_bytes=%d, got %+v", len(part1), errResp.Error.ReceivedBytes)
	}

	// Query upload status.
	resp, body = env.doJSON(http.MethodGet, "/api/v1/uploads/"+uploadID, dev.DeviceToken, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("status failed: %d %s", resp.StatusCode, string(body))
	}
	var status protocol.UploadStatusResponse
	if err := json.Unmarshal(body, &status); err != nil {
		t.Fatalf("unmarshal status: %v", err)
	}
	if status.PrimaryReceivedBytes != int64(len(part1)) || status.CompanionReceivedBytes != 0 {
		t.Fatalf("unexpected status: %+v", status)
	}

	// Resume from exact offset and commit.
	resp, body = env.uploadBytes(dev.DeviceToken, uploadID, protocol.UploadPartPrimary, status.PrimaryReceivedBytes, part2)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("chunk 2 failed: %d %s", resp.StatusCode, string(body))
	}

	takenAt := time.Date(2026, 3, 20, 8, 15, 30, 0, time.FixedZone("CST", 8*3600))
	resp, body = env.doJSON(http.MethodPost, "/api/v1/uploads/"+uploadID+"/commit", dev.DeviceToken, protocol.CommitRequest{
		MediaType:      protocol.MediaTypePhoto,
		Filename:       "IMG_RESUME.jpg",
		OriginalSHA256: hash,
		PayloadSHA256:  hash,
		TakenAt:        takenAt.Format(time.RFC3339),
		DeviceName:     "Resume Phone",
	})
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("commit failed: %d %s", resp.StatusCode, string(body))
	}

	// Verify explicit degraded_static: false in raw JSON.
	var raw map[string]any
	if err := json.Unmarshal(body, &raw); err != nil {
		t.Fatalf("unmarshal raw commit: %v", err)
	}
	degradedVal, present := raw["degraded_static"]
	if !present || degradedVal != false {
		t.Fatalf("expected explicit degraded_static=false, got body=%s", string(body))
	}

	// Staging cleaned immediately.
	if _, err := env.staging.Status(uploadID); !errors.Is(err, staging.ErrNotFound) {
		t.Fatalf("expected staging deleted after commit, got %v", err)
	}

	// Verify device subdir layout and preserved mtime.
	finalPath := filepath.Join(env.destDir, "Resume Phone", "2026", "03", "IMG_RESUME.jpg")
	got, err := os.ReadFile(finalPath)
	if err != nil {
		t.Fatalf("read final file: %v", err)
	}
	if !bytes.Equal(got, full) {
		t.Fatalf("content mismatch: got %q want %q", got, full)
	}
	info, err := os.Stat(finalPath)
	if err != nil {
		t.Fatalf("stat final file: %v", err)
	}
	if !info.ModTime().Equal(takenAt) {
		t.Fatalf("mtime=%v want=%v", info.ModTime(), takenAt)
	}

	// TodaySyncCount reflects the imported record.
	count, err := env.engine.TodaySyncCount(context.Background())
	if err != nil {
		t.Fatalf("today count: %v", err)
	}
	if count != 1 {
		t.Fatalf("expected today count=1, got %d", count)
	}
}

func TestStagingQuotaAndOrphanCleanup(t *testing.T) {
	env := newTestEnv(t, 16, false, nil)
	dev := env.pairDevice("dev-quota", "Quota Phone")

	// Write 10 bytes ok.
	resp, body := env.uploadBytes(dev.DeviceToken, "up-q", protocol.UploadPartPrimary, 0, []byte("0123456789"))
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("first chunk failed: %d %s", resp.StatusCode, string(body))
	}

	// Write 10 more bytes (20 > 16) -> 507 quota_exceeded and offset rolled back to 10.
	resp, body = env.uploadBytes(dev.DeviceToken, "up-q", protocol.UploadPartPrimary, 10, []byte("abcdefghij"))
	assertErrorCode(t, resp, body, http.StatusInsufficientStorage, protocol.ErrorCodeQuotaExceeded)

	resp, body = env.doJSON(http.MethodGet, "/api/v1/uploads/up-q", dev.DeviceToken, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("status failed: %d %s", resp.StatusCode, string(body))
	}
	var st protocol.UploadStatusResponse
	if err := json.Unmarshal(body, &st); err != nil {
		t.Fatalf("unmarshal status: %v", err)
	}
	if st.PrimaryReceivedBytes != 10 {
		t.Fatalf("expected rolled-back offset 10, got %d", st.PrimaryReceivedBytes)
	}

	// Advance clock past 24h and verify orphan cleanup removes it.
	env.clock.Advance(25 * time.Hour)
	cleaned, err := env.staging.CleanupOrphans(staging.DefaultOrphanMaxAge)
	if err != nil {
		t.Fatalf("cleanup orphans: %v", err)
	}
	if cleaned == 0 {
		t.Fatalf("expected orphan cleanup to remove at least 1 session")
	}
	resp, body = env.doJSON(http.MethodGet, "/api/v1/uploads/up-q", dev.DeviceToken, nil)
	assertErrorCode(t, resp, body, http.StatusNotFound, protocol.ErrorCodeNotFound)
}

func TestDualSHA256AntiResurrectionAndChecksumMismatch(t *testing.T) {
	env := newTestEnv(t, 0, false, nil)
	dev := env.pairDevice("dev-sha", "SHA Phone")

	originalBytes := []byte("original-motion-photo-with-video-tail")
	strippedBytes := []byte("stripped-static-image")
	originalHash := sha256Hex(originalBytes)
	strippedHash := sha256Hex(strippedBytes)

	// Upload corrupt bytes -> 422 checksum_mismatch and NOT recorded in ledger.
	resp, body := env.uploadBytes(dev.DeviceToken, "up-corrupt", protocol.UploadPartPrimary, 0, []byte("corrupted"))
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("upload corrupt: %d %s", resp.StatusCode, string(body))
	}
	resp, body = env.doJSON(http.MethodPost, "/api/v1/uploads/up-corrupt/commit", dev.DeviceToken, protocol.CommitRequest{
		MediaType:      protocol.MediaTypeMotionPhoto,
		Filename:       "MVIMG_1.jpg",
		OriginalSHA256: originalHash,
		PayloadSHA256:  strippedHash,
		TakenAt:        "2026-06-15T10:00:00Z",
		DeviceName:     "SHA Phone",
		StrippedStatic: true,
	})
	assertErrorCode(t, resp, body, http.StatusUnprocessableEntity, protocol.ErrorCodeChecksumMismatch)

	exists, err := env.store.HasFingerprint(context.Background(), originalHash)
	if err != nil || exists {
		t.Fatalf("corrupt upload must not be recorded in ledger: exists=%v err=%v", exists, err)
	}

	// Upload stripped static image where payload_sha256 != original_sha256.
	resp, body = env.uploadBytes(dev.DeviceToken, "up-stripped", protocol.UploadPartPrimary, 0, strippedBytes)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("upload stripped: %d %s", resp.StatusCode, string(body))
	}
	resp, body = env.doJSON(http.MethodPost, "/api/v1/uploads/up-stripped/commit", dev.DeviceToken, protocol.CommitRequest{
		MediaType:      protocol.MediaTypeMotionPhoto,
		Filename:       "MVIMG_1.jpg",
		OriginalSHA256: originalHash,
		PayloadSHA256:  strippedHash,
		TakenAt:        "2026-06-15T10:00:00Z",
		DeviceName:     "SHA Phone",
		StrippedStatic: true,
	})
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("commit stripped failed: %d %s", resp.StatusCode, string(body))
	}
	var imported protocol.CommitResponse
	if err := json.Unmarshal(body, &imported); err != nil {
		t.Fatalf("unmarshal imported: %v", err)
	}
	if imported.Status != protocol.CommitStatusImported || imported.OriginalSHA256 != originalHash || imported.Destination != protocol.DestinationLocalFolder || imported.DegradedStatic == nil || *imported.DegradedStatic {
		t.Fatalf("unexpected imported response: %+v", imported)
	}

	// Re-uploading the original bytes hits anti-resurrection and cleans staging.
	resp, body = env.uploadBytes(dev.DeviceToken, "up-dup", protocol.UploadPartPrimary, 0, originalBytes)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("upload dup: %d %s", resp.StatusCode, string(body))
	}
	resp, body = env.doJSON(http.MethodPost, "/api/v1/uploads/up-dup/commit", dev.DeviceToken, protocol.CommitRequest{
		MediaType:      protocol.MediaTypeMotionPhoto,
		Filename:       "MVIMG_1.jpg",
		OriginalSHA256: originalHash,
		PayloadSHA256:  originalHash,
		TakenAt:        "2026-06-15T10:00:00Z",
		DeviceName:     "SHA Phone",
	})
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("commit dup failed: %d %s", resp.StatusCode, string(body))
	}
	var dup protocol.CommitResponse
	if err := json.Unmarshal(body, &dup); err != nil {
		t.Fatalf("unmarshal dup: %v", err)
	}
	if dup.Status != protocol.CommitStatusDuplicate || dup.OriginalSHA256 != originalHash {
		t.Fatalf("unexpected duplicate response: %+v", dup)
	}
	if _, err := env.staging.Status("up-dup"); !errors.Is(err, staging.ErrNotFound) {
		t.Fatalf("expected staging cleaned on duplicate commit, got %v", err)
	}

	// Only one file should exist in destDir/2026/06 and no hidden temp files.
	entries, err := os.ReadDir(filepath.Join(env.destDir, "2026", "06"))
	if err != nil {
		t.Fatalf("readdir dest: %v", err)
	}
	if len(entries) != 1 {
		t.Fatalf("expected 1 ingested file, got %d", len(entries))
	}
	for _, entry := range entries {
		if strings.HasPrefix(entry.Name(), ".photosend-tmp-") {
			t.Fatalf("unexpected temp file left behind: %s", entry.Name())
		}
	}

	// Re-uploading the stripped bytes with the same original_sha256 also returns duplicate.
	resp, body = env.uploadBytes(dev.DeviceToken, "up-dup-stripped", protocol.UploadPartPrimary, 0, strippedBytes)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("upload dup stripped: %d %s", resp.StatusCode, string(body))
	}
	resp, body = env.doJSON(http.MethodPost, "/api/v1/uploads/up-dup-stripped/commit", dev.DeviceToken, protocol.CommitRequest{
		MediaType:      protocol.MediaTypeMotionPhoto,
		Filename:       "MVIMG_1.jpg",
		OriginalSHA256: originalHash,
		PayloadSHA256:  strippedHash,
		TakenAt:        "2026-06-15T10:00:00Z",
		DeviceName:     "SHA Phone",
		StrippedStatic: true,
	})
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("commit dup stripped failed: %d %s", resp.StatusCode, string(body))
	}
	var dupStripped protocol.CommitResponse
	if err := json.Unmarshal(body, &dupStripped); err != nil {
		t.Fatalf("unmarshal dup stripped: %v", err)
	}
	if dupStripped.Status != protocol.CommitStatusDuplicate {
		t.Fatalf("expected duplicate for stripped re-upload, got %+v", dupStripped)
	}
}

func TestLivePhotoPairAndBaselineCompanion(t *testing.T) {
	env := newTestEnv(t, 0, false, nil)
	dev := env.pairDevice("dev-live", "Live Phone")

	// Day-1 baseline with live_photo_pair records both primary and companion hashes.
	basePrimary := sha256Hex([]byte("base-primary"))
	baseCompanion := sha256Hex([]byte("base-companion"))
	resp, body := env.doJSON(http.MethodPost, "/api/v1/fingerprints/baseline", dev.DeviceToken, protocol.BaselineRequest{
		Items: []protocol.BaselineItem{
			{
				OriginalSHA256:          basePrimary,
				CompanionOriginalSHA256: baseCompanion,
				MediaType:               protocol.MediaTypeLivePhotoPair,
				TakenAt:                 "2026-06-01T12:00:00Z",
				Filename:                "BASE.heic",
			},
		},
	})
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("baseline failed: %d %s", resp.StatusCode, string(body))
	}
	var baseResp protocol.BaselineResponse
	if err := json.Unmarshal(body, &baseResp); err != nil {
		t.Fatalf("unmarshal baseline: %v", err)
	}
	if baseResp.Recorded != 1 || baseResp.AlreadyExisted != 0 {
		t.Fatalf("unexpected baseline resp: %+v", baseResp)
	}

	// Check companion hash individually -> existing.
	resp, body = env.doJSON(http.MethodPost, "/api/v1/fingerprints/check", dev.DeviceToken, protocol.FingerprintCheckRequest{
		Hashes: []string{baseCompanion, sha256Hex([]byte("unknown"))},
	})
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("check failed: %d %s", resp.StatusCode, string(body))
	}
	var checkResp protocol.FingerprintCheckResponse
	if err := json.Unmarshal(body, &checkResp); err != nil {
		t.Fatalf("unmarshal check: %v", err)
	}
	if len(checkResp.Existing) != 1 || checkResp.Existing[0] != baseCompanion || len(checkResp.Missing) != 1 {
		t.Fatalf("unexpected check resp: %+v", checkResp)
	}

	// Upload live_photo_pair without companion file -> 404 not_found.
	primaryBytes := []byte("live-primary-heic")
	companionBytes := []byte("live-companion-mov")
	pHash := sha256Hex(primaryBytes)
	cHash := sha256Hex(companionBytes)

	resp, body = env.uploadBytes(dev.DeviceToken, "up-live", protocol.UploadPartPrimary, 0, primaryBytes)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("upload primary: %d %s", resp.StatusCode, string(body))
	}
	commitReq := protocol.CommitRequest{
		MediaType:               protocol.MediaTypeLivePhotoPair,
		Filename:                "LIVE_1.heic",
		OriginalSHA256:          pHash,
		PayloadSHA256:           pHash,
		CompanionFilename:       "LIVE_1.mov",
		CompanionOriginalSHA256: cHash,
		CompanionPayloadSHA256:  cHash,
		TakenAt:                 "2026-06-15T14:00:00+08:00",
		DeviceName:              "Live Phone",
	}
	resp, body = env.doJSON(http.MethodPost, "/api/v1/uploads/up-live/commit", dev.DeviceToken, commitReq)
	assertErrorCode(t, resp, body, http.StatusNotFound, protocol.ErrorCodeNotFound)

	// Upload live_photo_pair with only companion (missing primary) -> 404 not_found.
	resp, body = env.uploadBytes(dev.DeviceToken, "up-live-only-comp", protocol.UploadPartCompanion, 0, companionBytes)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("upload companion only: %d %s", resp.StatusCode, string(body))
	}
	resp, body = env.doJSON(http.MethodPost, "/api/v1/uploads/up-live-only-comp/commit", dev.DeviceToken, commitReq)
	assertErrorCode(t, resp, body, http.StatusNotFound, protocol.ErrorCodeNotFound)

	// Upload live_photo_pair with corrupt companion bytes -> 422 checksum_mismatch.
	resp, body = env.uploadBytes(dev.DeviceToken, "up-live-bad-comp", protocol.UploadPartPrimary, 0, primaryBytes)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("upload primary bad-comp: %d %s", resp.StatusCode, string(body))
	}
	resp, body = env.uploadBytes(dev.DeviceToken, "up-live-bad-comp", protocol.UploadPartCompanion, 0, []byte("corrupted-mov"))
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("upload bad companion: %d %s", resp.StatusCode, string(body))
	}
	resp, body = env.doJSON(http.MethodPost, "/api/v1/uploads/up-live-bad-comp/commit", dev.DeviceToken, commitReq)
	assertErrorCode(t, resp, body, http.StatusUnprocessableEntity, protocol.ErrorCodeChecksumMismatch)

	// Upload companion and commit successfully.
	resp, body = env.uploadBytes(dev.DeviceToken, "up-live", protocol.UploadPartCompanion, 0, companionBytes)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("upload companion: %d %s", resp.StatusCode, string(body))
	}
	resp, body = env.doJSON(http.MethodPost, "/api/v1/uploads/up-live/commit", dev.DeviceToken, commitReq)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("commit live pair: %d %s", resp.StatusCode, string(body))
	}

	// Both primary and companion hashes are now in the ledger.
	resp, body = env.doJSON(http.MethodPost, "/api/v1/fingerprints/check", dev.DeviceToken, protocol.FingerprintCheckRequest{
		Hashes: []string{pHash, cHash},
	})
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("check pair hashes: %d %s", resp.StatusCode, string(body))
	}
	checkResp = protocol.FingerprintCheckResponse{}
	if err := json.Unmarshal(body, &checkResp); err != nil {
		t.Fatalf("unmarshal pair check: %v", err)
	}
	if len(checkResp.Existing) != 2 || len(checkResp.Missing) != 0 {
		t.Fatalf("expected both pair hashes existing, got %+v", checkResp)
	}
}

type flakySink struct {
	kind     protocol.DestinationKind
	mu       sync.Mutex
	failErr  error
	calls    atomic.Int32
	delegate sink.Destination
	gate          chan struct{}
	entered       chan struct{}
	degraded      bool
	degradeReason string
}

func (s *flakySink) Kind() protocol.DestinationKind {
	return s.kind
}

func (s *flakySink) Ingest(ctx context.Context, in sink.IngestInput) (sink.IngestResult, error) {
	s.calls.Add(1)
	if s.entered != nil {
		select {
		case s.entered <- struct{}{}:
		default:
		}
	}
	if s.gate != nil {
		<-s.gate
	}
	s.mu.Lock()
	err := s.failErr
	degraded := s.degraded
	degradeReason := s.degradeReason
	s.mu.Unlock()
	if err != nil {
		return sink.IngestResult{}, err
	}
	if s.delegate != nil {
		res, dErr := s.delegate.Ingest(ctx, in)
		if dErr != nil {
			return sink.IngestResult{}, dErr
		}
		res.Destination = s.kind
		if degraded {
			res.DegradedStatic = true
		}
		res.DegradeReason = degradeReason
		return res, nil
	}
	return sink.IngestResult{Destination: s.kind, DegradedStatic: degraded, DegradeReason: degradeReason}, nil
}

func TestIngestFailureRetrySetDestinationAndEvents(t *testing.T) {
	fake := &flakySink{
		kind:    protocol.DestinationApplePhotos,
		failErr: errors.New("permission denied"),
	}
	env := newTestEnv(t, 0, false, fake)
	dev := env.pairDevice("dev-retry", "Retry Phone")

	var evMu sync.Mutex
	var events []Event
	unsub := env.engine.Subscribe(func(ev Event) {
		evMu.Lock()
		events = append(events, ev)
		evMu.Unlock()
	})
	defer unsub()

	data := []byte("retry-me-photo-bytes")
	hash := sha256Hex(data)
	uploadID := "upload-retry-1"

	resp, body := env.uploadBytes(dev.DeviceToken, uploadID, protocol.UploadPartPrimary, 0, data)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("upload failed: %d %s", resp.StatusCode, string(body))
	}

	commitReq := protocol.CommitRequest{
		MediaType:      protocol.MediaTypePhoto,
		Filename:       "RETRY.jpg",
		OriginalSHA256: hash,
		PayloadSHA256:  hash,
		TakenAt:        "2026-06-15T15:00:00Z",
		DeviceName:     "Retry Phone",
	}
	resp, body = env.doJSON(http.MethodPost, "/api/v1/uploads/"+uploadID+"/commit", dev.DeviceToken, commitReq)
	assertErrorCode(t, resp, body, http.StatusInternalServerError, protocol.ErrorCodeDestinationError)

	// Ledger untouched, staging preserved, failed record stored.
	if exists, _ := env.store.HasFingerprint(context.Background(), hash); exists {
		t.Fatalf("failed ingest must not write ledger")
	}
	if _, err := env.staging.Status(uploadID); err != nil {
		t.Fatalf("expected staging preserved after failure, got %v", err)
	}
	failed, err := env.engine.FailedRecords(context.Background())
	if err != nil || len(failed) != 1 {
		t.Fatalf("expected 1 failed record, got len=%d err=%v", len(failed), err)
	}

	// Switch destination to real LocalFolderSink at runtime.
	if err := env.engine.SetDestination(env.sink); err != nil {
		t.Fatalf("set destination: %v", err)
	}
	if got := env.engine.DestinationKind(); got != protocol.DestinationLocalFolder {
		t.Fatalf("expected destination=%s, got %s", protocol.DestinationLocalFolder, got)
	}

	// RetryFailed succeeds against the new active destination, updates ledger, cleans staging.
	updated, err := env.engine.RetryFailed(context.Background(), failed[0].ID)
	if err != nil {
		t.Fatalf("retry failed: %v", err)
	}
	if updated.Status != store.RecordStatusImported || updated.Destination != protocol.DestinationLocalFolder {
		t.Fatalf("unexpected updated record: %+v", updated)
	}
	if exists, _ := env.store.HasFingerprint(context.Background(), hash); !exists {
		t.Fatalf("expected ledger populated after retry")
	}
	if _, err := env.staging.Status(uploadID); !errors.Is(err, staging.ErrNotFound) {
		t.Fatalf("expected staging deleted after retry, got %v", err)
	}
	if _, err := os.Stat(filepath.Join(env.destDir, "2026", "06", "RETRY.jpg")); err != nil {
		t.Fatalf("expected ingested file on disk: %v", err)
	}

	recent, err := env.engine.RecentRecords(context.Background(), 10)
	if err != nil || len(recent) != 1 || recent[0].Status != store.RecordStatusImported {
		t.Fatalf("unexpected recent records: %+v err=%v", recent, err)
	}

	// Verify events emitted for failure, destination change, and imported retry.
	evMu.Lock()
	defer evMu.Unlock()
	var sawFailed, sawDestChanged, sawImported bool
	for _, ev := range events {
		switch ev.Type {
		case EventRecordFailed:
			sawFailed = true
		case EventDestinationChanged:
			if ev.Destination == protocol.DestinationLocalFolder {
				sawDestChanged = true
			}
		case EventRecordImported:
			if ev.Destination == protocol.DestinationLocalFolder {
				sawImported = true
			}
		}
	}
	if !sawFailed || !sawDestChanged || !sawImported {
		t.Fatalf("missing expected events: failed=%v destChanged=%v imported=%v", sawFailed, sawDestChanged, sawImported)
	}
}

func TestConcurrentDuplicateCommitsLinearized(t *testing.T) {
	gate := make(chan struct{})
	entered := make(chan struct{}, 1)
	slow := &flakySink{
		kind:     protocol.DestinationLocalFolder,
		gate:     gate,
		entered:  entered,
		degraded: false,
	}
	env := newTestEnv(t, 0, false, slow)
	slow.delegate = env.sink

	dev := env.pairDevice("dev-race", "Race Phone")

	data := []byte("concurrent-commit-payload")
	hash := sha256Hex(data)

	const workers = 6
	for i := 0; i < workers; i++ {
		uid := fmt.Sprintf("up-race-%d", i)
		resp, body := env.uploadBytes(dev.DeviceToken, uid, protocol.UploadPartPrimary, 0, data)
		if resp.StatusCode != http.StatusOK {
			t.Fatalf("upload %s failed: %d %s", uid, resp.StatusCode, string(body))
		}
	}

	var wg sync.WaitGroup
	var importedCount, duplicateCount atomic.Int32
	for i := 0; i < workers; i++ {
		i := i
		wg.Add(1)
		go func() {
			defer wg.Done()
			uid := fmt.Sprintf("up-race-%d", i)
			resp, body := env.doJSON(http.MethodPost, "/api/v1/uploads/"+uid+"/commit", dev.DeviceToken, protocol.CommitRequest{
				MediaType:      protocol.MediaTypePhoto,
				Filename:       "RACE.jpg",
				OriginalSHA256: hash,
				PayloadSHA256:  hash,
				TakenAt:        "2026-06-15T16:00:00Z",
				DeviceName:     "Race Phone",
			})
			if resp.StatusCode != http.StatusOK {
				t.Errorf("worker %d status=%d body=%s", i, resp.StatusCode, string(body))
				return
			}
			var out protocol.CommitResponse
			if err := json.Unmarshal(body, &out); err != nil {
				t.Errorf("worker %d unmarshal: %v", i, err)
				return
			}
			switch out.Status {
			case protocol.CommitStatusImported:
				importedCount.Add(1)
			case protocol.CommitStatusDuplicate:
				duplicateCount.Add(1)
			default:
				t.Errorf("worker %d unexpected status %q", i, out.Status)
			}
		}()
	}

	// Wait until the first goroutine enters Ingest, then release all waiters.
	<-entered
	time.Sleep(30 * time.Millisecond)
	close(gate)
	wg.Wait()

	if calls := slow.calls.Load(); calls != 1 {
		t.Fatalf("expected Destination.Ingest called exactly once, got %d", calls)
	}
	if importedCount.Load() != 1 || duplicateCount.Load() != workers-1 {
		t.Fatalf("expected 1 imported and %d duplicates, got imported=%d duplicate=%d",
			workers-1, importedCount.Load(), duplicateCount.Load())
	}
}

func TestRetryFailedEdgeCasesAndReentrantSubscriber(t *testing.T) {
	fake := &flakySink{
		kind:    protocol.DestinationApplePhotos,
		failErr: errors.New("initial failure"),
	}
	env := newTestEnv(t, 0, false, fake)
	dev := env.pairDevice("dev-retry-edge", "Retry Edge Phone")

	// Subscriber calls back into Engine synchronously to verify callbacks run outside locks.
	var reentrantSawDest atomic.Bool
	var sawDismissed atomic.Bool
	unsub := env.engine.Subscribe(func(ev Event) {
		if ev.Type == EventRecordFailed || ev.Type == EventRecordImported || ev.Type == EventRecordDismissed {
			if ev.Type == EventRecordDismissed {
				sawDismissed.Store(true)
			}
			if env.engine.DestinationKind().Valid() {
				reentrantSawDest.Store(true)
			}
			_, _ = env.engine.FailedRecords(context.Background())
		}
	})
	defer unsub()

	// Case 1: Retry fails again -> updates error_message, ledger untouched, staging kept.
	data1 := []byte("retry-fail-twice")
	hash1 := sha256Hex(data1)
	resp, body := env.uploadBytes(dev.DeviceToken, "up-retry-fail", protocol.UploadPartPrimary, 0, data1)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("upload 1: %d %s", resp.StatusCode, string(body))
	}
	req1 := protocol.CommitRequest{
		MediaType:      protocol.MediaTypePhoto,
		Filename:       "FAIL2.jpg",
		OriginalSHA256: hash1,
		PayloadSHA256:  hash1,
		TakenAt:        "2026-06-15T17:00:00Z",
		DeviceName:     "Retry Edge Phone",
	}
	resp, body = env.doJSON(http.MethodPost, "/api/v1/uploads/up-retry-fail/commit", dev.DeviceToken, req1)
	assertErrorCode(t, resp, body, http.StatusInternalServerError, protocol.ErrorCodeDestinationError)

	failed, err := env.engine.FailedRecords(context.Background())
	if err != nil || len(failed) != 1 {
		t.Fatalf("expected 1 failed record, got len=%d err=%v", len(failed), err)
	}
	fake.mu.Lock()
	fake.failErr = errors.New("second failure")
	fake.mu.Unlock()

	if _, err := env.engine.RetryFailed(context.Background(), failed[0].ID); err == nil {
		t.Fatalf("expected second retry to fail")
	}
	reloaded, err := env.store.GetRecord(context.Background(), failed[0].ID)
	if err != nil {
		t.Fatalf("get record: %v", err)
	}
	if reloaded.Status != store.RecordStatusFailed || !strings.Contains(reloaded.ErrorMessage, "second failure") {
		t.Fatalf("expected updated failed error message, got %+v", reloaded)
	}
	if exists, _ := env.store.HasFingerprint(context.Background(), hash1); exists {
		t.Fatalf("failed retry must not touch ledger")
	}

	// Case 2: Fingerprint already exists in ledger when retrying -> skips Ingest, converges by removing failed row & staging, emits EventRecordDismissed.
	data2 := []byte("retry-already-in-ledger")
	hash2 := sha256Hex(data2)
	resp, body = env.uploadBytes(dev.DeviceToken, "up-retry-dup", protocol.UploadPartPrimary, 0, data2)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("upload 2: %d %s", resp.StatusCode, string(body))
	}
	req2 := protocol.CommitRequest{
		MediaType:      protocol.MediaTypePhoto,
		Filename:       "ALREADY.jpg",
		OriginalSHA256: hash2,
		PayloadSHA256:  hash2,
		TakenAt:        "2026-06-15T18:00:00Z",
		DeviceName:     "Retry Edge Phone",
	}
	resp, body = env.doJSON(http.MethodPost, "/api/v1/uploads/up-retry-dup/commit", dev.DeviceToken, req2)
	assertErrorCode(t, resp, body, http.StatusInternalServerError, protocol.ErrorCodeDestinationError)

	failedRec, _, err := env.store.RecordFailed(context.Background(), "up-retry-dup", dev.DeviceID, req2, protocol.DestinationApplePhotos, "old err")
	if err != nil {
		t.Fatalf("record failed: %v", err)
	}
	// Seed ledger via baseline.
	if _, _, err := env.store.RecordBaseline(context.Background(), dev.DeviceID, []protocol.BaselineItem{{
		OriginalSHA256: hash2,
		MediaType:      protocol.MediaTypePhoto,
		TakenAt:        "2026-06-15T18:00:00Z",
		Filename:       "ALREADY.jpg",
	}}); err != nil {
		t.Fatalf("seed baseline: %v", err)
	}

	callsBefore := fake.calls.Load()
	converged, err := env.engine.RetryFailed(context.Background(), failedRec.ID)
	if err != nil {
		t.Fatalf("retry already-in-ledger: %v", err)
	}
	if fake.calls.Load() != callsBefore {
		t.Fatalf("expected Ingest skipped when fingerprint already in ledger")
	}
	if converged.ID != failedRec.ID || converged.Status != store.RecordStatusFailed {
		t.Fatalf("expected converged failed record snapshot, got %+v", converged)
	}
	if _, err := env.store.GetRecord(context.Background(), failedRec.ID); !errors.Is(err, store.ErrNotFound) {
		t.Fatalf("expected failed record removed on ledger-hit retry, got %v", err)
	}
	recent, err := env.engine.RecentRecords(context.Background(), 20)
	if err != nil {
		t.Fatalf("recent records: %v", err)
	}
	for _, r := range recent {
		if r.OriginalSHA256 == hash2 && r.Status == store.RecordStatusImported {
			t.Fatalf("retry hit on ledger must not fabricate imported record: %+v", r)
		}
	}
	if ok, err := env.store.HasFingerprint(context.Background(), hash2); err != nil || !ok {
		t.Fatalf("ledger must keep hash2 intact: (%v, %v)", ok, err)
	}
	if _, err := env.staging.Status("up-retry-dup"); !errors.Is(err, staging.ErrNotFound) {
		t.Fatalf("expected staging deleted, got %v", err)
	}
	if !sawDismissed.Load() {
		t.Fatalf("expected EventRecordDismissed emitted on ledger-hit retry")
	}
	if !reentrantSawDest.Load() {
		t.Fatalf("expected subscriber callback to run without deadlocking")
	}
}

func TestApplePhotosErrorDetailPassthroughOnCommitAndRetry(t *testing.T) {
	initialNativeErr := &native.Error{
		Domain:  "Applephotos.PhotoKitImportError",
		Message: "[perform_changes] domain=PHPhotosErrorDomain code=3302 description=Resource creation failed; [fallback_static_photo] domain=PHPhotosErrorDomain code=3303 description=Fallback failed",
	}
	initialErr := fmt.Errorf("%w: %w", applephotos.ErrImportFailed, initialNativeErr)

	fake := &flakySink{
		kind:    protocol.DestinationApplePhotos,
		failErr: initialErr,
	}
	env := newTestEnv(t, 0, false, fake)
	dev := env.pairDevice("dev-err-detail", "Detail Phone")

	data := []byte("apple-photos-error-detail-bytes")
	hash := sha256Hex(data)
	uploadID := "upload-err-detail-1"

	resp, body := env.uploadBytes(dev.DeviceToken, uploadID, protocol.UploadPartPrimary, 0, data)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("upload failed: %d %s", resp.StatusCode, string(body))
	}

	commitReq := protocol.CommitRequest{
		MediaType:      protocol.MediaTypeMotionPhoto,
		Filename:       "MVIMG_DETAIL.jpg",
		OriginalSHA256: hash,
		PayloadSHA256:  hash,
		TakenAt:        "2026-06-15T19:00:00Z",
		DeviceName:     "Detail Phone",
	}
	resp, body = env.doJSON(http.MethodPost, "/api/v1/uploads/"+uploadID+"/commit", dev.DeviceToken, commitReq)
	errResp := assertErrorCode(t, resp, body, http.StatusInternalServerError, protocol.ErrorCodeDestinationError)

	assertContainsAll := func(label, got string, wants ...string) {
		t.Helper()
		if got == applephotos.ErrImportFailed.Error() {
			t.Fatalf("%s degraded to bare import_failed: %q", label, got)
		}
		for _, want := range wants {
			if !strings.Contains(got, want) {
				t.Fatalf("%s=%q missing %q", label, got, want)
			}
		}
	}

	initialWants := []string{
		"perform_changes",
		"fallback_static_photo",
		"PHPhotosErrorDomain",
		"code=3302",
		"Resource creation failed",
		"code=3303",
		"Fallback failed",
	}
	assertContainsAll("commit response error.message", errResp.Error.Message, initialWants...)

	failed, err := env.engine.FailedRecords(context.Background())
	if err != nil || len(failed) != 1 {
		t.Fatalf("expected 1 failed record, got len=%d err=%v", len(failed), err)
	}
	assertContainsAll("sync_records.error_message after commit", failed[0].ErrorMessage, initialWants...)

	retryNativeErr := &native.Error{
		Domain:  "Applephotos.PhotoKitImportError",
		Message: "[prepare_input] unable to determine valid image media type for 'BROKEN.bin'",
	}
	fake.mu.Lock()
	fake.failErr = fmt.Errorf("%w: %w", applephotos.ErrImportFailed, retryNativeErr)
	fake.mu.Unlock()

	if _, err := env.engine.RetryFailed(context.Background(), failed[0].ID); err == nil {
		t.Fatal("expected RetryFailed to return error")
	}
	reloaded, err := env.store.GetRecord(context.Background(), failed[0].ID)
	if err != nil {
		t.Fatalf("get record: %v", err)
	}
	if reloaded.Status != store.RecordStatusFailed {
		t.Fatalf("expected failed status after failed retry, got %+v", reloaded)
	}
	assertContainsAll("sync_records.error_message after retry", reloaded.ErrorMessage,
		"prepare_input",
		"unable to determine valid image media type",
		"BROKEN.bin",
	)
	if exists, _ := env.store.HasFingerprint(context.Background(), hash); exists {
		t.Fatal("failed commit/retry must not write ledger")
	}
	if _, err := env.staging.Status(uploadID); err != nil {
		t.Fatalf("expected staging preserved after failed retry, got %v", err)
	}
}

func TestDegradeReasonPassthroughOnCommitAndRetry(t *testing.T) {
	fake := &flakySink{
		kind:          protocol.DestinationApplePhotos,
		degraded:      true,
		degradeReason: "  [assemble_live_photo] MakerApple[17] readback mismatch  ",
	}
	env := newTestEnv(t, 0, false, fake)
	dev := env.pairDevice("dev-degrade", "Phone X")

	var evMu sync.Mutex
	var importedEvents []Event
	unsub := env.engine.Subscribe(func(ev Event) {
		if ev.Type == EventRecordImported {
			evMu.Lock()
			importedEvents = append(importedEvents, ev)
			evMu.Unlock()
		}
	})
	defer unsub()

	assertCommitWireShape := func(body []byte, wantDegraded bool) {
		t.Helper()
		var raw map[string]any
		if err := json.Unmarshal(body, &raw); err != nil {
			t.Fatalf("unmarshal commit response: %v body=%s", err, string(body))
		}
		if len(raw) != 4 {
			t.Fatalf("unexpected commit response fields (wire protocol must not change): %s", string(body))
		}
		for _, banned := range []string{"degrade_reason", "error_message"} {
			if _, ok := raw[banned]; ok {
				t.Fatalf("commit response leaked %q: %s", banned, string(body))
			}
		}
		gotDegraded, ok := raw["degraded_static"].(bool)
		if !ok || gotDegraded != wantDegraded {
			t.Fatalf("degraded_static=%v want=%v body=%s", raw["degraded_static"], wantDegraded, string(body))
		}
	}

	// 1. handleUploadCommit with degraded_static=true persists trimmed reason and emits it.
	data1 := []byte("degraded-motion-photo-1")
	hash1 := sha256Hex(data1)
	resp, body := env.uploadBytes(dev.DeviceToken, "up-deg-1", protocol.UploadPartPrimary, 0, data1)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("upload 1 failed: %d %s", resp.StatusCode, string(body))
	}
	resp, body = env.doJSON(http.MethodPost, "/api/v1/uploads/up-deg-1/commit", dev.DeviceToken, protocol.CommitRequest{
		MediaType:      protocol.MediaTypeMotionPhoto,
		Filename:       "MVIMG_001.jpg",
		OriginalSHA256: hash1,
		PayloadSHA256:  hash1,
		TakenAt:        "2026-06-15T20:00:00Z",
		DeviceName:     "Phone X",
	})
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("commit 1 failed: %d %s", resp.StatusCode, string(body))
	}
	assertCommitWireShape(body, true)

	wantReason1 := "[assemble_live_photo] MakerApple[17] readback mismatch"
	recent, err := env.engine.RecentRecords(context.Background(), 10)
	if err != nil || len(recent) != 1 {
		t.Fatalf("recent records=%+v err=%v", recent, err)
	}
	if !recent[0].DegradedStatic || recent[0].ErrorMessage != wantReason1 {
		t.Fatalf("commit 1 record got degraded=%v errMsg=%q, want (true, %q)", recent[0].DegradedStatic, recent[0].ErrorMessage, wantReason1)
	}

	// 2. handleUploadCommit with degraded_static=false clears any degradeReason.
	fake.mu.Lock()
	fake.degraded = false
	fake.degradeReason = "stale reason must not persist"
	fake.mu.Unlock()

	data2 := []byte("normal-photo-2")
	hash2 := sha256Hex(data2)
	resp, body = env.uploadBytes(dev.DeviceToken, "up-deg-2", protocol.UploadPartPrimary, 0, data2)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("upload 2 failed: %d %s", resp.StatusCode, string(body))
	}
	resp, body = env.doJSON(http.MethodPost, "/api/v1/uploads/up-deg-2/commit", dev.DeviceToken, protocol.CommitRequest{
		MediaType:      protocol.MediaTypePhoto,
		Filename:       "IMG_002.jpg",
		OriginalSHA256: hash2,
		PayloadSHA256:  hash2,
		TakenAt:        "2026-06-15T20:01:00Z",
		DeviceName:     "Phone X",
	})
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("commit 2 failed: %d %s", resp.StatusCode, string(body))
	}
	assertCommitWireShape(body, false)

	rec2, err := env.store.GetRecord(context.Background(), recent[0].ID)
	if err != nil {
		t.Fatalf("get rec1: %v", err)
	}
	recent, err = env.engine.RecentRecords(context.Background(), 10)
	if err != nil || len(recent) != 2 {
		t.Fatalf("recent after commit 2: len=%d err=%v", len(recent), err)
	}
	for _, r := range recent {
		if r.ID != rec2.ID && (r.DegradedStatic || r.ErrorMessage != "") {
			t.Fatalf("commit 2 record should clear error_message: %+v", r)
		}
	}

	// 3. RetryFailed failing initially then succeeding degraded persists new degradeReason.
	fake.mu.Lock()
	fake.failErr = errors.New("initial failure")
	fake.mu.Unlock()

	data3 := []byte("retry-degraded-3")
	hash3 := sha256Hex(data3)
	resp, body = env.uploadBytes(dev.DeviceToken, "up-deg-3", protocol.UploadPartPrimary, 0, data3)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("upload 3 failed: %d %s", resp.StatusCode, string(body))
	}
	resp, body = env.doJSON(http.MethodPost, "/api/v1/uploads/up-deg-3/commit", dev.DeviceToken, protocol.CommitRequest{
		MediaType:      protocol.MediaTypeMotionPhoto,
		Filename:       "MVIMG_003.jpg",
		OriginalSHA256: hash3,
		PayloadSHA256:  hash3,
		TakenAt:        "2026-06-15T20:02:00Z",
		DeviceName:     "Phone X",
	})
	assertErrorCode(t, resp, body, http.StatusInternalServerError, protocol.ErrorCodeDestinationError)

	failed, err := env.engine.FailedRecords(context.Background())
	if err != nil || len(failed) != 1 {
		t.Fatalf("expected 1 failed record, got len=%d err=%v", len(failed), err)
	}

	wantReason3 := "[perform_changes] PHPhotosErrorDomain code=3302"
	fake.mu.Lock()
	fake.failErr = nil
	fake.degraded = true
	fake.degradeReason = "  " + wantReason3 + "  "
	fake.mu.Unlock()

	retried3, err := env.engine.RetryFailed(context.Background(), failed[0].ID)
	if err != nil {
		t.Fatalf("retry 3 failed: %v", err)
	}
	if !retried3.DegradedStatic || retried3.ErrorMessage != wantReason3 {
		t.Fatalf("retry 3 got degraded=%v errMsg=%q, want (true, %q)", retried3.DegradedStatic, retried3.ErrorMessage, wantReason3)
	}
	reloaded3, err := env.store.GetRecord(context.Background(), retried3.ID)
	if err != nil || !reloaded3.DegradedStatic || reloaded3.ErrorMessage != wantReason3 {
		t.Fatalf("reloaded retry 3 got %+v err=%v", reloaded3, err)
	}

	// 4. RetryFailed failing initially then succeeding normally clears old error_message.
	fake.mu.Lock()
	fake.failErr = errors.New("temporary error")
	fake.mu.Unlock()

	data4 := []byte("retry-clean-4")
	hash4 := sha256Hex(data4)
	resp, body = env.uploadBytes(dev.DeviceToken, "up-deg-4", protocol.UploadPartPrimary, 0, data4)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("upload 4 failed: %d %s", resp.StatusCode, string(body))
	}
	resp, body = env.doJSON(http.MethodPost, "/api/v1/uploads/up-deg-4/commit", dev.DeviceToken, protocol.CommitRequest{
		MediaType:      protocol.MediaTypePhoto,
		Filename:       "IMG_004.jpg",
		OriginalSHA256: hash4,
		PayloadSHA256:  hash4,
		TakenAt:        "2026-06-15T20:03:00Z",
		DeviceName:     "Phone X",
	})
	assertErrorCode(t, resp, body, http.StatusInternalServerError, protocol.ErrorCodeDestinationError)

	failed, err = env.engine.FailedRecords(context.Background())
	if err != nil || len(failed) != 1 {
		t.Fatalf("expected 1 failed record for case 4, got len=%d err=%v", len(failed), err)
	}

	fake.mu.Lock()
	fake.failErr = nil
	fake.degraded = false
	fake.degradeReason = "should be cleared"
	fake.mu.Unlock()

	retried4, err := env.engine.RetryFailed(context.Background(), failed[0].ID)
	if err != nil {
		t.Fatalf("retry 4 failed: %v", err)
	}
	if retried4.DegradedStatic || retried4.ErrorMessage != "" {
		t.Fatalf("retry 4 should clear error_message: %+v", retried4)
	}
	reloaded4, err := env.store.GetRecord(context.Background(), retried4.ID)
	if err != nil || reloaded4.DegradedStatic || reloaded4.ErrorMessage != "" {
		t.Fatalf("reloaded retry 4 should clear error_message: %+v err=%v", reloaded4, err)
	}

	// Verify emitted EventRecordImported payloads match persisted state.
	evMu.Lock()
	defer evMu.Unlock()
	if len(importedEvents) != 4 {
		t.Fatalf("expected 4 EventRecordImported events, got %d", len(importedEvents))
	}
	if importedEvents[0].Record == nil || !importedEvents[0].Record.DegradedStatic || importedEvents[0].Record.ErrorMessage != wantReason1 {
		t.Fatalf("event 0 mismatch: %+v", importedEvents[0].Record)
	}
	if importedEvents[1].Record == nil || importedEvents[1].Record.DegradedStatic || importedEvents[1].Record.ErrorMessage != "" {
		t.Fatalf("event 1 mismatch: %+v", importedEvents[1].Record)
	}
	if importedEvents[2].Record == nil || !importedEvents[2].Record.DegradedStatic || importedEvents[2].Record.ErrorMessage != wantReason3 {
		t.Fatalf("event 2 mismatch: %+v", importedEvents[2].Record)
	}
	if importedEvents[3].Record == nil || importedEvents[3].Record.DegradedStatic || importedEvents[3].Record.ErrorMessage != "" {
		t.Fatalf("event 3 mismatch: %+v", importedEvents[3].Record)
	}
}

func TestConfigAndSetDestinationGuards(t *testing.T) {
	if _, err := NewEngine(Config{}); err == nil {
		t.Fatalf("expected error on empty config")
	}
	env := newTestEnv(t, 0, false, nil)
	if err := env.engine.SetDestination(nil); err == nil {
		t.Fatalf("expected error on nil destination")
	}
}

func TestCommitDedupCloseoutAndDuplicateDismissal(t *testing.T) {
	fake := &flakySink{
		kind:    protocol.DestinationApplePhotos,
		failErr: errors.New("temporary failure"),
	}
	env := newTestEnv(t, 0, false, fake)
	dev := env.pairDevice("dev-dedup", "Phone X")

	var evMu sync.Mutex
	var dismissedEvents int
	unsub := env.engine.Subscribe(func(ev Event) {
		if ev.Type == EventRecordDismissed {
			evMu.Lock()
			dismissedEvents++
			evMu.Unlock()
		}
	})
	defer unsub()

	// 1. Multiple commit failures keep only 1 failed record and delete stale staging dirs.
	data1 := []byte("hdr-v1-bytes")
	hash1 := sha256Hex(data1)
	resp, body := env.uploadBytes(dev.DeviceToken, "up-f1", protocol.UploadPartPrimary, 0, data1)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("upload f1: %d %s", resp.StatusCode, string(body))
	}
	req1 := protocol.CommitRequest{
		MediaType:      protocol.MediaTypePhoto,
		Filename:       "IMG_001.jpg",
		OriginalSHA256: hash1,
		PayloadSHA256:  hash1,
		TakenAt:        "2026-06-15T21:00:00Z",
		DeviceName:     "Phone X",
	}
	resp, body = env.doJSON(http.MethodPost, "/api/v1/uploads/up-f1/commit", dev.DeviceToken, req1)
	assertErrorCode(t, resp, body, http.StatusInternalServerError, protocol.ErrorCodeDestinationError)

	// Second failure with same hash and new upload_id cleans up-f1 staging and keeps up-f2.
	resp, body = env.uploadBytes(dev.DeviceToken, "up-f2", protocol.UploadPartPrimary, 0, data1)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("upload f2: %d %s", resp.StatusCode, string(body))
	}
	fake.mu.Lock()
	fake.failErr = errors.New("second failure")
	fake.mu.Unlock()
	resp, body = env.doJSON(http.MethodPost, "/api/v1/uploads/up-f2/commit", dev.DeviceToken, req1)
	assertErrorCode(t, resp, body, http.StatusInternalServerError, protocol.ErrorCodeDestinationError)

	if _, err := env.staging.Status("up-f1"); !errors.Is(err, staging.ErrNotFound) {
		t.Fatalf("expected stale staging up-f1 deleted, got %v", err)
	}
	if _, err := env.staging.Status("up-f2"); err != nil {
		t.Fatalf("expected latest staging up-f2 preserved, got %v", err)
	}
	failed, err := env.engine.FailedRecords(context.Background())
	if err != nil || len(failed) != 1 || failed[0].UploadID != "up-f2" {
		t.Fatalf("expected 1 failed record (up-f2), got %+v err=%v", failed, err)
	}

	// 2. Final commit succeeds with same (device_id, filename) and new hash -> old failed card and staging vanish.
	data2 := []byte("hdr-v2-bytes-rewritten")
	hash2 := sha256Hex(data2)
	resp, body = env.uploadBytes(dev.DeviceToken, "up-ok", protocol.UploadPartPrimary, 0, data2)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("upload ok: %d %s", resp.StatusCode, string(body))
	}
	fake.mu.Lock()
	fake.failErr = nil
	fake.mu.Unlock()
	req2 := req1
	req2.OriginalSHA256 = hash2
	req2.PayloadSHA256 = hash2
	resp, body = env.doJSON(http.MethodPost, "/api/v1/uploads/up-ok/commit", dev.DeviceToken, req2)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("commit ok: %d %s", resp.StatusCode, string(body))
	}

	if _, err := env.staging.Status("up-f2"); !errors.Is(err, staging.ErrNotFound) {
		t.Fatalf("expected old failed staging up-f2 cleaned on commit success, got %v", err)
	}
	if _, err := env.staging.Status("up-ok"); !errors.Is(err, staging.ErrNotFound) {
		t.Fatalf("expected active staging up-ok cleaned on commit success, got %v", err)
	}
	failed, err = env.engine.FailedRecords(context.Background())
	if err != nil || len(failed) != 0 {
		t.Fatalf("expected 0 failed records after success, got %+v err=%v", failed, err)
	}
	recent, err := env.engine.RecentRecords(context.Background(), 10)
	if err != nil || len(recent) != 1 || recent[0].Status != store.RecordStatusImported || recent[0].OriginalSHA256 != hash2 {
		t.Fatalf("expected only 1 imported record in recent, got %+v err=%v", recent, err)
	}

	// 3. Duplicate commit cleans residual failed row & staging and emits EventRecordDismissed.
	dupData := []byte("dup-with-residual-failed")
	dupHash := sha256Hex(dupData)
	resp, body = env.uploadBytes(dev.DeviceToken, "up-dup-fail", protocol.UploadPartPrimary, 0, dupData)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("upload dup-fail: %d %s", resp.StatusCode, string(body))
	}
	dupReq := protocol.CommitRequest{
		MediaType:      protocol.MediaTypePhoto,
		Filename:       "IMG_DUP.jpg",
		OriginalSHA256: dupHash,
		PayloadSHA256:  dupHash,
		TakenAt:        "2026-06-15T21:05:00Z",
		DeviceName:     "Phone X",
	}
	fake.mu.Lock()
	fake.failErr = errors.New("fail before baseline")
	fake.mu.Unlock()
	resp, body = env.doJSON(http.MethodPost, "/api/v1/uploads/up-dup-fail/commit", dev.DeviceToken, dupReq)
	assertErrorCode(t, resp, body, http.StatusInternalServerError, protocol.ErrorCodeDestinationError)

	// Seed ledger so subsequent commit hits duplicate branch.
	if _, _, err := env.store.RecordBaseline(context.Background(), dev.DeviceID, []protocol.BaselineItem{{
		OriginalSHA256: dupHash,
		MediaType:      protocol.MediaTypePhoto,
		TakenAt:        "2026-06-15T21:05:00Z",
		Filename:       "IMG_DUP.jpg",
	}}); err != nil {
		t.Fatalf("seed baseline dup: %v", err)
	}
	resp, body = env.uploadBytes(dev.DeviceToken, "up-dup-new", protocol.UploadPartPrimary, 0, dupData)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("upload dup-new: %d %s", resp.StatusCode, string(body))
	}
	resp, body = env.doJSON(http.MethodPost, "/api/v1/uploads/up-dup-new/commit", dev.DeviceToken, dupReq)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("commit duplicate: %d %s", resp.StatusCode, string(body))
	}
	var dupResp protocol.CommitResponse
	if err := json.Unmarshal(body, &dupResp); err != nil {
		t.Fatalf("unmarshal duplicate: %v", err)
	}
	if dupResp.Status != protocol.CommitStatusDuplicate {
		t.Fatalf("expected duplicate status, got %+v", dupResp)
	}
	if _, err := env.staging.Status("up-dup-fail"); !errors.Is(err, staging.ErrNotFound) {
		t.Fatalf("expected residual failed staging up-dup-fail cleaned, got %v", err)
	}
	if _, err := env.staging.Status("up-dup-new"); !errors.Is(err, staging.ErrNotFound) {
		t.Fatalf("expected duplicate staging up-dup-new cleaned, got %v", err)
	}
	failed, err = env.engine.FailedRecords(context.Background())
	if err != nil || len(failed) != 0 {
		t.Fatalf("expected 0 failed records after duplicate closeout, got %+v err=%v", failed, err)
	}
	evMu.Lock()
	gotDismissed := dismissedEvents
	evMu.Unlock()
	if gotDismissed != 1 {
		t.Fatalf("expected 1 EventRecordDismissed, got %d", gotDismissed)
	}
}

func TestDismissFailedAndHashLockSerialization(t *testing.T) {
	fake := &flakySink{
		kind:    protocol.DestinationApplePhotos,
		failErr: errors.New("initial fail"),
	}
	env := newTestEnv(t, 0, false, fake)
	dev := env.pairDevice("dev-dismiss", "Phone X")

	// 1. Seed an imported record and verify DismissFailed rejects it.
	impData := []byte("imported-cannot-dismiss")
	impHash := sha256Hex(impData)
	impReq := protocol.CommitRequest{
		MediaType:      protocol.MediaTypePhoto,
		Filename:       "IMG_IMP.jpg",
		OriginalSHA256: impHash,
		PayloadSHA256:  impHash,
		TakenAt:        "2026-06-15T22:00:00Z",
		DeviceName:     "Phone X",
	}
	impRec, _, err := env.store.RecordImported(context.Background(), dev.DeviceID, "up-imp", impReq, protocol.DestinationApplePhotos, false, "")
	if err != nil {
		t.Fatalf("seed imported: %v", err)
	}
	if err := env.engine.DismissFailed(context.Background(), impRec.ID); !errors.Is(err, store.ErrNotFound) {
		t.Fatalf("DismissFailed on imported err=%v, want store.ErrNotFound", err)
	}
	if err := env.engine.DismissFailed(context.Background(), "nonexistent"); !errors.Is(err, store.ErrNotFound) {
		t.Fatalf("DismissFailed on nonexistent err=%v, want store.ErrNotFound", err)
	}

	// 2. DismissFailed removes failed record & staging, preserves ledger, emits EventRecordDismissed reentrantly.
	var sawDismissed atomic.Bool
	unsub := env.engine.Subscribe(func(ev Event) {
		if ev.Type == EventRecordDismissed {
			sawDismissed.Store(true)
			_, _ = env.engine.FailedRecords(context.Background())
		}
	})
	defer unsub()

	failData := []byte("dismiss-me-bytes")
	failHash := sha256Hex(failData)
	resp, body := env.uploadBytes(dev.DeviceToken, "up-dismiss", protocol.UploadPartPrimary, 0, failData)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("upload dismiss: %d %s", resp.StatusCode, string(body))
	}
	failReq := protocol.CommitRequest{
		MediaType:      protocol.MediaTypePhoto,
		Filename:       "IMG_DISMISS.jpg",
		OriginalSHA256: failHash,
		PayloadSHA256:  failHash,
		TakenAt:        "2026-06-15T22:01:00Z",
		DeviceName:     "Phone X",
	}
	resp, body = env.doJSON(http.MethodPost, "/api/v1/uploads/up-dismiss/commit", dev.DeviceToken, failReq)
	assertErrorCode(t, resp, body, http.StatusInternalServerError, protocol.ErrorCodeDestinationError)

	failed, err := env.engine.FailedRecords(context.Background())
	if err != nil || len(failed) != 1 {
		t.Fatalf("expected 1 failed record, got %+v err=%v", failed, err)
	}
	if err := env.engine.DismissFailed(context.Background(), failed[0].ID); err != nil {
		t.Fatalf("DismissFailed: %v", err)
	}
	if _, err := env.store.GetRecord(context.Background(), failed[0].ID); !errors.Is(err, store.ErrNotFound) {
		t.Fatalf("expected dismissed record gone, got %v", err)
	}
	if _, err := env.staging.Status("up-dismiss"); !errors.Is(err, staging.ErrNotFound) {
		t.Fatalf("expected dismissed staging deleted, got %v", err)
	}
	if exists, _ := env.store.HasFingerprint(context.Background(), failHash); exists {
		t.Fatalf("DismissFailed must not touch ledger")
	}
	if !sawDismissed.Load() {
		t.Fatalf("expected EventRecordDismissed emitted")
	}

	// 3. DismissFailed waits for in-flight RetryFailed Ingest holding lockHash and never deletes staging mid-Ingest.
	lockData := []byte("lock-serialization-bytes")
	lockHash := sha256Hex(lockData)
	resp, body = env.uploadBytes(dev.DeviceToken, "up-lock", protocol.UploadPartPrimary, 0, lockData)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("upload lock: %d %s", resp.StatusCode, string(body))
	}
	lockReq := protocol.CommitRequest{
		MediaType:      protocol.MediaTypePhoto,
		Filename:       "IMG_LOCK.jpg",
		OriginalSHA256: lockHash,
		PayloadSHA256:  lockHash,
		TakenAt:        "2026-06-15T22:02:00Z",
		DeviceName:     "Phone X",
	}
	resp, body = env.doJSON(http.MethodPost, "/api/v1/uploads/up-lock/commit", dev.DeviceToken, lockReq)
	assertErrorCode(t, resp, body, http.StatusInternalServerError, protocol.ErrorCodeDestinationError)

	failed, err = env.engine.FailedRecords(context.Background())
	if err != nil || len(failed) != 1 {
		t.Fatalf("expected 1 failed record for lock test, got %+v err=%v", failed, err)
	}

	gate := make(chan struct{})
	entered := make(chan struct{}, 1)
	fake.mu.Lock()
	fake.failErr = nil
	fake.gate = gate
	fake.entered = entered
	fake.mu.Unlock()

	retryDone := make(chan error, 1)
	go func() {
		_, rErr := env.engine.RetryFailed(context.Background(), failed[0].ID)
		retryDone <- rErr
	}()

	<-entered

	dismissDone := make(chan error, 1)
	go func() {
		dismissDone <- env.engine.DismissFailed(context.Background(), failed[0].ID)
	}()

	// While Ingest holds lockHash, DismissFailed must remain blocked and staging must still exist.
	select {
	case err := <-dismissDone:
		t.Fatalf("DismissFailed returned while Ingest held lockHash: %v", err)
	case <-time.After(30 * time.Millisecond):
	}
	if _, err := env.staging.Status("up-lock"); err != nil {
		t.Fatalf("staging deleted while Ingest held lockHash: %v", err)
	}

	close(gate)
	if err := <-retryDone; err != nil {
		t.Fatalf("RetryFailed failed: %v", err)
	}
	if err := <-dismissDone; !errors.Is(err, store.ErrNotFound) {
		t.Fatalf("DismissFailed after RetryFailed succeeded err=%v, want store.ErrNotFound", err)
	}
}
