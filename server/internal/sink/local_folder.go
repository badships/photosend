package sink

import (
	"context"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"
	"unicode"
	"unicode/utf8"

	"github.com/badships/photosend/server/internal/protocol"
	"github.com/google/uuid"
)

const (
	tempFilePrefix       = ".photosend-tmp-"
	defaultDeviceName    = "unknown-device"
	defaultPrimaryStem   = "media"
	defaultCompanionStem = "companion"
	maxDeviceNameBytes   = 100
	maxFilenameBytes     = 180
	maxExtensionBytes    = 32
	copyBufferSize       = 64 * 1024
)

// LocalFolderSink persists media files into a local directory tree organized
// by capture year and month (optionally nested under a sanitized device name).
// Files are streamed into a hidden temp file in the destination directory,
// synced, stamped with taken_at mtime, and atomically renamed into place so
// sync agents and external libraries never observe half-written files.
type LocalFolderSink struct {
	rootDir         string
	useDeviceSubdir bool

	mu       sync.Mutex
	renameFn func(oldpath, newpath string) error
}

// NewLocalFolderSink validates and prepares a LocalFolderSink rooted at rootDir.
func NewLocalFolderSink(rootDir string, useDeviceSubdir bool) (*LocalFolderSink, error) {
	if strings.TrimSpace(rootDir) == "" {
		return nil, errors.New("root directory must not be empty")
	}
	absRoot, err := filepath.Abs(rootDir)
	if err != nil {
		return nil, fmt.Errorf("resolve root directory: %w", err)
	}
	absRoot = filepath.Clean(absRoot)

	if err := os.MkdirAll(absRoot, 0o755); err != nil {
		return nil, fmt.Errorf("create root directory: %w", err)
	}
	info, err := os.Stat(absRoot)
	if err != nil {
		return nil, fmt.Errorf("stat root directory: %w", err)
	}
	if !info.IsDir() {
		return nil, fmt.Errorf("root path %q is not a directory", absRoot)
	}

	return &LocalFolderSink{
		rootDir:         absRoot,
		useDeviceSubdir: useDeviceSubdir,
		renameFn:        os.Rename,
	}, nil
}

// Kind implements Destination.
func (s *LocalFolderSink) Kind() protocol.DestinationKind {
	return protocol.DestinationLocalFolder
}

