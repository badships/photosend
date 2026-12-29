package store

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/badships/photosend/server/internal/protocol"
)

func openTestStore(t *testing.T) (*Store, string) {
	t.Helper()
	dbPath := filepath.Join(t.TempDir(), "nested", "photosend.db")
	s, err := Open(dbPath)
	if err != nil {
		t.Fatalf("Open(%q) failed: %v", dbPath, err)
	}
	t.Cleanup(func() { _ = s.Close() })
	return s, dbPath
}

func makeHash(seed string) string {
	sum := sha256.Sum256([]byte(seed))
	return hex.EncodeToString(sum[:])
}

func TestOpenPragmasAndReopen(t *testing.T) {
	s, dbPath := openTestStore(t)
	ctx := context.Background()

	var journalMode string
	if err := s.db.QueryRowContext(ctx, "PRAGMA journal_mode").Scan(&journalMode); err != nil {
		t.Fatalf("query journal_mode: %v", err)
	}
	if !strings.EqualFold(journalMode, "wal") {
		t.Fatalf("journal_mode = %q, want wal", journalMode)
	}

	var busyTimeout int
	if err := s.db.QueryRowContext(ctx, "PRAGMA busy_timeout").Scan(&busyTimeout); err != nil {
		t.Fatalf("query busy_timeout: %v", err)
	}
	if busyTimeout != 5000 {
		t.Fatalf("busy_timeout = %d, want 5000", busyTimeout)
	}

	var foreignKeys int
	if err := s.db.QueryRowContext(ctx, "PRAGMA foreign_keys").Scan(&foreignKeys); err != nil {
		t.Fatalf("query foreign_keys: %v", err)
	}
	if foreignKeys != 1 {
		t.Fatalf("foreign_keys = %d, want 1", foreignKeys)
	}

	h := makeHash("persist-check")
	if _, _, err := s.RecordBaseline(ctx, "dev-1", []protocol.BaselineItem{
		{
			OriginalSHA256: h,
			MediaType:      protocol.MediaTypePhoto,
			TakenAt:        "2026-12-01T08:00:00Z",
			Filename:       "IMG_0001.JPG",
		},
	}); err != nil {
		t.Fatalf("RecordBaseline: %v", err)
	}
	if err := s.Close(); err != nil {
		t.Fatalf("Close: %v", err)
	}

	s2, err := Open(dbPath)
	if err != nil {
		t.Fatalf("reopen failed: %v", err)
	}
	defer func() { _ = s2.Close() }()

	ok, err := s2.HasFingerprint(ctx, h)
	if err != nil || !ok {
		t.Fatalf("HasFingerprint after reopen = (%v, %v), want (true, nil)", ok, err)
	}
}

func TestCheckFingerprintsEmptyDedupAnd1000Batch(t *testing.T) {
	s, _ := openTestStore(t)
	ctx := context.Background()

	existing, missing, err := s.CheckFingerprints(ctx, nil)
	if err != nil {
		t.Fatalf("CheckFingerprints(nil): %v", err)
	}
	if existing == nil || missing == nil || len(existing) != 0 || len(missing) != 0 {
		t.Fatalf("expected non-nil empty slices, got existing=%#v missing=%#v", existing, missing)
	}

	// Seed 400 baseline items.
	const total = 1000
	const seeded = 400
	items := make([]protocol.BaselineItem, seeded)
	for i := 0; i < seeded; i++ {
		items[i] = protocol.BaselineItem{
			OriginalSHA256: makeHash(fmt.Sprintf("batch-%d", i)),
			MediaType:      protocol.MediaTypePhoto,
			TakenAt:        "2026-12-02T10:00:00Z",
			Filename:       fmt.Sprintf("IMG_%04d.JPG", i),
		}
	}
	recorded, already, err := s.RecordBaseline(ctx, "dev-batch", items)
	if err != nil {
		t.Fatalf("RecordBaseline 400: %v", err)
	}
	if recorded != seeded || already != 0 {
		t.Fatalf("RecordBaseline = (%d, %d), want (%d, 0)", recorded, already, seeded)
	}

	// Query 1000 hashes with duplicates inside the batch.
	query := make([]string, total)
	for i := 0; i < total; i++ {
		if i < 950 {
			query[i] = makeHash(fmt.Sprintf("batch-%d", i))
		} else {
			query[i] = makeHash(fmt.Sprintf("batch-%d", i-950))
		}
	}
	existing, missing, err = s.CheckFingerprints(ctx, query)
	if err != nil {
		t.Fatalf("CheckFingerprints(1000): %v", err)
	}
	if len(existing) != seeded {
		t.Fatalf("len(existing) = %d, want %d", len(existing), seeded)
	}
	if len(missing) != 950-seeded {
		t.Fatalf("len(missing) = %d, want %d", len(missing), 950-seeded)
	}

	// Verify exact 1000 unique hashes all missing/existing with no SQLite limit error.
	unique1000 := make([]string, total)
	for i := 0; i < total; i++ {
		unique1000[i] = makeHash(fmt.Sprintf("batch-%d", i))
	}
	existing, missing, err = s.CheckFingerprints(ctx, unique1000)
	if err != nil {
		t.Fatalf("CheckFingerprints(unique 1000): %v", err)
	}
	if len(existing) != seeded || len(missing) != total-seeded {
		t.Fatalf("unique1000 = (%d existing, %d missing), want (%d, %d)",
			len(existing), len(missing), seeded, total-seeded)
	}

	// Also verify all-existing returns non-nil empty missing slice.
	onlySeeded := unique1000[:seeded]
	existing, missing, err = s.CheckFingerprints(ctx, onlySeeded)
	if err != nil {
		t.Fatalf("CheckFingerprints(onlySeeded): %v", err)
	}
	if len(existing) != seeded || missing == nil || len(missing) != 0 {
		t.Fatalf("onlySeeded got existing=%d missing=%#v", len(existing), missing)
	}
}

func TestRecordBaselineIdempotentDualFingerprint(t *testing.T) {
	s, _ := openTestStore(t)
	ctx := context.Background()

	primary := makeHash("pair-primary")
	companion := makeHash("pair-companion")
	single := makeHash("single-photo")

	items := []protocol.BaselineItem{
		{
			OriginalSHA256:          primary,
			CompanionOriginalSHA256: companion,
			MediaType:               protocol.MediaTypeLivePhotoPair,
			TakenAt:                 "2026-12-03T12:00:00+08:00",
			Filename:                "IMG_1001.HEIC",
		},
		{
			OriginalSHA256: single,
			MediaType:      protocol.MediaTypePhoto,
			TakenAt:        "2026-12-03T12:05:00Z",
			Filename:       "IMG_1002.JPG",
		},
	}

	// Per-item tally: 2 items recorded even though 3 ledger rows exist.
	recorded, already, err := s.RecordBaseline(ctx, "dev-1", items)
	if err != nil {
		t.Fatalf("first RecordBaseline: %v", err)
	}
	if recorded != 2 || already != 0 {
		t.Fatalf("first RecordBaseline = (%d, %d), want (2, 0)", recorded, already)
	}

	// Re-submitting is idempotent.
	recorded, already, err = s.RecordBaseline(ctx, "dev-1", items)
	if err != nil {
		t.Fatalf("second RecordBaseline: %v", err)
	}
	if recorded != 0 || already != 2 {
		t.Fatalf("second RecordBaseline = (%d, %d), want (0, 2)", recorded, already)
	}

	// Companion hash must be present with source='companion'.
	existing, missing, err := s.CheckFingerprints(ctx, []string{companion})
	if err != nil {
		t.Fatalf("CheckFingerprints companion: %v", err)
	}
	if len(existing) != 1 || existing[0] != companion || len(missing) != 0 {
		t.Fatalf("companion check = (%v, %v), want ([%s], [])", existing, missing, companion)
	}

	var src string
	if err := s.db.QueryRowContext(ctx, "SELECT source FROM ledger WHERE original_sha256 = ?", companion).Scan(&src); err != nil {
		t.Fatalf("query companion source: %v", err)
	}
	if src != string(LedgerSourceCompanion) {
		t.Fatalf("companion source = %q, want %q", src, LedgerSourceCompanion)
	}

	// Primary already existed without companion, then later baseline adds companion.
	p2 := makeHash("pair2-primary")
	c2 := makeHash("pair2-companion")
	if _, _, err := s.RecordBaseline(ctx, "dev-1", []protocol.BaselineItem{
		{
			OriginalSHA256: p2,
			MediaType:      protocol.MediaTypeLivePhotoPair,
			TakenAt:        "2026-12-03T12:10:00Z",
			Filename:       "IMG_1003.HEIC",
		},
	}); err != nil {
		t.Fatalf("RecordBaseline p2 only: %v", err)
	}
	if recorded, already, err = s.RecordBaseline(ctx, "dev-1", []protocol.BaselineItem{
		{
			OriginalSHA256:          p2,
			CompanionOriginalSHA256: c2,
			MediaType:               protocol.MediaTypeLivePhotoPair,
			TakenAt:                 "2026-12-03T12:10:00Z",
			Filename:                "IMG_1003.HEIC",
		},
	}); err != nil {
		t.Fatalf("RecordBaseline p2+c2: %v", err)
	}
	if recorded != 0 || already != 1 {
		t.Fatalf("p2+c2 tally = (%d, %d), want (0, 1)", recorded, already)
	}
	ok, err := s.HasFingerprint(ctx, c2)
	if err != nil || !ok {
		t.Fatalf("HasFingerprint(c2) = (%v, %v), want (true, nil)", ok, err)
	}
}

