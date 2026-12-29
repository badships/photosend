package sink

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"io/fs"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/badships/photosend/server/internal/protocol"
)

func writeSourceFile(t *testing.T, dir, name string, data []byte) string {
	t.Helper()
	path := filepath.Join(dir, name)
	if err := os.WriteFile(path, data, 0o600); err != nil {
		t.Fatalf("write source file %s: %v", name, err)
	}
	return path
}

func assertNoTempFiles(t *testing.T, root string) {
	t.Helper()
	err := filepath.WalkDir(root, func(path string, d fs.DirEntry, err error) error {
		if err != nil {
			return err
		}
		if strings.HasPrefix(d.Name(), tempFilePrefix) {
			t.Errorf("found leftover hidden temp file: %s", path)
		}
		return nil
	})
	if err != nil {
		t.Fatalf("walk %s: %v", root, err)
	}
}

func assertStrictlyWithinRoot(t *testing.T, root, target string) string {
	t.Helper()
	rel, err := filepath.Rel(root, target)
	if err != nil {
		t.Fatalf("rel(%q, %q): %v", root, target, err)
	}
	if rel == "." || rel == ".." || strings.HasPrefix(rel, ".."+string(filepath.Separator)) || filepath.IsAbs(rel) {
		t.Fatalf("path %q escaped root %q (rel=%q)", target, root, rel)
	}
	return rel
}

func TestNewLocalFolderSinkValidation(t *testing.T) {
	if _, err := NewLocalFolderSink("   ", false); err == nil {
		t.Fatal("expected error for empty root dir")
	}

	filePath := filepath.Join(t.TempDir(), "not-a-dir")
	if err := os.WriteFile(filePath, []byte("x"), 0o600); err != nil {
		t.Fatalf("write file: %v", err)
	}
	if _, err := NewLocalFolderSink(filePath, false); err == nil {
		t.Fatal("expected error when root path is a regular file")
	}

	root := filepath.Join(t.TempDir(), "nested", "library")
	s, err := NewLocalFolderSink(root, false)
	if err != nil {
		t.Fatalf("NewLocalFolderSink: %v", err)
	}
	var _ Destination = s
	if s.Kind() != protocol.DestinationLocalFolder {
		t.Fatalf("Kind() = %q, want %q", s.Kind(), protocol.DestinationLocalFolder)
	}
}

func TestLocalFolderSinkSingleFileAndTimezoneMtime(t *testing.T) {
	root := t.TempDir()
	srcDir := t.TempDir()

	// 2025-12-31 23:30:00-05:00 is 2026-01-01 04:30:00Z; archive path must use
	// the original timezone (2025/12), not UTC (2026/01).
	tz := time.FixedZone("UTC-5", -5*60*60)
	takenAt := time.Date(2025, 12, 31, 23, 30, 0, 0, tz)
	payload := []byte("jpeg-payload-bytes")
	srcPath := writeSourceFile(t, srcDir, "staged-uuid-1", payload)

	s, err := NewLocalFolderSink(root, false)
	if err != nil {
		t.Fatalf("NewLocalFolderSink: %v", err)
	}

	res, err := s.Ingest(context.Background(), IngestInput{
		UploadID:        "up-1",
		MediaType:       protocol.MediaTypePhoto,
		Filename:        "IMG_0001.jpg",
		PrimaryTempPath: srcPath,
		TakenAt:         takenAt,
		DeviceName:      "Pixel 9",
	})
	if err != nil {
		t.Fatalf("Ingest: %v", err)
	}

	if res.Destination != protocol.DestinationLocalFolder {
		t.Fatalf("Destination = %q, want %q", res.Destination, protocol.DestinationLocalFolder)
	}
	if res.DegradedStatic {
		t.Fatal("DegradedStatic must be false for LocalFolderSink")
	}
	if res.CompanionFinalPath != "" {
		t.Fatalf("CompanionFinalPath = %q, want empty", res.CompanionFinalPath)
	}

	wantRel := filepath.Join("2025", "12", "IMG_0001.jpg")
	if gotRel := assertStrictlyWithinRoot(t, root, res.FinalPath); gotRel != wantRel {
		t.Fatalf("relative path = %q, want %q", gotRel, wantRel)
	}

	gotBytes, err := os.ReadFile(res.FinalPath)
	if err != nil {
		t.Fatalf("read final file: %v", err)
	}
	if !bytes.Equal(gotBytes, payload) {
		t.Fatalf("final file content mismatch")
	}

	info, err := os.Stat(res.FinalPath)
	if err != nil {
		t.Fatalf("stat final file: %v", err)
	}
	if !info.ModTime().Equal(takenAt) {
		t.Fatalf("mtime = %v, want %v", info.ModTime(), takenAt)
	}

	// Source staged file must remain intact.
	if _, err := os.Stat(srcPath); err != nil {
		t.Fatalf("source temp file should not be deleted by sink: %v", err)
	}
	assertNoTempFiles(t, root)
}