// Ingest implements Destination by atomically copying staged file(s) into the
// configured folder hierarchy without deleting or modifying the source files.
func (s *LocalFolderSink) Ingest(ctx context.Context, in IngestInput) (IngestResult, error) {
	if ctx == nil {
		return IngestResult{}, errors.New("context must not be nil")
	}
	if err := ctx.Err(); err != nil {
		return IngestResult{}, err
	}
	if err := validateInput(in); err != nil {
		return IngestResult{}, err
	}

	// Verify source files before creating any target subdirectory.
	if err := verifyRegularSource(in.PrimaryTempPath); err != nil {
		return IngestResult{}, fmt.Errorf("primary temp file: %w", err)
	}
	isPair := in.MediaType == protocol.MediaTypeLivePhotoPair
	if isPair {
		if err := verifyRegularSource(in.CompanionTempPath); err != nil {
			return IngestResult{}, fmt.Errorf("companion temp file: %w", err)
		}
	}

	targetDir, err := s.targetDir(in.DeviceName, in.TakenAt)
	if err != nil {
		return IngestResult{}, err
	}
	if err := ensureWithinRoot(s.rootDir, targetDir); err != nil {
		return IngestResult{}, err
	}
	if err := os.MkdirAll(targetDir, 0o755); err != nil {
		return IngestResult{}, fmt.Errorf("create target directory: %w", err)
	}

	primaryStem, primaryExt := sanitizeFilename(in.Filename, defaultPrimaryStem)
	var companionExt string
	if isPair {
		_, companionExt = sanitizeFilename(in.CompanionFilename, defaultCompanionStem)
		if strings.EqualFold(primaryExt, companionExt) {
			companionExt = "_companion" + companionExt
		}
	}

	primaryTmp, err := s.writeTempFile(ctx, in.PrimaryTempPath, targetDir, in.TakenAt)
	if err != nil {
		return IngestResult{}, fmt.Errorf("stage primary file: %w", err)
	}
	primaryCommitted := false
	defer func() {
		if !primaryCommitted {
			_ = os.Remove(primaryTmp)
		}
	}()

	var companionTmp string
	companionCommitted := false
	if isPair {
		companionTmp, err = s.writeTempFile(ctx, in.CompanionTempPath, targetDir, in.TakenAt)
		if err != nil {
			return IngestResult{}, fmt.Errorf("stage companion file: %w", err)
		}
		defer func() {
			if !companionCommitted {
				_ = os.Remove(companionTmp)
			}
		}()
	}

	if err := ctx.Err(); err != nil {
		return IngestResult{}, err
	}

	s.mu.Lock()
	defer s.mu.Unlock()

	renameFn := s.renameFn
	if renameFn == nil {
		renameFn = os.Rename
	}

	if !isPair {
		finalPath, err := s.nextAvailableSinglePath(targetDir, primaryStem, primaryExt)
		if err != nil {
			return IngestResult{}, err
		}
		if err := renameFn(primaryTmp, finalPath); err != nil {
			return IngestResult{}, fmt.Errorf("rename primary file: %w", err)
		}
		primaryCommitted = true
		return IngestResult{
			Destination:    protocol.DestinationLocalFolder,
			DegradedStatic: false,
			FinalPath:      finalPath,
		}, nil
	}

	primaryFinal, companionFinal, err := s.nextAvailablePairPaths(targetDir, primaryStem, primaryExt, companionExt)
	if err != nil {
		return IngestResult{}, err
	}
	if err := renameFn(primaryTmp, primaryFinal); err != nil {
		return IngestResult{}, fmt.Errorf("rename primary file: %w", err)
	}
	primaryCommitted = true
	if err := renameFn(companionTmp, companionFinal); err != nil {
		_ = os.Remove(primaryFinal)
		return IngestResult{}, fmt.Errorf("rename companion file: %w", err)
	}
	companionCommitted = true

	return IngestResult{
		Destination:        protocol.DestinationLocalFolder,
		DegradedStatic:     false,
		FinalPath:          primaryFinal,
		CompanionFinalPath: companionFinal,
	}, nil
}

func validateInput(in IngestInput) error {
	if !in.MediaType.Valid() {
		return fmt.Errorf("invalid media_type %q", in.MediaType)
	}
	if in.PrimaryTempPath == "" {
		return errors.New("primary temp path must not be empty")
	}
	if in.TakenAt.IsZero() {
		return errors.New("taken_at must not be zero")
	}
	if in.MediaType == protocol.MediaTypeLivePhotoPair {
		if in.CompanionTempPath == "" {
			return errors.New("companion temp path must not be empty for live_photo_pair")
		}
		if strings.TrimSpace(in.CompanionFilename) == "" {
			return errors.New("companion filename must not be empty for live_photo_pair")
		}
		return nil
	}
	if in.CompanionTempPath != "" || in.CompanionFilename != "" {
		return fmt.Errorf("companion fields are not allowed for media_type %q", in.MediaType)
	}
	return nil
}

func verifyRegularSource(path string) error {
	info, err := os.Stat(path)
	if err != nil {
		return err
	}
	if !info.Mode().IsRegular() {
		return fmt.Errorf("%q is not a regular file", path)
	}
	return nil
}

func (s *LocalFolderSink) targetDir(deviceName string, takenAt time.Time) (string, error) {
	// Format using takenAt's original timezone location (do not convert to UTC/Local).
	year := takenAt.Format("2006")
	month := takenAt.Format("01")

	var target string
	if s.useDeviceSubdir {
		sanitizedDevice := sanitizeDeviceName(deviceName)
		target = filepath.Join(s.rootDir, sanitizedDevice, year, month)
	} else {
		target = filepath.Join(s.rootDir, year, month)
	}
	return filepath.Clean(target), nil
}