func TestDevicesAuthHashOnlyAndSingleDeviceRevocation(t *testing.T) {
	s, _ := openTestStore(t)
	ctx := context.Background()

	t0 := time.Date(2026, 12, 10, 9, 0, 0, 0, time.UTC)
	s.now = func() time.Time { return t0 }

	rawTokA := "tok-device-a-example-001"
	rawTokB := "tok-device-b-example-002"

	devA, err := s.UpsertDevice(ctx, "dev-a", "Pixel Example A", rawTokA)
	if err != nil {
		t.Fatalf("UpsertDevice A: %v", err)
	}
	devB, err := s.UpsertDevice(ctx, "dev-b", "Pixel Example B", rawTokB)
	if err != nil {
		t.Fatalf("UpsertDevice B: %v", err)
	}

	// Database must store only SHA-256 hex digest, never raw tokens.
	var storedHash string
	if err := s.db.QueryRowContext(ctx, "SELECT token_hash FROM devices WHERE device_id = ?", "dev-a").Scan(&storedHash); err != nil {
		t.Fatalf("query token_hash: %v", err)
	}
	if storedHash == rawTokA || storedHash != makeHash(rawTokA) {
		t.Fatalf("token_hash = %q, want sha256(%q)", storedHash, rawTokA)
	}
	if devA.TokenHash != storedHash {
		t.Fatalf("devA.TokenHash mismatch")
	}
	if rawJSON, err := json.Marshal(devA); err != nil || strings.Contains(string(rawJSON), storedHash) {
		t.Fatalf("device JSON leaked token hash: %s (err=%v)", rawJSON, err)
	}

	// Authenticate updates last_seen_at.
	t1 := t0.Add(5 * time.Minute)
	s.now = func() time.Time { return t1 }

	authedA, err := s.AuthenticateToken(ctx, rawTokA)
	if err != nil {
		t.Fatalf("AuthenticateToken A: %v", err)
	}
	if authedA.DeviceID != "dev-a" || !authedA.LastSeenAt.Equal(t1) {
		t.Fatalf("authedA = %+v, want dev-a at %v", authedA, t1)
	}

	// Empty and wrong tokens fail with ErrUnauthorized.
	for _, bad := range []string{"", "wrong-token"} {
		if _, err := s.AuthenticateToken(ctx, bad); !errors.Is(err, ErrUnauthorized) {
			t.Fatalf("AuthenticateToken(%q) err = %v, want ErrUnauthorized", bad, err)
		}
	}

	// Revoke A: A fails immediately; B continues working.
	if err := s.RevokeDevice(ctx, "dev-a"); err != nil {
		t.Fatalf("RevokeDevice A: %v", err)
	}
	if _, err := s.AuthenticateToken(ctx, rawTokA); !errors.Is(err, ErrUnauthorized) {
		t.Fatalf("revoked device A err = %v, want ErrUnauthorized", err)
	}
	authedB, err := s.AuthenticateToken(ctx, rawTokB)
	if err != nil || authedB.DeviceID != devB.DeviceID {
		t.Fatalf("device B after revoking A = (%+v, %v), want dev-b", authedB, err)
	}
	if err := s.RevokeDevice(ctx, "no-such-device"); !errors.Is(err, ErrNotFound) {
		t.Fatalf("RevokeDevice missing err = %v, want ErrNotFound", err)
	}

	// Re-pairing A rotates token, clears revoked_at, and keeps created_at.
	t2 := t0.Add(10 * time.Minute)
	s.now = func() time.Time { return t2 }
	rawTokA2 := "tok-device-a-rotated-003"
	repairedA, err := s.UpsertDevice(ctx, "dev-a", "Pixel Example A Renamed", rawTokA2)
	if err != nil {
		t.Fatalf("re-pair A: %v", err)
	}
	if repairedA.RevokedAt != nil || !repairedA.CreatedAt.Equal(t0) || repairedA.DeviceName != "Pixel Example A Renamed" {
		t.Fatalf("unexpected repairedA: %+v", repairedA)
	}
	if _, err := s.AuthenticateToken(ctx, rawTokA); !errors.Is(err, ErrUnauthorized) {
		t.Fatalf("old token after rotate err = %v, want ErrUnauthorized", err)
	}
	if _, err := s.AuthenticateToken(ctx, rawTokA2); err != nil {
		t.Fatalf("new token after rotate failed: %v", err)
	}

	devices, err := s.ListDevices(ctx)
	if err != nil || len(devices) != 2 {
		t.Fatalf("ListDevices = (%d, %v), want 2", len(devices), err)
	}
}