func TestLocalFolderSinkDeviceSubdirAndSanitization(t *testing.T) {
	root := t.TempDir()
	srcDir := t.TempDir()

	tz := time.FixedZone("UTC+9", 9*60*60)
	takenAt := time.Date(2026, 1, 1, 0, 15, 0, 0, tz)
	payload := []byte("sample-data")
	srcPath := writeSourceFile(t, srcDir, "staged-uuid-2", payload)

	s, err := NewLocalFolderSink(root, true)
	if err != nil {
		t.Fatalf("NewLocalFolderSink: %v", err)
	}

	cases := []struct {
		name              string
		deviceName        string
		filename          string
		wantDeviceSubdir  string
		wantBaseSubstring string
	}{
		{
			name:              "normal device name with spaces",
			deviceName:        "Pixel 9",
			filename:          "photo.jpg",
			wantDeviceSubdir:  "Pixel 9",
			wantBaseSubstring: "photo",
		},
		{
			name:              "traversal and windows illegal chars",
			deviceName:        "../../etc\\work:home*1?2\"3<4>5|6\x00end",
			filename:          "..\\..\\secret/dir:bad*?\"<>|\x00file.jpg",
			wantBaseSubstring: "file",
		},
		{
			name:             "empty and reserved names",
			deviceName:       "..",
			filename:         "CON.jpg",
			wantDeviceSubdir: defaultDeviceName,
		},
		{
			name:             "hidden temp prefix spoof",
			deviceName:       "Phone A",
			filename:         ".photosend-tmp-fake.jpg",
			wantDeviceSubdir: "Phone A",
		},
	}

	for i, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			res, err := s.Ingest(context.Background(), IngestInput{
				UploadID:        fmt.Sprintf("up-%d", i),
				MediaType:       protocol.MediaTypeMotionPhoto,
				Filename:        tc.filename,
				PrimaryTempPath: srcPath,
				TakenAt:         takenAt,
				DeviceName:      tc.deviceName,
			})
			if err != nil {
				t.Fatalf("Ingest: %v", err)
			}

			rel := assertStrictlyWithinRoot(t, root, res.FinalPath)
			parts := strings.Split(filepath.ToSlash(rel), "/")
			if len(parts) != 4 {
				t.Fatalf("expected <device>/YYYY/MM/<file>, got %q", rel)
			}
			devicePart, yearPart, monthPart, filePart := parts[0], parts[1], parts[2], parts[3]

			if yearPart != "2026" || monthPart != "01" {
				t.Fatalf("unexpected date subdir %s/%s in %q", yearPart, monthPart, rel)
			}
			if tc.wantDeviceSubdir != "" && devicePart != tc.wantDeviceSubdir {
				t.Fatalf("device subdir = %q, want %q", devicePart, tc.wantDeviceSubdir)
			}
			if strings.Contains(rel, "..") || strings.ContainsRune(rel, '\x00') || strings.ContainsAny(devicePart+filePart, `<>:"|?*\`) {
				t.Fatalf("unsanitized characters remained in %q", rel)
			}
			if strings.HasPrefix(filePart, tempFilePrefix) {
				t.Fatalf("final filename %q must not start with temp prefix", filePart)
			}
			if tc.wantBaseSubstring != "" && !strings.Contains(filePart, tc.wantBaseSubstring) {
				t.Fatalf("final filename %q missing expected substring %q", filePart, tc.wantBaseSubstring)
			}
			if tc.filename == "CON.jpg" && !strings.HasPrefix(filePart, "_CON") {
				t.Fatalf("expected Windows reserved name prefix for CON.jpg, got %q", filePart)
			}
		})
	}

	assertNoTempFiles(t, root)
}

func TestLocalFolderSinkConflictAvoidance(t *testing.T) {
	root := t.TempDir()
	srcDir := t.TempDir()
	takenAt := time.Date(2026, 5, 10, 12, 0, 0, 0, time.UTC)

	s, err := NewLocalFolderSink(root, false)
	if err != nil {
		t.Fatalf("NewLocalFolderSink: %v", err)
	}

	var paths []string
	for i := 0; i < 3; i++ {
		payload := []byte(fmt.Sprintf("payload-%d", i))
		srcPath := writeSourceFile(t, srcDir, fmt.Sprintf("src-%d", i), payload)
		res, err := s.Ingest(context.Background(), IngestInput{
			UploadID:        fmt.Sprintf("up-%d", i),
			MediaType:       protocol.MediaTypePhoto,
			Filename:        "IMG_1000.jpg",
			PrimaryTempPath: srcPath,
			TakenAt:         takenAt,
			DeviceName:      "Phone A",
		})
		if err != nil {
			t.Fatalf("Ingest #%d: %v", i, err)
		}
		paths = append(paths, filepath.Base(res.FinalPath))
		got, err := os.ReadFile(res.FinalPath)
		if err != nil {
			t.Fatalf("read %s: %v", res.FinalPath, err)
		}
		if !bytes.Equal(got, payload) {
			t.Fatalf("content mismatch at %s: got %q want %q", res.FinalPath, got, payload)
		}
	}

	want := []string{"IMG_1000.jpg", "IMG_1000_1.jpg", "IMG_1000_2.jpg"}
	for i := range want {
		if paths[i] != want[i] {
			t.Fatalf("paths = %v, want %v", paths, want)
		}
	}
	assertNoTempFiles(t, root)
}

func TestLocalFolderSinkLivePhotoPairAndPairedConflictAvoidance(t *testing.T) {
	root := t.TempDir()
	srcDir := t.TempDir()
	tz := time.FixedZone("UTC+8", 8*60*60)
	takenAt := time.Date(2026, 7, 20, 18, 45, 0, 0, tz)

	primary1 := writeSourceFile(t, srcDir, "p1", []byte("heic-1"))
	companion1 := writeSourceFile(t, srcDir, "c1", []byte("mov-1"))
	primary2 := writeSourceFile(t, srcDir, "p2", []byte("heic-2"))
	companion2 := writeSourceFile(t, srcDir, "c2", []byte("mov-2"))

	s, err := NewLocalFolderSink(root, false)
	if err != nil {
		t.Fatalf("NewLocalFolderSink: %v", err)
	}

	// Pre-create an orphan companion file for the base name to verify pair-wide
	// conflict avoidance bumps both files together to _1.
	dateDir := filepath.Join(root, "2026", "07")
	if err := os.MkdirAll(dateDir, 0o755); err != nil {
		t.Fatalf("mkdir: %v", err)
	}
	if err := os.WriteFile(filepath.Join(dateDir, "IMG_2000.mov"), []byte("existing"), 0o600); err != nil {
		t.Fatalf("seed existing file: %v", err)
	}

	res1, err := s.Ingest(context.Background(), IngestInput{
		UploadID:          "pair-1",
		MediaType:         protocol.MediaTypeLivePhotoPair,
		Filename:          "IMG_2000.heic",
		PrimaryTempPath:   primary1,
		CompanionFilename: "OTHER_NAME.mov",
		CompanionTempPath: companion1,
		TakenAt:           takenAt,
		DeviceName:        "Phone A",
	})
	if err != nil {
		t.Fatalf("Ingest pair-1: %v", err)
	}

	res2, err := s.Ingest(context.Background(), IngestInput{
		UploadID:          "pair-2",
		MediaType:         protocol.MediaTypeLivePhotoPair,
		Filename:          "IMG_2000.heic",
		PrimaryTempPath:   primary2,
		CompanionFilename: "../../evil.mov",
		CompanionTempPath: companion2,
		TakenAt:           takenAt,
		DeviceName:        "Phone A",
	})
	if err != nil {
		t.Fatalf("Ingest pair-2: %v", err)
	}

	if got := assertStrictlyWithinRoot(t, root, res1.FinalPath); got != filepath.Join("2026", "07", "IMG_2000_1.heic") {
		t.Fatalf("pair-1 primary = %q", got)
	}
	if got := assertStrictlyWithinRoot(t, root, res1.CompanionFinalPath); got != filepath.Join("2026", "07", "IMG_2000_1.mov") {
		t.Fatalf("pair-1 companion = %q", got)
	}
	if got := assertStrictlyWithinRoot(t, root, res2.FinalPath); got != filepath.Join("2026", "07", "IMG_2000_2.heic") {
		t.Fatalf("pair-2 primary = %q", got)
	}
	if got := assertStrictlyWithinRoot(t, root, res2.CompanionFinalPath); got != filepath.Join("2026", "07", "IMG_2000_2.mov") {
		t.Fatalf("pair-2 companion = %q", got)
	}

	for _, p := range []string{res1.FinalPath, res1.CompanionFinalPath, res2.FinalPath, res2.CompanionFinalPath} {
		info, err := os.Stat(p)
		if err != nil {
			t.Fatalf("stat %s: %v", p, err)
		}
		if !info.ModTime().Equal(takenAt) {
			t.Fatalf("%s mtime = %v, want %v", p, info.ModTime(), takenAt)
		}
	}
	assertNoTempFiles(t, root)
}

func TestLocalFolderSinkLivePhotoPairRollbackOnSecondRenameFailure(t *testing.T) {
	root := t.TempDir()
	srcDir := t.TempDir()
	takenAt := time.Date(2026, 8, 1, 9, 0, 0, 0, time.UTC)

	primary := writeSourceFile(t, srcDir, "p", []byte("heic-data"))
	companion := writeSourceFile(t, srcDir, "c", []byte("mov-data"))

	s, err := NewLocalFolderSink(root, false)
	if err != nil {
		t.Fatalf("NewLocalFolderSink: %v", err)
	}

	calls := 0
	s.renameFn = func(oldpath, newpath string) error {
		calls++
		if calls == 2 {
			return errors.New("simulated second rename failure")
		}
		return os.Rename(oldpath, newpath)
	}

	_, err = s.Ingest(context.Background(), IngestInput{
		UploadID:          "pair-fail",
		MediaType:         protocol.MediaTypeLivePhotoPair,
		Filename:          "IMG_3000.heic",
		PrimaryTempPath:   primary,
		CompanionFilename: "IMG_3000.mov",
		CompanionTempPath: companion,
		TakenAt:           takenAt,
		DeviceName:        "Phone A",
	})
	if err == nil {
		t.Fatal("expected error when second rename fails")
	}

	dateDir := filepath.Join(root, "2026", "08")
	entries, err := os.ReadDir(dateDir)
	if err != nil {
		t.Fatalf("ReadDir %s: %v", dateDir, err)
	}
	if len(entries) != 0 {
		names := make([]string, 0, len(entries))
		for _, e := range entries {
			names = append(names, e.Name())
		}
		t.Fatalf("expected clean rollback with zero files, got %v", names)
	}
	assertNoTempFiles(t, root)

	// Source staged files must remain untouched for retry.
	if _, err := os.Stat(primary); err != nil {
		t.Fatalf("primary source should remain: %v", err)
	}
	if _, err := os.Stat(companion); err != nil {
		t.Fatalf("companion source should remain: %v", err)
	}
}

func TestLocalFolderSinkConcurrentIngestConflicts(t *testing.T) {
	root := t.TempDir()
	srcDir := t.TempDir()
	takenAt := time.Date(2026, 9, 15, 14, 0, 0, 0, time.UTC)

	s, err := NewLocalFolderSink(root, false)
	if err != nil {
		t.Fatalf("NewLocalFolderSink: %v", err)
	}

	const workers = 16
	srcPaths := make([]string, workers)
	payloads := make([][]byte, workers)
	for i := 0; i < workers; i++ {
		payloads[i] = []byte(fmt.Sprintf("concurrent-payload-%02d", i))
		srcPaths[i] = writeSourceFile(t, srcDir, fmt.Sprintf("src-%d", i), payloads[i])
	}

	var wg sync.WaitGroup
	results := make([]IngestResult, workers)
	errs := make([]error, workers)
	start := make(chan struct{})

	for i := 0; i < workers; i++ {
		wg.Add(1)
		go func(idx int) {
			defer wg.Done()
			<-start
			results[idx], errs[idx] = s.Ingest(context.Background(), IngestInput{
				UploadID:        fmt.Sprintf("conc-%d", idx),
				MediaType:       protocol.MediaTypePhoto,
				Filename:        "SAME.jpg",
				PrimaryTempPath: srcPaths[idx],
				TakenAt:         takenAt,
				DeviceName:      "Phone A",
			})
		}(i)
	}
	close(start)
	wg.Wait()

	seenPaths := make(map[string]struct{}, workers)
	for i := 0; i < workers; i++ {
		if errs[i] != nil {
			t.Fatalf("worker %d failed: %v", i, errs[i])
		}
		if _, dup := seenPaths[results[i].FinalPath]; dup {
			t.Fatalf("duplicate final path assigned: %s", results[i].FinalPath)
		}
		seenPaths[results[i].FinalPath] = struct{}{}

		got, err := os.ReadFile(results[i].FinalPath)
		if err != nil {
			t.Fatalf("read %s: %v", results[i].FinalPath, err)
		}
		if !bytes.Equal(got, payloads[i]) {
			t.Fatalf("worker %d content mismatch: got %q want %q", i, got, payloads[i])
		}
	}
	assertNoTempFiles(t, root)
}

func TestLocalFolderSinkConcurrentLivePhotoPairConflicts(t *testing.T) {
	root := t.TempDir()
	srcDir := t.TempDir()
	takenAt := time.Date(2026, 9, 16, 10, 0, 0, 0, time.UTC)

	s, err := NewLocalFolderSink(root, false)
	if err != nil {
		t.Fatalf("NewLocalFolderSink: %v", err)
	}

	const workers = 10
	pPaths := make([]string, workers)
	cPaths := make([]string, workers)
	for i := 0; i < workers; i++ {
		pPaths[i] = writeSourceFile(t, srcDir, fmt.Sprintf("lp-p-%d", i), []byte(fmt.Sprintf("p-%02d", i)))
		cPaths[i] = writeSourceFile(t, srcDir, fmt.Sprintf("lp-c-%d", i), []byte(fmt.Sprintf("c-%02d", i)))
	}

	var wg sync.WaitGroup
	results := make([]IngestResult, workers)
	errs := make([]error, workers)
	start := make(chan struct{})

	for i := 0; i < workers; i++ {
		wg.Add(1)
		go func(idx int) {
			defer wg.Done()
			<-start
			results[idx], errs[idx] = s.Ingest(context.Background(), IngestInput{
				UploadID:          fmt.Sprintf("lp-conc-%d", idx),
				MediaType:         protocol.MediaTypeLivePhotoPair,
				Filename:          "LIVE.heic",
				PrimaryTempPath:   pPaths[idx],
				CompanionFilename: "LIVE.mov",
				CompanionTempPath: cPaths[idx],
				TakenAt:           takenAt,
				DeviceName:        "Phone A",
			})
		}(i)
	}
	close(start)
	wg.Wait()

	seenBases := make(map[string]struct{}, workers)
	for i := 0; i < workers; i++ {
		if errs[i] != nil {
			t.Fatalf("pair worker %d failed: %v", i, errs[i])
		}
		pBase := strings.TrimSuffix(filepath.Base(results[i].FinalPath), ".heic")
		cBase := strings.TrimSuffix(filepath.Base(results[i].CompanionFinalPath), ".mov")
		if pBase != cBase {
			t.Fatalf("pair worker %d mismatched base names: %q vs %q", i, pBase, cBase)
		}
		if _, dup := seenBases[pBase]; dup {
			t.Fatalf("duplicate pair base name: %q", pBase)
		}
		seenBases[pBase] = struct{}{}
	}
	assertNoTempFiles(t, root)
}

func TestLocalFolderSinkInputErrorsAndContextCancel(t *testing.T) {
	root := t.TempDir()
	srcDir := t.TempDir()
	takenAt := time.Date(2026, 3, 1, 8, 0, 0, 0, time.UTC)
	srcPath := writeSourceFile(t, srcDir, "src", []byte("data"))

	s, err := NewLocalFolderSink(root, false)
	if err != nil {
		t.Fatalf("NewLocalFolderSink: %v", err)
	}

	canceledCtx, cancel := context.WithCancel(context.Background())
	cancel()
	if _, err := s.Ingest(canceledCtx, IngestInput{
		MediaType:       protocol.MediaTypePhoto,
		Filename:        "a.jpg",
		PrimaryTempPath: srcPath,
		TakenAt:         takenAt,
	}); !errors.Is(err, context.Canceled) {
		t.Fatalf("expected context.Canceled, got %v", err)
	}

	// Non-live-photo-pair with companion fields rejected.
	if _, err := s.Ingest(context.Background(), IngestInput{
		MediaType:         protocol.MediaTypePhoto,
		Filename:          "a.jpg",
		PrimaryTempPath:   srcPath,
		CompanionFilename: "a.mov",
		CompanionTempPath: srcPath,
		TakenAt:           takenAt,
	}); err == nil {
		t.Fatal("expected error for companion fields on non-live_photo_pair")
	}

	// Missing primary source fails before creating archive directories.
	if _, err := s.Ingest(context.Background(), IngestInput{
		MediaType:       protocol.MediaTypePhoto,
		Filename:        "a.jpg",
		PrimaryTempPath: filepath.Join(srcDir, "missing"),
		TakenAt:         takenAt,
	}); err == nil {
		t.Fatal("expected error for missing source file")
	}

	// Zero taken_at rejected.
	if _, err := s.Ingest(context.Background(), IngestInput{
		MediaType:       protocol.MediaTypePhoto,
		Filename:        "a.jpg",
		PrimaryTempPath: srcPath,
	}); err == nil {
		t.Fatal("expected error for zero taken_at")
	}

	entries, err := os.ReadDir(root)
	if err != nil {
		t.Fatalf("ReadDir root: %v", err)
	}
	if len(entries) != 0 {
		t.Fatalf("expected no dirs created on error, got %d entries", len(entries))
	}
}