func (s *LocalFolderSink) writeTempFile(ctx context.Context, srcPath, targetDir string, takenAt time.Time) (string, error) {
	tmpPath := filepath.Join(targetDir, tempFilePrefix+uuid.NewString())
	if err := ensureWithinRoot(s.rootDir, tmpPath); err != nil {
		return "", err
	}

	src, err := os.Open(srcPath)
	if err != nil {
		return "", fmt.Errorf("open source: %w", err)
	}
	defer src.Close()

	dst, err := os.OpenFile(tmpPath, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0o644)
	if err != nil {
		return "", fmt.Errorf("create temp file: %w", err)
	}

	success := false
	defer func() {
		if !success {
			_ = os.Remove(tmpPath)
		}
	}()

	buf := make([]byte, copyBufferSize)
	if _, err := io.CopyBuffer(dst, ctxReader{ctx: ctx, r: src}, buf); err != nil {
		_ = dst.Close()
		return "", fmt.Errorf("copy to temp file: %w", err)
	}
	if err := dst.Sync(); err != nil {
		_ = dst.Close()
		return "", fmt.Errorf("sync temp file: %w", err)
	}
	if err := dst.Close(); err != nil {
		return "", fmt.Errorf("close temp file: %w", err)
	}
	if err := os.Chtimes(tmpPath, takenAt, takenAt); err != nil {
		return "", fmt.Errorf("set temp file mtime: %w", err)
	}

	success = true
	return tmpPath, nil
}

type ctxReader struct {
	ctx context.Context
	r   io.Reader
}

func (r ctxReader) Read(p []byte) (int, error) {
	if err := r.ctx.Err(); err != nil {
		return 0, err
	}
	return r.r.Read(p)
}

func (s *LocalFolderSink) nextAvailableSinglePath(targetDir, stem, ext string) (string, error) {
	for n := 0; ; n++ {
		base := stem
		if n > 0 {
			base = fmt.Sprintf("%s_%d", stem, n)
		}
		candidate := filepath.Join(targetDir, base+ext)
		if err := ensureWithinRoot(s.rootDir, candidate); err != nil {
			return "", err
		}
		exists, err := pathExists(candidate)
		if err != nil {
			return "", err
		}
		if !exists {
			return candidate, nil
		}
	}
}

func (s *LocalFolderSink) nextAvailablePairPaths(targetDir, stem, primaryExt, companionExt string) (string, string, error) {
	for n := 0; ; n++ {
		base := stem
		if n > 0 {
			base = fmt.Sprintf("%s_%d", stem, n)
		}
		candPrimary := filepath.Join(targetDir, base+primaryExt)
		candCompanion := filepath.Join(targetDir, base+companionExt)
		if err := ensureWithinRoot(s.rootDir, candPrimary); err != nil {
			return "", "", err
		}
		if err := ensureWithinRoot(s.rootDir, candCompanion); err != nil {
			return "", "", err
		}
		pExists, err := pathExists(candPrimary)
		if err != nil {
			return "", "", err
		}
		cExists, err := pathExists(candCompanion)
		if err != nil {
			return "", "", err
		}
		if !pExists && !cExists {
			return candPrimary, candCompanion, nil
		}
	}
}

func pathExists(path string) (bool, error) {
	_, err := os.Lstat(path)
	if err == nil {
		return true, nil
	}
	if errors.Is(err, os.ErrNotExist) {
		return false, nil
	}
	return false, err
}