func TestFailedRecordAtomicRetryAndTodayCount(t *testing.T) {
	s, _ := openTestStore(t)
	ctx := context.Background()

	cst := time.FixedZone("CST", 8*3600)
	// Yesterday 23:50 CST == 15:50 UTC.
	yesterday := time.Date(2026, 12, 28, 23, 50, 0, 0, cst)
	todayStart := time.Date(2026, 12, 29, 0, 0, 0, 0, cst)
	todayMorning := time.Date(2026, 12, 29, 9, 30, 0, 0, cst)

	// 1. Imported yesterday: must NOT count toward today in CST.
	s.now = func() time.Time { return yesterday }
	prevReq := protocol.CommitRequest{
		MediaType:      protocol.MediaTypePhoto,
		Filename:       "IMG_PREV.JPG",
		OriginalSHA256: makeHash("prev-orig"),
		PayloadSHA256:  makeHash("prev-orig"),
		TakenAt:        "2026-12-28T20:00:00+08:00",
		DeviceName:     "Phone Example",
	}
	if _, _, err := s.RecordImported(ctx, "dev-1", "up-prev", prevReq, protocol.DestinationLocalFolder, false, ""); err != nil {
		t.Fatalf("RecordImported prev: %v", err)
	}

	// 2. Failed record: must NOT insert into ledger.
	s.now = func() time.Time { return yesterday }
	failPrimary := makeHash("retry-pair-primary")
	failCompanion := makeHash("retry-pair-companion")
	failReq := protocol.CommitRequest{
		MediaType:               protocol.MediaTypeLivePhotoPair,
		Filename:                "IMG_RETRY.HEIC",
		OriginalSHA256:          failPrimary,
		PayloadSHA256:           makeHash("retry-pair-payload"),
		CompanionFilename:       "IMG_RETRY.MOV",
		CompanionOriginalSHA256: failCompanion,
		CompanionPayloadSHA256:  failCompanion,
		TakenAt:                 "2026-12-28T21:00:00+08:00",
		DeviceName:              "Phone Example",
		StrippedStatic:          true,
	}
	failedRec, _, err := s.RecordFailed(ctx, "up-retry", "dev-1", failReq, protocol.DestinationLocalFolder, "disk full")
	if err != nil {
		t.Fatalf("RecordFailed: %v", err)
	}
	if failedRec.Status != RecordStatusFailed || failedRec.ErrorMessage != "disk full" {
		t.Fatalf("unexpected failedRec: %+v", failedRec)
	}
	for _, h := range []string{failPrimary, failCompanion} {
		ok, err := s.HasFingerprint(ctx, h)
		if err != nil || ok {
			t.Fatalf("failed record leaked hash %s into ledger: (%v, %v)", h, ok, err)
		}
	}

	if err := s.UpdateFailedError(ctx, failedRec.ID, "permission denied"); err != nil {
		t.Fatalf("UpdateFailedError: %v", err)
	}
	got, err := s.GetRecord(ctx, failedRec.ID)
	if err != nil || got.ErrorMessage != "permission denied" {
		t.Fatalf("GetRecord after UpdateFailedError = (%+v, %v)", got, err)
	}

	failedList, err := s.FailedRecords(ctx)
	if err != nil || len(failedList) != 1 || failedList[0].ID != failedRec.ID {
		t.Fatalf("FailedRecords = (%+v, %v)", failedList, err)
	}

	// 3. Retry succeeds today: atomically writes both fingerprints and updates status.
	s.now = func() time.Time { return todayMorning }
	retried, err := s.MarkRetrySucceeded(ctx, failedRec.ID, "dev-1", failReq, protocol.DestinationApplePhotos, true, "")
	if err != nil {
		t.Fatalf("MarkRetrySucceeded: %v", err)
	}
	if retried.Status != RecordStatusImported || !retried.DegradedStatic || retried.ErrorMessage != "" || retried.Destination != protocol.DestinationApplePhotos {
		t.Fatalf("unexpected retried record: %+v", retried)
	}
	for _, h := range []string{failPrimary, failCompanion} {
		ok, err := s.HasFingerprint(ctx, h)
		if err != nil || !ok {
			t.Fatalf("retried hash %s missing from ledger: (%v, %v)", h, ok, err)
		}
	}
	failedList, err = s.FailedRecords(ctx)
	if err != nil || failedList == nil || len(failedList) != 0 {
		t.Fatalf("FailedRecords after retry = (%#v, %v), want empty non-nil", failedList, err)
	}
	if err := s.UpdateFailedError(ctx, failedRec.ID, "should fail"); !errors.Is(err, ErrNotFound) {
		t.Fatalf("UpdateFailedError on imported record err = %v, want ErrNotFound", err)
	}

	// 4. Imported at exact midnight CST counts toward today in CST.
	s.now = func() time.Time { return todayStart }
	midnightReq := protocol.CommitRequest{
		MediaType:      protocol.MediaTypePhoto,
		Filename:       "IMG_MIDNIGHT.JPG",
		OriginalSHA256: makeHash("midnight"),
		PayloadSHA256:  makeHash("midnight"),
		TakenAt:        "2026-12-29T00:00:00+08:00",
		DeviceName:     "Phone Example",
	}
	if _, _, err := s.RecordImported(ctx, "dev-1", "up-mid", midnightReq, protocol.DestinationLocalFolder, false, ""); err != nil {
		t.Fatalf("RecordImported midnight: %v", err)
	}

	countCST, err := s.TodayImportedCount(ctx, todayMorning)
	if err != nil || countCST != 2 {
		t.Fatalf("TodayImportedCount(CST) = (%d, %v), want 2", countCST, err)
	}
	// In UTC on 2026-12-28 (yesterday 15:50 UTC and todayStart 16:00 UTC both fall on 2026-12-28 UTC).
	countUTC, err := s.TodayImportedCount(ctx, time.Date(2026, 12, 28, 18, 0, 0, 0, time.UTC))
	if err != nil || countUTC != 2 {
		t.Fatalf("TodayImportedCount(UTC 2026-12-28) = (%d, %v), want 2", countUTC, err)
	}
	countUTCNext, err := s.TodayImportedCount(ctx, time.Date(2026, 12, 29, 8, 0, 0, 0, time.UTC))
	if err != nil || countUTCNext != 1 {
		t.Fatalf("TodayImportedCount(UTC 2026-12-29) = (%d, %v), want 1", countUTCNext, err)
	}

	recent, err := s.RecentRecords(ctx, 2)
	if err != nil || len(recent) != 2 {
		t.Fatalf("RecentRecords(2) = (%d, %v), want 2", len(recent), err)
	}
	if recent[0].ID != retried.ID {
		t.Fatalf("recent[0].ID = %s, want %s (most recently updated)", recent[0].ID, retried.ID)
	}
	emptyRecent, err := s.RecentRecords(ctx, 0)
	if err != nil || emptyRecent == nil || len(emptyRecent) != 0 {
		t.Fatalf("RecentRecords(0) = (%#v, %v), want empty non-nil", emptyRecent, err)
	}
	if _, err := s.GetRecord(ctx, "missing"); !errors.Is(err, ErrNotFound) {
		t.Fatalf("GetRecord(missing) err = %v, want ErrNotFound", err)
	}
}

