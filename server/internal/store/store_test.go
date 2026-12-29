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
	if _, err := s.RecordImported(ctx, "dev-1", "up-prev", prevReq, protocol.DestinationLocalFolder, false, ""); err != nil {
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
	failedRec, err := s.RecordFailed(ctx, "up-retry", "dev-1", failReq, protocol.DestinationLocalFolder, "disk full")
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
	if _, err := s.RecordImported(ctx, "dev-1", "up-mid", midnightReq, protocol.DestinationLocalFolder, false, ""); err != nil {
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
	impDeg, err := s.RecordImported(ctx, "dev-1", "up-deg-imp", degReq, protocol.DestinationApplePhotos, true, "  [motion_photo_parse] missing video tail  ")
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
	impClean, err := s.RecordImported(ctx, "dev-1", "up-clean-imp", cleanReq, protocol.DestinationApplePhotos, false, "  must be cleared  ")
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
	failedDeg, err := s.RecordFailed(ctx, "up-retry-deg", "dev-1", retryDegReq, protocol.DestinationApplePhotos, "old failure")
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
	failedClean, err := s.RecordFailed(ctx, "up-retry-clean", "dev-1", retryCleanReq, protocol.DestinationApplePhotos, "old failure")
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
	failedBlank, err := s.RecordFailed(ctx, "up-retry-blank", "dev-1", retryBlankReq, protocol.DestinationApplePhotos, "old failure")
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
				if _, err := s.RecordImported(ctx, devID, fmt.Sprintf("up-%d-%d", workerID, i), req, protocol.DestinationLocalFolder, false, ""); err != nil {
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
