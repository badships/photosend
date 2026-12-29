package staging

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/badships/photosend/server/internal/protocol"
)

type fakeClock struct {
	mu  sync.Mutex
	now time.Time
}

func newFakeClock(t time.Time) *fakeClock {
	return &fakeClock{now: t.UTC()}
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

func sha256Hex(data []byte) string {
	sum := sha256.Sum256(data)
	return hex.EncodeToString(sum[:])
}

func TestWriteChunkResumeAndRecovery(t *testing.T) {
	dir := t.TempDir()
	clock := newFakeClock(time.Date(2026, 1, 2, 15, 4, 5, 0, time.UTC))

	mgr, err := NewManager(Options{Dir: dir, QuotaBytes: 1024, Now: clock.Now})
	if err != nil {
		t.Fatalf("NewManager: %v", err)
	}

	uploadID := "upload-resume-01"
	part1 := []byte("hello, ")
	part2 := []byte("photosend!")
	comp := []byte("companion-video-bytes")

	// Missing session status.
	if _, err := mgr.Status(uploadID); !errors.Is(err, ErrNotFound) {
		t.Fatalf("expected ErrNotFound, got %v", err)
	}

	// Non-zero offset on missing session returns OffsetMismatchError(0).
	if _, err := mgr.WriteChunk(uploadID, protocol.UploadPartPrimary, 5, bytes.NewReader(part1)); err == nil {
		t.Fatal("expected OffsetMismatchError for non-zero offset on new session")
	} else {
		var mismatch *OffsetMismatchError
		if !errors.As(err, &mismatch) || mismatch.ReceivedBytes != 0 {
			t.Fatalf("expected OffsetMismatchError{0}, got %v", err)
		}
	}

	// First primary chunk creates session with UUID .part file.
	got, err := mgr.WriteChunk(uploadID, protocol.UploadPartPrimary, 0, bytes.NewReader(part1))
	if err != nil {
		t.Fatalf("WriteChunk primary part1: %v", err)
	}
	if got != int64(len(part1)) {
		t.Fatalf("got offset %d, want %d", got, len(part1))
	}

	// Write companion chunk at offset 0.
	got, err = mgr.WriteChunk(uploadID, protocol.UploadPartCompanion, 0, bytes.NewReader(comp))
	if err != nil {
		t.Fatalf("WriteChunk companion: %v", err)
	}
	if got != int64(len(comp)) {
		t.Fatalf("got companion offset %d, want %d", got, len(comp))
	}

	// Reopen Manager to verify manifest recovery and quota accounting.
	mgr2, err := NewManager(Options{Dir: dir, QuotaBytes: 1024, Now: clock.Now})
	if err != nil {
		t.Fatalf("reopen NewManager: %v", err)
	}

	status, err := mgr2.Status(uploadID)
	if err != nil {
		t.Fatalf("Status after reopen: %v", err)
	}
	if status.PrimaryReceivedBytes != int64(len(part1)) || status.CompanionReceivedBytes != int64(len(comp)) {
		t.Fatalf("unexpected recovered status: %+v", status)
	}
	if !strings.HasSuffix(status.PrimaryPath, ".part") || !strings.HasSuffix(status.CompanionPath, ".part") {
		t.Fatalf("expected .part UUID paths, got %+v", status)
	}
	if strings.Contains(filepath.Base(status.PrimaryPath), uploadID) || strings.Contains(filepath.Base(status.CompanionPath), uploadID) {
		t.Fatalf("part filename should be random UUID, got %+v", status)
	}
	if status.PrimaryPath == status.CompanionPath {
		t.Fatal("primary and companion must use distinct UUID files")
	}

	// Resume primary part2.
	got, err = mgr2.WriteChunk(uploadID, protocol.UploadPartPrimary, int64(len(part1)), bytes.NewReader(part2))
	if err != nil {
		t.Fatalf("WriteChunk primary part2: %v", err)
	}
	fullPrimary := append(append([]byte(nil), part1...), part2...)
	if got != int64(len(fullPrimary)) {
		t.Fatalf("got offset %d, want %d", got, len(fullPrimary))
	}

	// Verify SHA-256 passes for exact digest and fails for wrong digest.
	if err := mgr2.VerifySHA256(status.PrimaryPath, sha256Hex(fullPrimary)); err != nil {
		t.Fatalf("VerifySHA256 primary failed: %v", err)
	}
	if err := mgr2.VerifySHA256(status.CompanionPath, sha256Hex(comp)); err != nil {
		t.Fatalf("VerifySHA256 companion failed: %v", err)
	}
	wrongHex := sha256Hex([]byte("tampered"))
	if err := mgr2.VerifySHA256(status.PrimaryPath, wrongHex); err == nil {
		t.Fatal("expected checksum mismatch error")
	}
	if err := mgr2.VerifySHA256(status.PrimaryPath, "not-a-valid-hex"); err == nil {
		t.Fatal("expected error for invalid expectedHex")
	}

	// Delete removes manifest and .part files and releases quota.
	if err := mgr2.Delete(uploadID); err != nil {
		t.Fatalf("Delete: %v", err)
	}
	if _, err := mgr2.Status(uploadID); !errors.Is(err, ErrNotFound) {
		t.Fatalf("expected ErrNotFound after Delete, got %v", err)
	}
	if mgr2.sessionUsedBytes != 0 {
		t.Fatalf("expected sessionUsedBytes 0 after Delete, got %d", mgr2.sessionUsedBytes)
	}
	if _, err := os.Stat(status.PrimaryPath); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("primary file still exists after Delete: %v", err)
	}
	if _, err := os.Stat(status.CompanionPath); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("companion file still exists after Delete: %v", err)
	}
	if _, err := os.Stat(filepath.Join(dir, uploadID+".json")); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("manifest still exists after Delete: %v", err)
	}
	// Idempotent delete.
	if err := mgr2.Delete(uploadID); err != nil {
		t.Fatalf("idempotent Delete: %v", err)
	}
}