func TestRecordImportedAndRetryDegradeReason(t *testing.T) {
	s, _ := openTestStore(t)
	ctx := context.Background()

	makeReq := func(seed, name string, mediaType protocol.MediaType) protocol.CommitRequest {
		h := makeHash(seed)
		return protocol.CommitRequest{
			MediaType:      mediaType,
			Filename:       name,
			OriginalSHA256: h,
			PayloadSHA256:  h,
			TakenAt:        "2026-12-29T10:00:00Z",
			DeviceName:     "Phone X",
		}
	}

	// RecordImported with degradedStatic=true trims and persists degradeReason.
	degReq := makeReq("deg-imp", "MVIMG_001.jpg", protocol.MediaTypeMotionPhoto)
	impDeg, _, err := s.RecordImported(ctx, "dev-1", "up-deg-imp", degReq, protocol.DestinationApplePhotos, true, "  [motion_photo_parse] missing video tail  ")
	if err != nil {
		t.Fatalf("RecordImported degraded: %v", err)
	}
	wantDeg := "[motion_photo_parse] missing video tail"
	if !impDeg.DegradedStatic || impDeg.ErrorMessage != wantDeg {
		t.Fatalf("impDeg = (%v, %q), want (true, %q)", impDeg.DegradedStatic, impDeg.ErrorMessage, wantDeg)
	}
	gotDeg, err := s.GetRecord(ctx, impDeg.ID)
	if err != nil || !gotDeg.DegradedStatic || gotDeg.ErrorMessage != wantDeg {
		t.Fatalf("GetRecord impDeg = (%+v, %v), want degraded with %q", gotDeg, err, wantDeg)
	}

	// RecordImported with degradedStatic=false forces error_message to "".
	cleanReq := makeReq("clean-imp", "IMG_002.jpg", protocol.MediaTypePhoto)
	impClean, _, err := s.RecordImported(ctx, "dev-1", "up-clean-imp", cleanReq, protocol.DestinationApplePhotos, false, "  must be cleared  ")
	if err != nil {
		t.Fatalf("RecordImported clean: %v", err)
	}
	if impClean.DegradedStatic || impClean.ErrorMessage != "" {
		t.Fatalf("impClean = (%v, %q), want (false, \"\")", impClean.DegradedStatic, impClean.ErrorMessage)
	}
	gotClean, err := s.GetRecord(ctx, impClean.ID)
	if err != nil || gotClean.DegradedStatic || gotClean.ErrorMessage != "" {
		t.Fatalf("GetRecord impClean = (%+v, %v), want empty error_message", gotClean, err)
	}

	// MarkRetrySucceeded with degradedStatic=true overwrites failure message with trimmed degradeReason.
	retryDegReq := makeReq("retry-deg", "MVIMG_003.jpg", protocol.MediaTypeMotionPhoto)
	failedDeg, _, err := s.RecordFailed(ctx, "up-retry-deg", "dev-1", retryDegReq, protocol.DestinationApplePhotos, "old failure")
	if err != nil {
		t.Fatalf("RecordFailed retryDeg: %v", err)
	}
	wantRetryDeg := "[assemble_live_photo] readback mismatch"
	retriedDeg, err := s.MarkRetrySucceeded(ctx, failedDeg.ID, "dev-1", retryDegReq, protocol.DestinationApplePhotos, true, "  "+wantRetryDeg+"\n")
	if err != nil {
		t.Fatalf("MarkRetrySucceeded degraded: %v", err)
	}
	if retriedDeg.Status != RecordStatusImported || !retriedDeg.DegradedStatic || retriedDeg.ErrorMessage != wantRetryDeg {
		t.Fatalf("retriedDeg = %+v, want imported degraded %q", retriedDeg, wantRetryDeg)
	}
	gotRetryDeg, err := s.GetRecord(ctx, failedDeg.ID)
	if err != nil || !gotRetryDeg.DegradedStatic || gotRetryDeg.ErrorMessage != wantRetryDeg {
		t.Fatalf("GetRecord retriedDeg = (%+v, %v), want %q", gotRetryDeg, err, wantRetryDeg)
	}

	// MarkRetrySucceeded with degradedStatic=false clears old failure message even when reason is non-empty.
	retryCleanReq := makeReq("retry-clean", "IMG_004.jpg", protocol.MediaTypePhoto)
	failedClean, _, err := s.RecordFailed(ctx, "up-retry-clean", "dev-1", retryCleanReq, protocol.DestinationApplePhotos, "old failure")
	if err != nil {
		t.Fatalf("RecordFailed retryClean: %v", err)
	}
	retriedClean, err := s.MarkRetrySucceeded(ctx, failedClean.ID, "dev-1", retryCleanReq, protocol.DestinationApplePhotos, false, "  ignored  ")
	if err != nil {
		t.Fatalf("MarkRetrySucceeded clean: %v", err)
	}
	if retriedClean.Status != RecordStatusImported || retriedClean.DegradedStatic || retriedClean.ErrorMessage != "" {
		t.Fatalf("retriedClean = %+v, want imported clean empty error_message", retriedClean)
	}
	gotRetryClean, err := s.GetRecord(ctx, failedClean.ID)
	if err != nil || gotRetryClean.DegradedStatic || gotRetryClean.ErrorMessage != "" {
		t.Fatalf("GetRecord retriedClean = (%+v, %v), want empty error_message", gotRetryClean, err)
	}

	// MarkRetrySucceeded with degradedStatic=true and whitespace-only reason persists "".
	retryBlankReq := makeReq("retry-blank", "MVIMG_005.jpg", protocol.MediaTypeMotionPhoto)
	failedBlank, _, err := s.RecordFailed(ctx, "up-retry-blank", "dev-1", retryBlankReq, protocol.DestinationApplePhotos, "old failure")
	if err != nil {
		t.Fatalf("RecordFailed retryBlank: %v", err)
	}
	retriedBlank, err := s.MarkRetrySucceeded(ctx, failedBlank.ID, "dev-1", retryBlankReq, protocol.DestinationApplePhotos, true, "   \t ")
	if err != nil {
		t.Fatalf("MarkRetrySucceeded blank: %v", err)
	}
	if !retriedBlank.DegradedStatic || retriedBlank.ErrorMessage != "" {
		t.Fatalf("retriedBlank = %+v, want degraded with empty error_message", retriedBlank)
	}
}

func TestConcurrentAccessRaceSafe(t *testing.T) {
	s, _ := openTestStore(t)
	ctx := context.Background()

	const workers = 16
	const opsPerWorker = 10

	var wg sync.WaitGroup
	errCh := make(chan error, workers*opsPerWorker*4)

	for w := 0; w < workers; w++ {
		wg.Add(1)
		go func(workerID int) {
			defer wg.Done()
			devID := fmt.Sprintf("dev-%d", workerID)
			rawToken := fmt.Sprintf("tok-concurrent-%d", workerID)
			if _, err := s.UpsertDevice(ctx, devID, fmt.Sprintf("Device %d", workerID), rawToken); err != nil {
				errCh <- fmt.Errorf("UpsertDevice %d: %w", workerID, err)
				return
			}
			for i := 0; i < opsPerWorker; i++ {
				if _, err := s.AuthenticateToken(ctx, rawToken); err != nil {
					errCh <- fmt.Errorf("AuthenticateToken %d/%d: %w", workerID, i, err)
					return
				}
				baseHash := makeHash(fmt.Sprintf("conc-base-%d-%d", workerID, i))
				if _, _, err := s.RecordBaseline(ctx, devID, []protocol.BaselineItem{
					{
						OriginalSHA256: baseHash,
						MediaType:      protocol.MediaTypePhoto,
						TakenAt:        "2026-12-29T08:00:00Z",
						Filename:       fmt.Sprintf("BASE_%d_%d.JPG", workerID, i),
					},
				}); err != nil {
					errCh <- fmt.Errorf("RecordBaseline %d/%d: %w", workerID, i, err)
					return
				}
				impHash := makeHash(fmt.Sprintf("conc-imp-%d-%d", workerID, i))
				req := protocol.CommitRequest{
					MediaType:      protocol.MediaTypePhoto,
					Filename:       fmt.Sprintf("IMP_%d_%d.JPG", workerID, i),
					OriginalSHA256: impHash,
					PayloadSHA256:  impHash,
					TakenAt:        "2026-12-29T09:00:00Z",
					DeviceName:     fmt.Sprintf("Device %d", workerID),
				}
				if _, _, err := s.RecordImported(ctx, devID, fmt.Sprintf("up-%d-%d", workerID, i), req, protocol.DestinationLocalFolder, false, ""); err != nil {
					errCh <- fmt.Errorf("RecordImported %d/%d: %w", workerID, i, err)
					return
				}
				if _, _, err := s.CheckFingerprints(ctx, []string{baseHash, impHash}); err != nil {
					errCh <- fmt.Errorf("CheckFingerprints %d/%d: %w", workerID, i, err)
					return
				}
				if _, err := s.TodayImportedCount(ctx, time.Now()); err != nil {
					errCh <- fmt.Errorf("TodayImportedCount %d/%d: %w", workerID, i, err)
					return
				}
			}
		}(w)
	}

	wg.Wait()
	close(errCh)
	for err := range errCh {
		t.Error(err)
	}

	count, err := s.TodayImportedCount(ctx, time.Now())
	if err != nil {
		t.Fatalf("TodayImportedCount final: %v", err)
	}
	if count != workers*opsPerWorker {
		t.Fatalf("final TodayImportedCount = %d, want %d", count, workers*opsPerWorker)
	}
}

func assertStringSliceEqual(t *testing.T, label string, got, want []string) {
	t.Helper()
	if len(got) != len(want) {
		t.Fatalf("%s = %v, want %v", label, got, want)
	}
	for i := range want {
		if got[i] != want[i] {
			t.Fatalf("%s = %v, want %v", label, got, want)
		}
	}
}