func ensureWithinRoot(root, target string) error {
	absRoot, err := filepath.Abs(root)
	if err != nil {
		return fmt.Errorf("resolve root dir: %w", err)
	}
	absTarget, err := filepath.Abs(target)
	if err != nil {
		return fmt.Errorf("resolve target path: %w", err)
	}
	rel, err := filepath.Rel(absRoot, absTarget)
	if err != nil {
		return fmt.Errorf("compute relative path: %w", err)
	}
	if rel == "." || rel == ".." || strings.HasPrefix(rel, ".."+string(filepath.Separator)) || filepath.IsAbs(rel) {
		return fmt.Errorf("target path escapes root directory: %q", rel)
	}
	return nil
}

func sanitizeDeviceName(raw string) string {
	trimmed := strings.TrimSpace(raw)
	if trimmed == "" || trimmed == "." || trimmed == ".." {
		return defaultDeviceName
	}

	s := replaceForbiddenRunes(trimmed)
	s = neutralizeDoubleDots(s)
	s = strings.Trim(s, " .")
	if s == "" || s == "." || s == ".." {
		return defaultDeviceName
	}
	s = truncateUTF8(s, maxDeviceNameBytes)
	s = strings.TrimRight(s, " .")
	if s == "" || s == "." || s == ".." {
		return defaultDeviceName
	}
	if isWindowsReservedName(s) {
		s = "_" + s
	}
	return s
}

func sanitizeFilename(raw, fallback string) (stem, ext string) {
	trimmed := strings.TrimSpace(raw)
	if trimmed == "" || trimmed == "." || trimmed == ".." {
		return fallback, ""
	}

	s := replaceForbiddenRunes(trimmed)
	if dot := strings.LastIndexByte(s, '.'); dot > 0 {
		stem = s[:dot]
		ext = s[dot:]
	} else {
		stem = s
		ext = ""
	}

	ext = strings.TrimRight(neutralizeDoubleDots(ext), " .")
	if ext == "." || len(ext) > maxExtensionBytes {
		stem += ext
		ext = ""
	}

	stem = neutralizeDoubleDots(stem)
	stem = strings.Trim(stem, " .")
	if stem == "" || stem == "." || stem == ".." {
		stem = fallback
	}

	maxStemBytes := maxFilenameBytes - len(ext)
	if maxStemBytes < 1 {
		ext = ""
		maxStemBytes = maxFilenameBytes
	}
	stem = truncateUTF8(stem, maxStemBytes)
	stem = strings.TrimRight(stem, " .")
	if stem == "" || stem == "." || stem == ".." {
		stem = fallback
	}
	if isWindowsReservedName(stem) {
		stem = "_" + stem
	}
	return stem, ext
}

func replaceForbiddenRunes(raw string) string {
	var b strings.Builder
	b.Grow(len(raw))
	for len(raw) > 0 {
		r, size := utf8.DecodeRuneInString(raw)
		raw = raw[size:]
		if r == utf8.RuneError && size == 1 {
			b.WriteByte('_')
			continue
		}
		if isForbiddenPathRune(r) {
			b.WriteByte('_')
			continue
		}
		b.WriteRune(r)
	}
	return b.String()
}

func isForbiddenPathRune(r rune) bool {
	if unicode.IsControl(r) {
		return true
	}
	switch r {
	case '/', '\\', '<', '>', ':', '"', '|', '?', '*':
		return true
	default:
		return false
	}
}

func neutralizeDoubleDots(s string) string {
	for strings.Contains(s, "..") {
		s = strings.ReplaceAll(s, "..", "_")
	}
	return s
}

func isWindowsReservedName(s string) bool {
	if dot := strings.IndexByte(s, '.'); dot >= 0 {
		s = s[:dot]
	}
	s = strings.TrimRight(s, " ")
	switch strings.ToUpper(s) {
	case "CON", "PRN", "AUX", "NUL",
		"COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
		"LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9":
		return true
	default:
		return false
	}
}

func truncateUTF8(s string, maxBytes int) string {
	if maxBytes <= 0 {
		return ""
	}
	if len(s) <= maxBytes {
		return s
	}
	end := 0
	for i := range s {
		if i > maxBytes {
			break
		}
		end = i
	}
	return s[:end]
}