func TestOffsetMismatchDoesNotCorruptData(t *testing.T) {
	dir := t.TempDir()
	mgr, err := NewManager(Options{Dir: dir, QuotaBytes: 1024})
	if err != nil {
		t.Fatalf("NewManager: %v", err)
	}

	uploadID := "upload-mismatch-01"
	initial := []byte("ABCDEFGH")
	if _, err := mgr.WriteChunk(uploadID, protocol.UploadPartPrimary, 0, bytes.NewReader(initial)); err != nil {
		t.Fatalf("initial WriteChunk: %v", err)
	}

	for _, badOffset := range []int64{0, 4, 9, 100} {
		_, err := mgr.WriteChunk(uploadID, protocol.UploadPartPrimary, badOffset, bytes.NewReader([]byte("XXXX")))
		var mismatch *OffsetMismatchError
		if !errors.As(err, &mismatch) {
			t.Fatalf("offset=%d: expected *OffsetMismatchError, got %v", badOffset, err)
		}
		if mismatch.ReceivedBytes != int64(len(initial)) {
			t.Fatalf("offset=%d: got ReceivedBytes=%d, want %d", badOffset, mismatch.ReceivedBytes, len(initial))
		}
	}

	if _, err := mgr.WriteChunk(uploadID, protocol.UploadPartPrimary, -1, bytes.NewReader([]byte("X"))); !errors.Is(err, ErrInvalidOffset) {
		t.Fatalf("expected ErrInvalidOffset, got %v", err)
	}

	status, err := mgr.Status(uploadID)
	if err != nil {
		t.Fatalf("Status: %v", err)
	}
	data, err := os.ReadFile(status.PrimaryPath)
	if err != nil {
		t.Fatalf("ReadFile: %v", err)
	}
	if !bytes.Equal(data, initial) {
		t.Fatalf("staged data corrupted: got %q, want %q", data, initial)
	}
}