func insertRawSyncRecord(t *testing.T, s *Store, rec SyncRecord) {
	t.Helper()
	_, err := s.db.ExecContext(context.Background(), `
		INSERT INTO sync_records (
			id, upload_id, device_id, device_name, filename, media_type,
			original_sha256, status, destination, degraded_static,
			error_message, commit_request_json, created_at, updated_at
		) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
	`,
		rec.ID, rec.UploadID, rec.DeviceID, rec.DeviceName, rec.Filename, string(rec.MediaType),
		rec.OriginalSHA256, string(rec.Status), string(rec.Destination), boolToInt(rec.DegradedStatic),
		rec.ErrorMessage, rec.CommitRequestJSON, formatTime(rec.CreatedAt), formatTime(rec.UpdatedAt),
	)
	if err != nil {
		t.Fatalf("insert raw sync_record %q: %v", rec.ID, err)
	}
}

func TestRecordFailedInPlaceDedupAndBoundaries(t *testing.T) {
	s, _ := openTestStore(t)
	ctx := context.Background()

	t0 := time.Date(2026, 12, 29, 10, 0, 0, 0, time.UTC)
	s.now = func() time.Time { return t0 }

	hashA := makeHash("dedup-a")
	reqA1 := protocol.CommitRequest{
		MediaType:      protocol.MediaTypePhoto,
		Filename:       "IMG_001.jpg",
		OriginalSHA256: hashA,
		PayloadSHA256:  hashA,
		TakenAt:        "2026-12-29T09:00:00Z",
		DeviceName:     "Phone X",
	}
	first, stale, err := s.RecordFailed(ctx, "up-1", "dev-1", reqA1, protocol.DestinationApplePhotos, "err 1")
	if err != nil {
		t.Fatalf("RecordFailed 1: %v", err)
	}
	if len(stale) != 0 {
		t.Fatalf("expected no stale upload IDs on first insert, got %v", stale)
	}

	// Same original_sha256 fails again with a new upload_id -> merges in place.
	s.now = func() time.Time { return t0.Add(time.Minute) }
	second, stale, err := s.RecordFailed(ctx, "up-2", "dev-1", reqA1, protocol.DestinationLocalFolder, "err 2")
	if err != nil {
		t.Fatalf("RecordFailed 2: %v", err)
	}
	if second.ID != first.ID || second.UploadID != "up-2" || second.ErrorMessage != "err 2" || second.Destination != protocol.DestinationLocalFolder {
		t.Fatalf("expected in-place update on %s, got %+v", first.ID, second)
	}
	assertStringSliceEqual(t, "stale after same hash retry", stale, []string{"up-1"})

	// Same upload_id retrying again must not report the active upload_id as stale.
	s.now = func() time.Time { return t0.Add(2 * time.Minute) }
	third, stale, err := s.RecordFailed(ctx, "up-2", "dev-1", reqA1, protocol.DestinationApplePhotos, "err 3")
	if err != nil {
		t.Fatalf("RecordFailed 3: %v", err)
	}
	if third.ID != first.ID || third.ErrorMessage != "err 3" {
		t.Fatalf("unexpected third record: %+v", third)
	}
	if len(stale) != 0 {
		t.Fatalf("expected active upload_id excluded from stale list, got %v", stale)
	}

	// Same device + filename with a new original_sha256 (e.g. post-capture HDR rewrite) merges in place.
	hashA2 := makeHash("dedup-a-hdr")
	reqA2 := reqA1
	reqA2.OriginalSHA256 = hashA2
	reqA2.PayloadSHA256 = hashA2
	s.now = func() time.Time { return t0.Add(3 * time.Minute) }
	fourth, stale, err := s.RecordFailed(ctx, "up-3", "dev-1", reqA2, protocol.DestinationApplePhotos, "err hdr")
	if err != nil {
		t.Fatalf("RecordFailed hdr rewrite: %v", err)
	}
	if fourth.ID != first.ID || fourth.OriginalSHA256 != hashA2 || fourth.UploadID != "up-3" {
		t.Fatalf("expected merge on same (device_id, filename), got %+v", fourth)
	}
	assertStringSliceEqual(t, "stale after hdr rewrite", stale, []string{"up-2"})

	// Different device with same filename and different hash must NOT merge.
	hashB := makeHash("dedup-b")
	reqB := reqA1
	reqB.OriginalSHA256 = hashB
	reqB.PayloadSHA256 = hashB
	otherDev, stale, err := s.RecordFailed(ctx, "up-b1", "dev-2", reqB, protocol.DestinationApplePhotos, "err dev-2")
	if err != nil {
		t.Fatalf("RecordFailed dev-2: %v", err)
	}
	if otherDev.ID == first.ID || len(stale) != 0 {
		t.Fatalf("different device failed row must remain isolated: otherDev=%+v stale=%v", otherDev, stale)
	}

	// Pre-existing duplicates in DB collapse to 1 latest row and return all stale upload IDs.
	insertRawSyncRecord(t, s, SyncRecord{
		ID:                "dup-old-1",
		UploadID:          "up-dup-old-1",
		DeviceID:          "dev-1",
		DeviceName:        "Phone X",
		Filename:          "IMG_001.jpg",
		MediaType:         protocol.MediaTypePhoto,
		OriginalSHA256:    hashA2,
		Status:            RecordStatusFailed,
		Destination:       protocol.DestinationApplePhotos,
		ErrorMessage:      "dup old",
		CommitRequestJSON: "{}",
		CreatedAt:         t0.Add(-time.Minute),
		UpdatedAt:         t0.Add(-time.Minute),
	})
	s.now = func() time.Time { return t0.Add(4 * time.Minute) }
	fifth, stale, err := s.RecordFailed(ctx, "up-4", "dev-1", reqA2, protocol.DestinationApplePhotos, "err 5")
	if err != nil {
		t.Fatalf("RecordFailed collapse dup: %v", err)
	}
	if fifth.ID != first.ID {
		t.Fatalf("expected newest row %s kept, got %s", first.ID, fifth.ID)
	}
	assertStringSliceEqual(t, "stale after collapsing duplicates", stale, []string{"up-3", "up-dup-old-1"})

	// Empty original_sha256 and empty filename must never wildcard-match.
	emptyReq := protocol.CommitRequest{
		MediaType:  protocol.MediaTypePhoto,
		Filename:   "",
		TakenAt:    "2026-12-29T09:00:00Z",
		DeviceName: "Phone X",
	}
	e1, stale, err := s.RecordFailed(ctx, "up-empty-1", "dev-empty", emptyReq, protocol.DestinationLocalFolder, "e1")
	if err != nil || len(stale) != 0 {
		t.Fatalf("empty record 1: err=%v stale=%v", err, stale)
	}
	e2, stale, err := s.RecordFailed(ctx, "up-empty-2", "dev-empty", emptyReq, protocol.DestinationLocalFolder, "e2")
	if err != nil || len(stale) != 0 || e2.ID == e1.ID {
		t.Fatalf("empty values must not wildcard: e1=%s e2=%s stale=%v err=%v", e1.ID, e2.ID, stale, err)
	}

	failed, err := s.FailedRecords(ctx)
	if err != nil {
		t.Fatalf("FailedRecords: %v", err)
	}
	if len(failed) != 4 {
		t.Fatalf("expected 4 failed rows (dev-1 IMG_001, dev-2 IMG_001, 2 empty), got %d", len(failed))
	}
}

func TestRecordImportedAndRetryCloseOutFailedRows(t *testing.T) {
	s, _ := openTestStore(t)
	ctx := context.Background()

	t0 := time.Date(2026, 12, 29, 11, 0, 0, 0, time.UTC)
	s.now = func() time.Time { return t0 }

	// Seed an existing imported row to verify it is never deleted by closeout.
	keepImpHash := makeHash("keep-imported")
	keepImpReq := protocol.CommitRequest{
		MediaType:      protocol.MediaTypePhoto,
		Filename:       "IMG_KEEP.jpg",
		OriginalSHA256: keepImpHash,
		PayloadSHA256:  keepImpHash,
		TakenAt:        "2026-12-29T09:00:00Z",
		DeviceName:     "Phone X",
	}
	keepImp, _, err := s.RecordImported(ctx, "dev-1", "up-keep-imp", keepImpReq, protocol.DestinationLocalFolder, false, "")
	if err != nil {
		t.Fatalf("seed imported: %v", err)
	}

	// Case 1: RecordImported closes out failed row matching same original_sha256.
	h1 := makeHash("closeout-same-hash")
	f1Req := protocol.CommitRequest{
		MediaType:      protocol.MediaTypePhoto,
		Filename:       "IMG_001.jpg",
		OriginalSHA256: h1,
		PayloadSHA256:  h1,
		TakenAt:        "2026-12-29T09:01:00Z",
		DeviceName:     "Phone X",
	}
	if _, _, err := s.RecordFailed(ctx, "up-f1-old", "dev-1", f1Req, protocol.DestinationApplePhotos, "old err"); err != nil {
		t.Fatalf("RecordFailed f1: %v", err)
	}
	// Another device with same filename & different hash stays untouched.
	hOther := makeHash("closeout-other-dev")
	otherReq := f1Req
	otherReq.OriginalSHA256 = hOther
	otherReq.PayloadSHA256 = hOther
	otherFail, _, err := s.RecordFailed(ctx, "up-other-dev", "dev-2", otherReq, protocol.DestinationApplePhotos, "other err")
	if err != nil {
		t.Fatalf("RecordFailed other dev: %v", err)
	}
	// Also seed an extra failed row with the same hash via raw SQL.
	insertRawSyncRecord(t, s, SyncRecord{
		ID:                "f1-extra",
		UploadID:          "up-f1-extra",
		DeviceID:          "dev-1",
		DeviceName:        "Phone X",
		Filename:          "IMG_001_RENAMED.jpg",
		MediaType:         protocol.MediaTypePhoto,
		OriginalSHA256:    h1,
		Status:            RecordStatusFailed,
		Destination:       protocol.DestinationApplePhotos,
		ErrorMessage:      "extra",
		CommitRequestJSON: "{}",
		CreatedAt:         t0,
		UpdatedAt:         t0,
	})
	// Import with same hash but new filename.
	imp1Req := f1Req
	imp1Req.Filename = "IMG_001_FINAL.jpg"
	_, stale1, err := s.RecordImported(ctx, "dev-1", "up-f1-ok", imp1Req, protocol.DestinationApplePhotos, true, "  degraded reason  ")
	if err != nil {
		t.Fatalf("RecordImported case 1: %v", err)
	}
	if len(stale1) != 2 {
		t.Fatalf("expected 2 stale upload IDs from case 1, got %v", stale1)
	}

	// Case 2: RecordImported closes out failed row matching same (device_id, filename) with new hash.
	h2Old := makeHash("closeout-hdr-old")
	h2New := makeHash("closeout-hdr-new")
	f2Req := protocol.CommitRequest{
		MediaType:      protocol.MediaTypePhoto,
		Filename:       "IMG_002.jpg",
		OriginalSHA256: h2Old,
		PayloadSHA256:  h2Old,
		TakenAt:        "2026-12-29T09:02:00Z",
		DeviceName:     "Phone X",
	}
	if _, _, err := s.RecordFailed(ctx, "up-f2-old", "dev-1", f2Req, protocol.DestinationApplePhotos, "old err"); err != nil {
		t.Fatalf("RecordFailed f2: %v", err)
	}
	imp2Req := f2Req
	imp2Req.OriginalSHA256 = h2New
	imp2Req.PayloadSHA256 = h2New
	_, stale2, err := s.RecordImported(ctx, "dev-1", "up-f2-ok", imp2Req, protocol.DestinationApplePhotos, false, "must clear")
	if err != nil {
		t.Fatalf("RecordImported case 2: %v", err)
	}
	assertStringSliceEqual(t, "stale2", stale2, []string{"up-f2-old"})

	// Case 3: RecordImported matching an existing imported row's filename does not delete the imported row.
	keepImpReq2 := keepImpReq
	keepImpReq2.OriginalSHA256 = makeHash("keep-imported-v2")
	keepImpReq2.PayloadSHA256 = keepImpReq2.OriginalSHA256
	if _, _, err := s.RecordImported(ctx, "dev-1", "up-keep-v2", keepImpReq2, protocol.DestinationLocalFolder, false, ""); err != nil {
		t.Fatalf("RecordImported keep v2: %v", err)
	}
	if _, err := s.GetRecord(ctx, keepImp.ID); err != nil {
		t.Fatalf("existing imported row must never be deleted: %v", err)
	}

	// Case 4: MarkRetrySucceeded deletes other residual failed rows for the same file.
	h3 := makeHash("retry-closeout")
	f3Req := protocol.CommitRequest{
		MediaType:      protocol.MediaTypePhoto,
		Filename:       "IMG_003.jpg",
		OriginalSHA256: h3,
		PayloadSHA256:  h3,
		TakenAt:        "2026-12-29T09:03:00Z",
		DeviceName:     "Phone X",
	}
	f3Main, _, err := s.RecordFailed(ctx, "up-f3-main", "dev-1", f3Req, protocol.DestinationApplePhotos, "old err")
	if err != nil {
		t.Fatalf("RecordFailed f3 main: %v", err)
	}
	insertRawSyncRecord(t, s, SyncRecord{
		ID:                "f3-residual",
		UploadID:          "up-f3-res",
		DeviceID:          "dev-1",
		DeviceName:        "Phone X",
		Filename:          "IMG_003.jpg",
		MediaType:         protocol.MediaTypePhoto,
		OriginalSHA256:    makeHash("retry-closeout-old-hash"),
		Status:            RecordStatusFailed,
		Destination:       protocol.DestinationApplePhotos,
		ErrorMessage:      "residual",
		CommitRequestJSON: "{}",
		CreatedAt:         t0.Add(-time.Minute),
		UpdatedAt:         t0.Add(-time.Minute),
	})
	retried, err := s.MarkRetrySucceeded(ctx, f3Main.ID, "dev-1", f3Req, protocol.DestinationApplePhotos, true, "  [parse] degraded  ")
	if err != nil {
		t.Fatalf("MarkRetrySucceeded: %v", err)
	}
	if retried.Status != RecordStatusImported || !retried.DegradedStatic || retried.ErrorMessage != "[parse] degraded" {
		t.Fatalf("unexpected retried record: %+v", retried)
	}
	if _, err := s.GetRecord(ctx, "f3-residual"); !errors.Is(err, ErrNotFound) {
		t.Fatalf("expected residual failed row deleted on MarkRetrySucceeded, got %v", err)
	}

	failed, err := s.FailedRecords(ctx)
	if err != nil {
		t.Fatalf("FailedRecords final: %v", err)
	}
	if len(failed) != 1 || failed[0].ID != otherFail.ID {
		t.Fatalf("expected only dev-2 failed row remaining, got %+v", failed)
	}
}