type multiChunkReader struct {
	chunks [][]byte
	idx    int
}

func (r *multiChunkReader) Read(p []byte) (int, error) {
	if r.idx >= len(r.chunks) {
		return 0, io.EOF
	}
	n := copy(p, r.chunks[r.idx])
	r.idx++
	return n, nil
}

func TestQuotaExceededRollback(t *testing.T) {
	dir := t.TempDir()
	mgr, err := NewManager(Options{Dir: dir, QuotaBytes: 100})
	if err != nil {
		t.Fatalf("NewManager: %v", err)
	}

	// Brand new session exceeding quota leaves no manifest or .part file.
	overNew := &multiChunkReader{chunks: [][]byte{bytes.Repeat([]byte("a"), 60), bytes.Repeat([]byte("b"), 50)}}
	if _, err := mgr.WriteChunk("over-new", protocol.UploadPartPrimary, 0, overNew); !errors.Is(err, ErrQuotaExceeded) {
		t.Fatalf("expected ErrQuotaExceeded for new session, got %v", err)
	}
	if _, err := mgr.Status("over-new"); !errors.Is(err, ErrNotFound) {
		t.Fatalf("expected no session created after quota rollback, got %v", err)
	}
	entries, err := os.ReadDir(dir)
	if err != nil {
		t.Fatalf("ReadDir: %v", err)
	}
	if len(entries) != 0 {
		t.Fatalf("expected empty dir after new-session rollback, got %d entries", len(entries))
	}
	if mgr.sessionUsedBytes != 0 || mgr.reservedBytes != 0 {
		t.Fatalf("quota counters leaked: used=%d reserved=%d", mgr.sessionUsedBytes, mgr.reservedBytes)
	}

	// Existing session: write 60 bytes, then fail streaming 30 + 20 bytes (total 110 > 100).
	base := bytes.Repeat([]byte("z"), 60)
	if _, err := mgr.WriteChunk("partial-ok", protocol.UploadPartPrimary, 0, bytes.NewReader(base)); err != nil {
		t.Fatalf("WriteChunk base: %v", err)
	}
	overAppend := &multiChunkReader{chunks: [][]byte{bytes.Repeat([]byte("y"), 30), bytes.Repeat([]byte("x"), 20)}}
	if _, err := mgr.WriteChunk("partial-ok", protocol.UploadPartPrimary, 60, overAppend); !errors.Is(err, ErrQuotaExceeded) {
		t.Fatalf("expected ErrQuotaExceeded on append, got %v", err)
	}
	if mgr.sessionUsedBytes != 60 || mgr.reservedBytes != 0 {
		t.Fatalf("quota counters not restored: used=%d reserved=%d", mgr.sessionUsedBytes, mgr.reservedBytes)
	}

	status, err := mgr.Status("partial-ok")
	if err != nil {
		t.Fatalf("Status: %v", err)
	}
	if status.PrimaryReceivedBytes != 60 {
		t.Fatalf("got received bytes %d, want 60", status.PrimaryReceivedBytes)
	}
	gotBytes, err := os.ReadFile(status.PrimaryPath)
	if err != nil {
		t.Fatalf("ReadFile: %v", err)
	}
	if !bytes.Equal(gotBytes, base) {
		t.Fatalf("file not truncated back to original offset: len=%d", len(gotBytes))
	}

	// Exact quota boundary (40 more bytes -> 100/100) succeeds.
	tail := bytes.Repeat([]byte("w"), 40)
	got, err := mgr.WriteChunk("partial-ok", protocol.UploadPartPrimary, 60, bytes.NewReader(tail))
	if err != nil {
		t.Fatalf("exact boundary WriteChunk failed: %v", err)
	}
	if got != 100 {
		t.Fatalf("got offset %d, want 100", got)
	}

	// Companion failing quota leaves primary intact.
	if _, err := mgr.WriteChunk("partial-ok", protocol.UploadPartCompanion, 0, bytes.NewReader([]byte("1"))); !errors.Is(err, ErrQuotaExceeded) {
		t.Fatalf("expected ErrQuotaExceeded for companion, got %v", err)
	}
	status, err = mgr.Status("partial-ok")
	if err != nil {
		t.Fatalf("Status after companion rollback: %v", err)
	}
	if status.CompanionPath != "" || status.CompanionReceivedBytes != 0 || status.PrimaryReceivedBytes != 100 {
		t.Fatalf("unexpected status after companion rollback: %+v", status)
	}
}

func TestConcurrentWritesSameAndDifferentIDs(t *testing.T) {
	dir := t.TempDir()
	mgr, err := NewManager(Options{Dir: dir, QuotaBytes: 1 << 20})
	if err != nil {
		t.Fatalf("NewManager: %v", err)
	}

	// Different upload IDs in parallel.
	const numIDs = 12
	var wg sync.WaitGroup
	for i := 0; i < numIDs; i++ {
		wg.Add(1)
		go func(i int) {
			defer wg.Done()
			id := fmt.Sprintf("parallel-%02d", i)
			payload := bytes.Repeat([]byte{byte('a' + i)}, 4096)
			if _, err := mgr.WriteChunk(id, protocol.UploadPartPrimary, 0, bytes.NewReader(payload[:1024])); err != nil {
				t.Errorf("id=%s part1: %v", id, err)
				return
			}
			if _, err := mgr.WriteChunk(id, protocol.UploadPartPrimary, 1024, bytes.NewReader(payload[1024:])); err != nil {
				t.Errorf("id=%s part2: %v", id, err)
				return
			}
			st, err := mgr.Status(id)
			if err != nil {
				t.Errorf("id=%s status: %v", id, err)
				return
			}
			if err := mgr.VerifySHA256(st.PrimaryPath, sha256Hex(payload)); err != nil {
				t.Errorf("id=%s checksum: %v", id, err)
			}
		}(i)
	}
	wg.Wait()

	// Same upload ID: concurrent writes at offset 0 -> exactly one wins.
	const contenders = 8
	var wins atomic.Int32
	var mismatches atomic.Int32
	sameID := "contended-id"
	winnerData := []byte("0123456789")
	start := make(chan struct{})
	for i := 0; i < contenders; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			<-start
			_, err := mgr.WriteChunk(sameID, protocol.UploadPartPrimary, 0, bytes.NewReader(winnerData))
			if err == nil {
				wins.Add(1)
				return
			}
			var mismatch *OffsetMismatchError
			if errors.As(err, &mismatch) && mismatch.ReceivedBytes == int64(len(winnerData)) {
				mismatches.Add(1)
				return
			}
			t.Errorf("unexpected error on contended write: %v", err)
		}()
	}
	close(start)
	wg.Wait()

	if wins.Load() != 1 || mismatches.Load() != contenders-1 {
		t.Fatalf("expected 1 win and %d mismatches, got wins=%d mismatches=%d", contenders-1, wins.Load(), mismatches.Load())
	}

	mgr.mu.Lock()
	remainingLocks := len(mgr.locks)
	mgr.mu.Unlock()
	if remainingLocks != 0 {
		t.Fatalf("expected 0 leaked per-upload locks, got %d", remainingLocks)
	}
}