func TestDeleteFailedRecordAndMatchingPreserveLedgerAndImported(t *testing.T) {
	s, _ := openTestStore(t)
	ctx := context.Background()

	t0 := time.Date(2026, 12, 29, 12, 0, 0, 0, time.UTC)
	s.now = func() time.Time { return t0 }

	impHash := makeHash("del-guard-imp")
	impReq := protocol.CommitRequest{
		MediaType:      protocol.MediaTypePhoto,
		Filename:       "IMG_IMP.jpg",
		OriginalSHA256: impHash,
		PayloadSHA256:  impHash,
		TakenAt:        "2026-12-29T10:00:00Z",
		DeviceName:     "Phone X",
	}
	impRec, _, err := s.RecordImported(ctx, "dev-1", "up-imp", impReq, protocol.DestinationLocalFolder, false, "")
	if err != nil {
		t.Fatalf("RecordImported: %v", err)
	}

	// DeleteFailedRecord rejects imported and missing records.
	if _, err := s.DeleteFailedRecord(ctx, impRec.ID); !errors.Is(err, ErrNotFound) {
		t.Fatalf("DeleteFailedRecord on imported err=%v, want ErrNotFound", err)
	}
	if _, err := s.DeleteFailedRecord(ctx, "missing-id"); !errors.Is(err, ErrNotFound) {
		t.Fatalf("DeleteFailedRecord on missing err=%v, want ErrNotFound", err)
	}

	// DeleteFailedRecord removes the failed record and same-file residual failed rows without touching ledger.
	failHash := makeHash("del-fail-1")
	failReq := protocol.CommitRequest{
		MediaType:      protocol.MediaTypePhoto,
		Filename:       "IMG_FAIL.jpg",
		OriginalSHA256: failHash,
		PayloadSHA256:  failHash,
		TakenAt:        "2026-12-29T10:01:00Z",
		DeviceName:     "Phone X",
	}
	fRec, _, err := s.RecordFailed(ctx, "up-f-main", "dev-1", failReq, protocol.DestinationApplePhotos, "err")
	if err != nil {
		t.Fatalf("RecordFailed: %v", err)
	}
	insertRawSyncRecord(t, s, SyncRecord{
		ID:                "f-res",
		UploadID:          "up-f-res",
		DeviceID:          "dev-1",
		DeviceName:        "Phone X",
		Filename:          "IMG_FAIL.jpg",
		MediaType:         protocol.MediaTypePhoto,
		OriginalSHA256:    makeHash("del-fail-old"),
		Status:            RecordStatusFailed,
		Destination:       protocol.DestinationApplePhotos,
		ErrorMessage:      "old",
		CommitRequestJSON: "{}",
		CreatedAt:         t0.Add(-time.Minute),
		UpdatedAt:         t0.Add(-time.Minute),
	})
	deleted, err := s.DeleteFailedRecord(ctx, fRec.ID)
	if err != nil {
		t.Fatalf("DeleteFailedRecord: %v", err)
	}
	if deleted.ID != fRec.ID || deleted.UploadID != "up-f-main" {
		t.Fatalf("unexpected deleted record: %+v", deleted)
	}
	if _, err := s.GetRecord(ctx, fRec.ID); !errors.Is(err, ErrNotFound) {
		t.Fatalf("expected deleted record gone, got %v", err)
	}
	if _, err := s.GetRecord(ctx, "f-res"); !errors.Is(err, ErrNotFound) {
		t.Fatalf("expected residual failed record gone, got %v", err)
	}

	// DeleteFailedMatching removes matching failed rows, deduplicates upload IDs, ignores empty args, keeps ledger & imported.
	insertRawSyncRecord(t, s, SyncRecord{
		ID:                "dm-1",
		UploadID:          "up-dm-1",
		DeviceID:          "dev-1",
		DeviceName:        "Phone X",
		Filename:          "IMG_IMP.jpg",
		MediaType:         protocol.MediaTypePhoto,
		OriginalSHA256:    impHash,
		Status:            RecordStatusFailed,
		Destination:       protocol.DestinationApplePhotos,
		ErrorMessage:      "stale",
		CommitRequestJSON: "{}",
		CreatedAt:         t0.Add(-time.Minute),
		UpdatedAt:         t0.Add(-time.Minute),
	})
	insertRawSyncRecord(t, s, SyncRecord{
		ID:                "dm-2",
		UploadID:          "up-dm-1",
		DeviceID:          "dev-1",
		DeviceName:        "Phone X",
		Filename:          "IMG_IMP_ALT.jpg",
		MediaType:         protocol.MediaTypePhoto,
		OriginalSHA256:    impHash,
		Status:            RecordStatusFailed,
		Destination:       protocol.DestinationApplePhotos,
		ErrorMessage:      "stale dup",
		CommitRequestJSON: "{}",
		CreatedAt:         t0.Add(-2 * time.Minute),
		UpdatedAt:         t0.Add(-2 * time.Minute),
	})
	insertRawSyncRecord(t, s, SyncRecord{
		ID:                "dm-3",
		UploadID:          "up-dm-3",
		DeviceID:          "dev-1",
		DeviceName:        "Phone X",
		Filename:          "IMG_IMP.jpg",
		MediaType:         protocol.MediaTypePhoto,
		OriginalSHA256:    makeHash("dm-hdr"),
		Status:            RecordStatusFailed,
		Destination:       protocol.DestinationApplePhotos,
		ErrorMessage:      "stale hdr",
		CommitRequestJSON: "{}",
		CreatedAt:         t0.Add(-3 * time.Minute),
		UpdatedAt:         t0.Add(-3 * time.Minute),
	})
	// Empty filter must delete nothing.
	none, err := s.DeleteFailedMatching(ctx, "dev-1", "", "")
	if err != nil || len(none) != 0 {
		t.Fatalf("DeleteFailedMatching empty got (%v, %v), want empty", none, err)
	}
	deletedIDs, err := s.DeleteFailedMatching(ctx, "dev-1", impHash, "IMG_IMP.jpg")
	if err != nil {
		t.Fatalf("DeleteFailedMatching: %v", err)
	}
	if len(deletedIDs) != 2 {
		t.Fatalf("expected 2 deduplicated upload IDs, got %v", deletedIDs)
	}
	if _, err := s.GetRecord(ctx, impRec.ID); err != nil {
		t.Fatalf("imported row must remain intact: %v", err)
	}
	ok, err := s.HasFingerprint(ctx, impHash)
	if err != nil || !ok {
		t.Fatalf("ledger must remain intact: (%v, %v)", ok, err)
	}
}