func TestCleanupOrphansAndLoopExit(t *testing.T) {
	dir := t.TempDir()
	base := time.Date(2026, 5, 1, 12, 0, 0, 0, time.UTC)
	clock := newFakeClock(base)

	mgr, err := NewManager(Options{Dir: dir, QuotaBytes: 1024, Now: clock.Now})
	if err != nil {
		t.Fatalf("NewManager: %v", err)
	}

	if _, err := mgr.WriteChunk("old-upload", protocol.UploadPartPrimary, 0, bytes.NewReader(bytes.Repeat([]byte("o"), 200))); err != nil {
		t.Fatalf("WriteChunk old: %v", err)
	}
	// Create an unreferenced orphan .part file with old mtime.
	orphanPath := filepath.Join(dir, "00000000-0000-0000-0000-000000000001.part")
	if err := os.WriteFile(orphanPath, bytes.Repeat([]byte("x"), 100), 0o600); err != nil {
		t.Fatalf("WriteFile orphan: %v", err)
	}
	oldMod := base.Add(-25 * time.Hour)
	if err := os.Chtimes(orphanPath, oldMod, oldMod); err != nil {
		t.Fatalf("Chtimes orphan: %v", err)
	}

	// Reopen so the orphan .part file is counted in quota.
	mgr, err = NewManager(Options{Dir: dir, QuotaBytes: 1024, Now: clock.Now})
	if err != nil {
		t.Fatalf("reopen NewManager: %v", err)
	}
	if mgr.orphanUsedBytes != 100 || mgr.sessionUsedBytes != 200 {
		t.Fatalf("unexpected recovered usage: orphan=%d session=%d", mgr.orphanUsedBytes, mgr.sessionUsedBytes)
	}

	// Advance 23h -> fresh upload added at +23h.
	clock.Advance(23 * time.Hour)
	if _, err := mgr.WriteChunk("fresh-upload", protocol.UploadPartPrimary, 0, bytes.NewReader(bytes.Repeat([]byte("f"), 50))); err != nil {
		t.Fatalf("WriteChunk fresh: %v", err)
	}

	// Advance to +24h+1s -> old-upload and orphan .part expire, fresh-upload remains.
	clock.Advance(time.Hour + time.Second)
	cleaned, err := mgr.CleanupOrphans(24 * time.Hour)
	if err != nil {
		t.Fatalf("CleanupOrphans: %v", err)
	}
	if cleaned != 2 {
		t.Fatalf("expected 2 cleaned items, got %d", cleaned)
	}
	if _, err := mgr.Status("old-upload"); !errors.Is(err, ErrNotFound) {
		t.Fatalf("expected old-upload cleaned, got %v", err)
	}
	if _, err := mgr.Status("fresh-upload"); err != nil {
		t.Fatalf("expected fresh-upload kept, got %v", err)
	}
	if _, err := os.Stat(orphanPath); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("expected orphan .part cleaned, got %v", err)
	}
	if mgr.orphanUsedBytes != 0 || mgr.sessionUsedBytes != 50 {
		t.Fatalf("unexpected post-cleanup usage: orphan=%d session=%d", mgr.orphanUsedBytes, mgr.sessionUsedBytes)
	}

	// StartCleanupLoop cleans newly expired session and exits cleanly on cancel.
	clock.Advance(24 * time.Hour)
	baseGoroutines := runtime.NumGoroutine()
	ctx, cancel := context.WithCancel(context.Background())
	mgr.StartCleanupLoop(ctx, 10*time.Millisecond, 24*time.Hour)

	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		if _, err := mgr.Status("fresh-upload"); errors.Is(err, ErrNotFound) {
			break
		}
		time.Sleep(10 * time.Millisecond)
	}
	if _, err := mgr.Status("fresh-upload"); !errors.Is(err, ErrNotFound) {
		cancel()
		t.Fatalf("expected StartCleanupLoop to clean fresh-upload, got %v", err)
	}

	cancel()
	// Wait briefly for loop goroutine to exit.
	exitDeadline := time.Now().Add(time.Second)
	for time.Now().Before(exitDeadline) {
		if runtime.NumGoroutine() <= baseGoroutines {
			break
		}
		time.Sleep(10 * time.Millisecond)
	}
	if got := runtime.NumGoroutine(); got > baseGoroutines {
		t.Fatalf("cleanup loop goroutine did not exit: got %d, base %d", got, baseGoroutines)
	}
}