func TestOpenIdempotentSelfHealing(t *testing.T) {
	s, dbPath := openTestStore(t)
	ctx := context.Background()

	tBase := time.Date(2026, 12, 29, 10, 0, 0, 0, time.UTC)

	ledgerHash := makeHash("heal-ledger")
	if _, _, err := s.RecordBaseline(ctx, "dev-1", []protocol.BaselineItem{{
		OriginalSHA256: ledgerHash,
		MediaType:      protocol.MediaTypePhoto,
		TakenAt:        "2026-12-29T08:00:00Z",
		Filename:       "IMG_LEDGER.jpg",
	}}); err != nil {
		t.Fatalf("seed baseline: %v", err)
	}

	impHash := makeHash("heal-imported")
	impReq := protocol.CommitRequest{
		MediaType:      protocol.MediaTypePhoto,
		Filename:       "IMG_SHARED.jpg",
		OriginalSHA256: impHash,
		PayloadSHA256:  impHash,
		TakenAt:        "2026-12-29T09:00:00Z",
		DeviceName:     "Phone X",
	}
	insertRawSyncRecord(t, s, SyncRecord{
		ID:                "imp-existing",
		UploadID:          "up-imp",
		DeviceID:          "dev-1",
		DeviceName:        "Phone X",
		Filename:          "IMG_SHARED.jpg",
		MediaType:         protocol.MediaTypePhoto,
		OriginalSHA256:    impHash,
		Status:            RecordStatusImported,
		Destination:       protocol.DestinationApplePhotos,
		CommitRequestJSON: "{}",
		CreatedAt:         tBase,
		UpdatedAt:         tBase,
	})

	// 1. Failed row already in ledger -> must be removed.
	insertRawSyncRecord(t, s, SyncRecord{
		ID:                "fail-in-ledger",
		UploadID:          "up-1",
		DeviceID:          "dev-1",
		DeviceName:        "Phone X",
		Filename:          "IMG_LEDGER.jpg",
		MediaType:         protocol.MediaTypePhoto,
		OriginalSHA256:    ledgerHash,
		Status:            RecordStatusFailed,
		Destination:       protocol.DestinationApplePhotos,
		ErrorMessage:      "stale ledger",
		CommitRequestJSON: "{}",
		CreatedAt:         tBase.Add(time.Hour),
		UpdatedAt:         tBase.Add(time.Hour),
	})
	// 2. Failed row matching imported original_sha256 even with newer updated_at -> must be removed.
	insertRawSyncRecord(t, s, SyncRecord{
		ID:                "fail-same-imp-hash",
		UploadID:          "up-2",
		DeviceID:          "dev-1",
		DeviceName:        "Phone X",
		Filename:          "IMG_SHARED_RENAMED.jpg",
		MediaType:         protocol.MediaTypePhoto,
		OriginalSHA256:    impHash,
		Status:            RecordStatusFailed,
		Destination:       protocol.DestinationApplePhotos,
		ErrorMessage:      "stale same hash",
		CommitRequestJSON: "{}",
		CreatedAt:         tBase.Add(2 * time.Hour),
		UpdatedAt:         tBase.Add(2 * time.Hour),
	})
	// 3. Failed row matching imported (device_id, filename) with updated_at <= imported.updated_at -> must be removed.
	insertRawSyncRecord(t, s, SyncRecord{
		ID:                "fail-old-same-name",
		UploadID:          "up-3",
		DeviceID:          "dev-1",
		DeviceName:        "Phone X",
		Filename:          "IMG_SHARED.jpg",
		MediaType:         protocol.MediaTypePhoto,
		OriginalSHA256:    makeHash("heal-old-name"),
		Status:            RecordStatusFailed,
		Destination:       protocol.DestinationApplePhotos,
		ErrorMessage:      "older than import",
		CommitRequestJSON: "{}",
		CreatedAt:         tBase,
		UpdatedAt:         tBase,
	})
	// 4. Failed row matching imported (device_id, filename) with DIFFERENT hash and updated_at > imported.updated_at -> MUST BE KEPT.
	insertRawSyncRecord(t, s, SyncRecord{
		ID:                "fail-newer-same-name",
		UploadID:          "up-4",
		DeviceID:          "dev-1",
		DeviceName:        "Phone X",
		Filename:          "IMG_SHARED.jpg",
		MediaType:         protocol.MediaTypePhoto,
		OriginalSHA256:    makeHash("heal-new-file-same-name"),
		Status:            RecordStatusFailed,
		Destination:       protocol.DestinationApplePhotos,
		ErrorMessage:      "newer valid failure",
		CommitRequestJSON: "{}",
		CreatedAt:         tBase.Add(time.Minute),
		UpdatedAt:         tBase.Add(time.Minute),
	})
	// 5. Duplicate failed rows by original_sha256 -> keep newest only.
	dupHash := makeHash("heal-dup-hash")
	insertRawSyncRecord(t, s, SyncRecord{
		ID:                "dup-hash-old",
		UploadID:          "up-5",
		DeviceID:          "dev-1",
		DeviceName:        "Phone X",
		Filename:          "A.jpg",
		MediaType:         protocol.MediaTypePhoto,
		OriginalSHA256:    dupHash,
		Status:            RecordStatusFailed,
		Destination:       protocol.DestinationApplePhotos,
		ErrorMessage:      "old",
		CommitRequestJSON: "{}",
		CreatedAt:         tBase,
		UpdatedAt:         tBase,
	})
	insertRawSyncRecord(t, s, SyncRecord{
		ID:                "dup-hash-new",
		UploadID:          "up-6",
		DeviceID:          "dev-1",
		DeviceName:        "Phone X",
		Filename:          "A_NEW.jpg",
		MediaType:         protocol.MediaTypePhoto,
		OriginalSHA256:    dupHash,
		Status:            RecordStatusFailed,
		Destination:       protocol.DestinationApplePhotos,
		ErrorMessage:      "new",
		CommitRequestJSON: "{}",
		CreatedAt:         tBase.Add(5 * time.Minute),
		UpdatedAt:         tBase.Add(5 * time.Minute),
	})
	// 6. Duplicate failed rows by (device_id, filename) -> keep newest only.
	insertRawSyncRecord(t, s, SyncRecord{
		ID:                "dup-name-old",
		UploadID:          "up-7",
		DeviceID:          "dev-1",
		DeviceName:        "Phone X",
		Filename:          "DUP_NAME.jpg",
		MediaType:         protocol.MediaTypePhoto,
		OriginalSHA256:    makeHash("dup-name-old"),
		Status:            RecordStatusFailed,
		Destination:       protocol.DestinationApplePhotos,
		ErrorMessage:      "old name",
		CommitRequestJSON: "{}",
		CreatedAt:         tBase,
		UpdatedAt:         tBase,
	})
	insertRawSyncRecord(t, s, SyncRecord{
		ID:                "dup-name-new",
		UploadID:          "up-8",
		DeviceID:          "dev-1",
		DeviceName:        "Phone X",
		Filename:          "DUP_NAME.jpg",
		MediaType:         protocol.MediaTypePhoto,
		OriginalSHA256:    makeHash("dup-name-new"),
		Status:            RecordStatusFailed,
		Destination:       protocol.DestinationApplePhotos,
		ErrorMessage:      "new name",
		CommitRequestJSON: "{}",
		CreatedAt:         tBase.Add(5 * time.Minute),
		UpdatedAt:         tBase.Add(5 * time.Minute),
	})
	// 7. Same filename on another device -> must be kept.
	insertRawSyncRecord(t, s, SyncRecord{
		ID:                "other-dev-same-name",
		UploadID:          "up-9",
		DeviceID:          "dev-2",
		DeviceName:        "Phone Y",
		Filename:          "DUP_NAME.jpg",
		MediaType:         protocol.MediaTypePhoto,
		OriginalSHA256:    makeHash("other-dev-dup-name"),
		Status:            RecordStatusFailed,
		Destination:       protocol.DestinationApplePhotos,
		ErrorMessage:      "dev-2 failure",
		CommitRequestJSON: "{}",
		CreatedAt:         tBase,
		UpdatedAt:         tBase,
	})
	_ = impReq

	if err := s.Close(); err != nil {
		t.Fatalf("close dirty store: %v", err)
	}

	checkHealed := func(label string, st *Store) {
		t.Helper()
		failed, err := st.FailedRecords(ctx)
		if err != nil {
			t.Fatalf("%s FailedRecords: %v", label, err)
		}
		gotIDs := make(map[string]bool, len(failed))
		for _, r := range failed {
			gotIDs[r.ID] = true
		}
		wantIDs := []string{"fail-newer-same-name", "dup-hash-new", "dup-name-new", "other-dev-same-name"}
		if len(gotIDs) != len(wantIDs) {
			t.Fatalf("%s failed IDs=%v, want %v", label, gotIDs, wantIDs)
		}
		for _, id := range wantIDs {
			if !gotIDs[id] {
				t.Fatalf("%s missing expected kept failed ID %q (got=%v)", label, id, gotIDs)
			}
		}
		if _, err := st.GetRecord(ctx, "imp-existing"); err != nil {
			t.Fatalf("%s imported row missing: %v", label, err)
		}
		if ok, err := st.HasFingerprint(ctx, ledgerHash); err != nil || !ok {
			t.Fatalf("%s ledger entry missing: (%v, %v)", label, ok, err)
		}
	}

	s2, err := Open(dbPath)
	if err != nil {
		t.Fatalf("reopen 1 failed: %v", err)
	}
	checkHealed("first reopen", s2)
	if err := s2.Close(); err != nil {
		t.Fatalf("close 2: %v", err)
	}

	s3, err := Open(dbPath)
	if err != nil {
		t.Fatalf("reopen 2 failed: %v", err)
	}
	defer func() { _ = s3.Close() }()
	checkHealed("second reopen (idempotent)", s3)
}
