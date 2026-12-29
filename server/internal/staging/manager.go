package staging

import (
	"context"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"

	"github.com/badships/photosend/server/internal/protocol"
	"github.com/google/uuid"
)

const (
	// DefaultQuotaBytes is the default total staging disk quota (4 GiB).
	DefaultQuotaBytes int64 = 4 << 30
	// DefaultOrphanMaxAge is the default retention window before un-updated
	// staging sessions and orphan files are cleaned up.
	DefaultOrphanMaxAge = 24 * time.Hour
	// DefaultCleanupInterval is used by StartCleanupLoop when interval <= 0.
	DefaultCleanupInterval = time.Hour

	chunkBufferSize    = 64 * 1024
	manifestExt        = ".json"
	partExt            = ".part"
	manifestTempMarker = ".json.tmp-"
)

var (
	// ErrNotFound is returned when no staging session exists for an upload_id.
	ErrNotFound = errors.New("staging: upload session not found")
	// ErrQuotaExceeded is returned when writing a chunk would exceed QuotaBytes.
	ErrQuotaExceeded = errors.New("staging: quota exceeded")
	// ErrInvalidOffset is returned when a negative chunk offset is supplied.
	ErrInvalidOffset = errors.New("staging: invalid offset")
)

// OffsetMismatchError indicates that a chunk offset did not match the
// receiver's current durably staged byte count for that upload part.
type OffsetMismatchError struct {
	ReceivedBytes int64
}

func (e *OffsetMismatchError) Error() string {
	return fmt.Sprintf("staging: offset mismatch (received_bytes=%d)", e.ReceivedBytes)
}

// Options configures a Manager instance.
type Options struct {
	Dir        string
	QuotaBytes int64
	Now        func() time.Time
}

// SessionStatus reports durable byte counts and staging file paths for an upload.
type SessionStatus struct {
	UploadID               string
	PrimaryReceivedBytes   int64
	CompanionReceivedBytes int64
	PrimaryPath            string
	CompanionPath          string
}

type sessionManifest struct {
	UploadID               string    `json:"upload_id"`
	PrimaryFile            string    `json:"primary_file,omitempty"`
	PrimaryReceivedBytes   int64     `json:"primary_received_bytes"`
	CompanionFile          string    `json:"companion_file,omitempty"`
	CompanionReceivedBytes int64     `json:"companion_received_bytes"`
	UpdatedAt              time.Time `json:"updated_at"`
}

type refLock struct {
	mu   sync.Mutex
	refs int
}

// Manager manages resumable chunked upload staging files, manifests, disk
// quotas, SHA-256 verification, and orphan cleanup.
type Manager struct {
	dir        string
	quotaBytes int64
	now        func() time.Time

	mu               sync.Mutex
	sessions         map[string]sessionManifest
	locks            map[string]*refLock
	inFlightFiles    map[string]struct{}
	orphanFiles      map[string]int64
	sessionUsedBytes int64
	orphanUsedBytes  int64
	reservedBytes    int64
}

// NewManager creates or reopens a staging Manager backed by opts.Dir and
// recovers existing manifests and disk usage accounting.
func NewManager(opts Options) (*Manager, error) {
	if strings.TrimSpace(opts.Dir) == "" {
		return nil, errors.New("staging: dir must not be empty")
	}
	quota := opts.QuotaBytes
	if quota == 0 {
		quota = DefaultQuotaBytes
	} else if quota < 0 {
		return nil, fmt.Errorf("staging: quota_bytes must be >= 0, got %d", quota)
	}
	nowFn := opts.Now
	if nowFn == nil {
		nowFn = time.Now
	}

	absDir, err := filepath.Abs(opts.Dir)
	if err != nil {
		return nil, fmt.Errorf("staging: resolve dir: %w", err)
	}
	if err := os.MkdirAll(absDir, 0o700); err != nil {
		return nil, fmt.Errorf("staging: create dir: %w", err)
	}

	m := &Manager{
		dir:           absDir,
		quotaBytes:    quota,
		now:           nowFn,
		sessions:      make(map[string]sessionManifest),
		locks:         make(map[string]*refLock),
		inFlightFiles: make(map[string]struct{}),
		orphanFiles:   make(map[string]int64),
	}
	if err := m.recover(); err != nil {
		return nil, err
	}
	return m, nil
}

func (m *Manager) recover() error {
	entries, err := os.ReadDir(m.dir)
	if err != nil {
		return fmt.Errorf("staging: read dir: %w", err)
	}

	referenced := make(map[string]bool)

	for _, entry := range entries {
		if entry.IsDir() {
			continue
		}
		name := entry.Name()
		if !strings.HasSuffix(name, manifestExt) || strings.Contains(name, manifestTempMarker) {
			continue
		}
		data, err := os.ReadFile(filepath.Join(m.dir, name))
		if err != nil {
			return fmt.Errorf("staging: read manifest %q: %w", name, err)
		}
		var mf sessionManifest
		if err := json.Unmarshal(data, &mf); err != nil {
			// Leave corrupt manifest untouched for operator inspection / manual cleanup.
			continue
		}
		if err := protocol.ValidateUploadID(mf.UploadID); err != nil {
			continue
		}
		if name != mf.UploadID+manifestExt {
			continue
		}
		if !isSafePartFile(mf.PrimaryFile) || !isSafePartFile(mf.CompanionFile) {
			continue
		}
		if mf.PrimaryReceivedBytes < 0 || mf.CompanionReceivedBytes < 0 {
			continue
		}

		changed := false
		pFile, pBytes, pChanged, err := m.reconcilePartFile(mf.PrimaryFile, mf.PrimaryReceivedBytes)
		if err != nil {
			return err
		}
		if pChanged {
			changed = true
		}
		cFile, cBytes, cChanged, err := m.reconcilePartFile(mf.CompanionFile, mf.CompanionReceivedBytes)
		if err != nil {
			return err
		}
		if cChanged {
			changed = true
		}

		mf.PrimaryFile = pFile
		mf.PrimaryReceivedBytes = pBytes
		mf.CompanionFile = cFile
		mf.CompanionReceivedBytes = cBytes
		if mf.UpdatedAt.IsZero() {
			if info, statErr := entry.Info(); statErr == nil {
				mf.UpdatedAt = info.ModTime().UTC()
			} else {
				mf.UpdatedAt = m.now().UTC()
			}
			changed = true
		}

		if changed {
			if err := m.writeManifestAtomic(mf.UploadID, mf); err != nil {
				return err
			}
		}

		m.sessions[mf.UploadID] = mf
		m.sessionUsedBytes += mf.PrimaryReceivedBytes + mf.CompanionReceivedBytes
		referenced[name] = true
		if mf.PrimaryFile != "" {
			referenced[mf.PrimaryFile] = true
		}
		if mf.CompanionFile != "" {
			referenced[mf.CompanionFile] = true
		}
	}

	for _, entry := range entries {
		if entry.IsDir() {
			continue
		}
		name := entry.Name()
		if referenced[name] || !strings.HasSuffix(name, partExt) {
			continue
		}
		info, err := entry.Info()
		if err != nil {
			if errors.Is(err, os.ErrNotExist) {
				continue
			}
			return fmt.Errorf("staging: stat orphan %q: %w", name, err)
		}
		m.orphanFiles[name] = info.Size()
		m.orphanUsedBytes += info.Size()
	}

	return nil
}

func (m *Manager) reconcilePartFile(fileName string, recordedBytes int64) (string, int64, bool, error) {
	if fileName == "" {
		return "", 0, recordedBytes != 0, nil
	}
	fullPath := filepath.Join(m.dir, fileName)
	info, err := os.Stat(fullPath)
	if errors.Is(err, os.ErrNotExist) {
		return "", 0, true, nil
	}
	if err != nil {
		return "", 0, false, fmt.Errorf("staging: stat part file %q: %w", fileName, err)
	}
	if info.IsDir() {
		return "", 0, true, nil
	}

	diskSize := info.Size()
	if diskSize > recordedBytes {
		if err := os.Truncate(fullPath, recordedBytes); err != nil {
			return "", 0, false, fmt.Errorf("staging: truncate part file %q: %w", fileName, err)
		}
		return fileName, recordedBytes, false, nil
	}
	if diskSize < recordedBytes {
		return fileName, diskSize, true, nil
	}
	return fileName, recordedBytes, false, nil
}

func isSafePartFile(name string) bool {
	if name == "" {
		return true
	}
	if name == "." || name == ".." {
		return false
	}
	if filepath.Base(name) != name || strings.ContainsAny(name, `/\`) {
		return false
	}
	return strings.HasSuffix(name, partExt)
}

func (m *Manager) lockUpload(uploadID string) func() {
	m.mu.Lock()
	entry, ok := m.locks[uploadID]
	if !ok {
		entry = &refLock{}
		m.locks[uploadID] = entry
	}
	entry.refs++
	m.mu.Unlock()

	entry.mu.Lock()
	return func() {
		entry.mu.Unlock()
		m.mu.Lock()
		entry.refs--
		if entry.refs == 0 {
			delete(m.locks, uploadID)
		}
		m.mu.Unlock()
	}
}

func (m *Manager) markInFlight(name string) func() {
	m.mu.Lock()
	m.inFlightFiles[name] = struct{}{}
	m.mu.Unlock()
	return func() {
		m.mu.Lock()
		delete(m.inFlightFiles, name)
		m.mu.Unlock()
	}
}

func (m *Manager) reserveQuota(n int64) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.sessionUsedBytes+m.orphanUsedBytes+m.reservedBytes+n > m.quotaBytes {
		return ErrQuotaExceeded
	}
	m.reservedBytes += n
	return nil
}

func (m *Manager) releaseReserved(n int64) {
	if n == 0 {
		return
	}
	m.mu.Lock()
	m.reservedBytes -= n
	m.mu.Unlock()
}

// WriteChunk appends bytes from r to uploadID/part at the exact expected offset.
// A session is created automatically when it does not yet exist and offset == 0.
func (m *Manager) WriteChunk(uploadID string, part protocol.UploadPart, offset int64, r io.Reader) (int64, error) {
	if err := protocol.ValidateUploadID(uploadID); err != nil {
		return 0, fmt.Errorf("staging: %w", err)
	}
	if !part.Valid() {
		return 0, fmt.Errorf("staging: invalid upload part %q", part)
	}
	if offset < 0 {
		return 0, ErrInvalidOffset
	}
	if r == nil {
		return 0, errors.New("staging: reader must not be nil")
	}

	unlock := m.lockUpload(uploadID)
	defer unlock()

	m.mu.Lock()
	sess, existed := m.sessions[uploadID]
	m.mu.Unlock()

	var currentBytes int64
	var partFile string
	if existed {
		if part == protocol.UploadPartPrimary {
			currentBytes = sess.PrimaryReceivedBytes
			partFile = sess.PrimaryFile
		} else {
			currentBytes = sess.CompanionReceivedBytes
			partFile = sess.CompanionFile
		}
	} else {
		sess = sessionManifest{UploadID: uploadID}
	}

	if offset != currentBytes {
		return currentBytes, &OffsetMismatchError{ReceivedBytes: currentBytes}
	}

	fileCreated := false
	if partFile == "" {
		partFile = uuid.NewString() + partExt
		fileCreated = true
	}
	unmarkInFlight := func() {}
	if fileCreated {
		unmarkInFlight = m.markInFlight(partFile)
	}
	defer unmarkInFlight()

	fullPath := filepath.Join(m.dir, partFile)
	var f *os.File
	var err error
	if fileCreated {
		f, err = os.OpenFile(fullPath, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0o600)
	} else {
		f, err = os.OpenFile(fullPath, os.O_WRONLY, 0o600)
	}
	if err != nil {
		return currentBytes, fmt.Errorf("staging: open part file: %w", err)
	}

	var reserved int64
	rolledBack := false
	rollback := func() {
		if rolledBack {
			return
		}
		rolledBack = true
		if f != nil {
			if !fileCreated {
				_ = f.Truncate(currentBytes)
				_ = f.Sync()
			}
			_ = f.Close()
			f = nil
		} else if !fileCreated {
			if rf, openErr := os.OpenFile(fullPath, os.O_WRONLY, 0o600); openErr == nil {
				_ = rf.Truncate(currentBytes)
				_ = rf.Sync()
				_ = rf.Close()
			}
		}
		if fileCreated {
			_ = os.Remove(fullPath)
		}
		m.releaseReserved(reserved)
		reserved = 0
	}

	if !fileCreated {
		info, statErr := f.Stat()
		if statErr != nil {
			rollback()
			return currentBytes, fmt.Errorf("staging: stat part file: %w", statErr)
		}
		if info.Size() > currentBytes {
			if truncErr := f.Truncate(currentBytes); truncErr != nil {
				rollback()
				return currentBytes, fmt.Errorf("staging: truncate stale tail: %w", truncErr)
			}
		} else if info.Size() < currentBytes {
			rollback()
			return currentBytes, fmt.Errorf("staging: part file shorter than manifest offset (%d < %d)", info.Size(), currentBytes)
		}
		if _, seekErr := f.Seek(currentBytes, io.SeekStart); seekErr != nil {
			rollback()
			return currentBytes, fmt.Errorf("staging: seek part file: %w", seekErr)
		}
	}

	buf := make([]byte, chunkBufferSize)
	var written int64
	for {
		n, readErr := r.Read(buf)
		if n > 0 {
			if err := m.reserveQuota(int64(n)); err != nil {
				rollback()
				return currentBytes, err
			}
			reserved += int64(n)
			nw, writeErr := f.Write(buf[:n])
			if writeErr != nil || nw != n {
				rollback()
				if writeErr != nil {
					return currentBytes, fmt.Errorf("staging: write chunk: %w", writeErr)
				}
				return currentBytes, io.ErrShortWrite
			}
			written += int64(n)
		}
		if readErr == io.EOF {
			break
		}
		if readErr != nil {
			rollback()
			return currentBytes, fmt.Errorf("staging: read chunk: %w", readErr)
		}
	}

	if err := f.Sync(); err != nil {
		rollback()
		return currentBytes, fmt.Errorf("staging: sync part file: %w", err)
	}
	if err := f.Close(); err != nil {
		f = nil
		rollback()
		return currentBytes, fmt.Errorf("staging: close part file: %w", err)
	}
	f = nil

	newOffset := currentBytes + written
	updated := sess
	if part == protocol.UploadPartPrimary {
		updated.PrimaryFile = partFile
		updated.PrimaryReceivedBytes = newOffset
	} else {
		updated.CompanionFile = partFile
		updated.CompanionReceivedBytes = newOffset
	}
	updated.UpdatedAt = m.now().UTC()

	if err := m.writeManifestAtomic(uploadID, updated); err != nil {
		rollback()
		return currentBytes, err
	}

	m.mu.Lock()
	m.reservedBytes -= reserved
	m.sessionUsedBytes += written
	m.sessions[uploadID] = updated
	m.mu.Unlock()

	return newOffset, nil
}

func (m *Manager) writeManifestAtomic(uploadID string, mf sessionManifest) error {
	payload, err := json.Marshal(mf)
	if err != nil {
		return fmt.Errorf("staging: marshal manifest: %w", err)
	}

	tmpName := uploadID + manifestTempMarker + uuid.NewString()
	tmpPath := filepath.Join(m.dir, tmpName)
	manifestPath := filepath.Join(m.dir, uploadID+manifestExt)

	unmark := m.markInFlight(tmpName)
	defer unmark()

	tmpFile, err := os.OpenFile(tmpPath, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0o600)
	if err != nil {
		return fmt.Errorf("staging: create temp manifest: %w", err)
	}
	if _, err := tmpFile.Write(payload); err != nil {
		_ = tmpFile.Close()
		_ = os.Remove(tmpPath)
		return fmt.Errorf("staging: write temp manifest: %w", err)
	}
	if err := tmpFile.Sync(); err != nil {
		_ = tmpFile.Close()
		_ = os.Remove(tmpPath)
		return fmt.Errorf("staging: sync temp manifest: %w", err)
	}
	if err := tmpFile.Close(); err != nil {
		_ = os.Remove(tmpPath)
		return fmt.Errorf("staging: close temp manifest: %w", err)
	}
	if err := os.Rename(tmpPath, manifestPath); err != nil {
		_ = os.Remove(tmpPath)
		return fmt.Errorf("staging: rename manifest: %w", err)
	}
	return nil
}

// Status returns the current committed staging status for uploadID.
func (m *Manager) Status(uploadID string) (SessionStatus, error) {
	if err := protocol.ValidateUploadID(uploadID); err != nil {
		return SessionStatus{}, fmt.Errorf("staging: %w", err)
	}

	m.mu.Lock()
	sess, ok := m.sessions[uploadID]
	m.mu.Unlock()
	if !ok {
		return SessionStatus{}, ErrNotFound
	}

	status := SessionStatus{
		UploadID:               sess.UploadID,
		PrimaryReceivedBytes:   sess.PrimaryReceivedBytes,
		CompanionReceivedBytes: sess.CompanionReceivedBytes,
	}
	if sess.PrimaryFile != "" {
		status.PrimaryPath = filepath.Join(m.dir, sess.PrimaryFile)
	}
	if sess.CompanionFile != "" {
		status.CompanionPath = filepath.Join(m.dir, sess.CompanionFile)
	}
	return status, nil
}

// VerifySHA256 streams path and checks that its SHA-256 digest matches expectedHex.
func (m *Manager) VerifySHA256(path, expectedHex string) error {
	if err := protocol.ValidateSHA256Hex(expectedHex); err != nil {
		return fmt.Errorf("staging: invalid expected sha256: %w", err)
	}
	f, err := os.Open(path)
	if err != nil {
		return fmt.Errorf("staging: open file for checksum: %w", err)
	}
	defer f.Close()

	hasher := sha256.New()
	if _, err := io.Copy(hasher, f); err != nil {
		return fmt.Errorf("staging: hash file: %w", err)
	}
	actualHex := hex.EncodeToString(hasher.Sum(nil))
	if subtle.ConstantTimeCompare([]byte(actualHex), []byte(expectedHex)) != 1 {
		return fmt.Errorf("staging: sha256 mismatch: got %s, want %s", actualHex, expectedHex)
	}
	return nil
}

// Delete removes a staging session, its manifest, and its temporary files,
// releasing quota immediately. Deleting a missing session is a no-op.
func (m *Manager) Delete(uploadID string) error {
	if err := protocol.ValidateUploadID(uploadID); err != nil {
		return fmt.Errorf("staging: %w", err)
	}

	unlock := m.lockUpload(uploadID)
	defer unlock()

	m.mu.Lock()
	sess, ok := m.sessions[uploadID]
	if ok {
		delete(m.sessions, uploadID)
		m.sessionUsedBytes -= sess.PrimaryReceivedBytes + sess.CompanionReceivedBytes
	}
	m.mu.Unlock()

	var errs []error
	for _, name := range []string{uploadID + manifestExt, sess.PrimaryFile, sess.CompanionFile} {
		if name == "" {
			continue
		}
		if err := os.Remove(filepath.Join(m.dir, name)); err != nil && !errors.Is(err, os.ErrNotExist) {
			errs = append(errs, err)
		}
	}
	return errors.Join(errs...)
}

// CleanupOrphans deletes staging sessions and unreferenced temporary files
// older than maxAge relative to the manager clock.
func (m *Manager) CleanupOrphans(maxAge time.Duration) (int, error) {
	if maxAge <= 0 {
		maxAge = DefaultOrphanMaxAge
	}
	now := m.now().UTC()

	m.mu.Lock()
	var expiredIDs []string
	for id, sess := range m.sessions {
		if now.Sub(sess.UpdatedAt) > maxAge {
			expiredIDs = append(expiredIDs, id)
		}
	}
	m.mu.Unlock()

	var cleaned int
	var errs []error

	for _, id := range expiredIDs {
		unlock := m.lockUpload(id)
		m.mu.Lock()
		sess, ok := m.sessions[id]
		if !ok || now.Sub(sess.UpdatedAt) <= maxAge {
			m.mu.Unlock()
			unlock()
			continue
		}
		delete(m.sessions, id)
		m.sessionUsedBytes -= sess.PrimaryReceivedBytes + sess.CompanionReceivedBytes
		m.mu.Unlock()

		var removeErr error
		for _, name := range []string{id + manifestExt, sess.PrimaryFile, sess.CompanionFile} {
			if name == "" {
				continue
			}
			if err := os.Remove(filepath.Join(m.dir, name)); err != nil && !errors.Is(err, os.ErrNotExist) {
				removeErr = errors.Join(removeErr, err)
			}
		}
		unlock()

		if removeErr != nil {
			errs = append(errs, removeErr)
			continue
		}
		cleaned++
	}

	entries, err := os.ReadDir(m.dir)
	if err != nil {
		errs = append(errs, fmt.Errorf("staging: read dir during cleanup: %w", err))
		return cleaned, errors.Join(errs...)
	}

	for _, entry := range entries {
		if entry.IsDir() {
			continue
		}
		name := entry.Name()
		isPart := strings.HasSuffix(name, partExt)
		isTempManifest := strings.Contains(name, manifestTempMarker)
		if !isPart && !isTempManifest {
			continue
		}

		info, err := entry.Info()
		if err != nil {
			if !errors.Is(err, os.ErrNotExist) {
				errs = append(errs, err)
			}
			continue
		}
		if now.Sub(info.ModTime()) <= maxAge {
			continue
		}

		if m.isFileProtected(name) {
			continue
		}

		if err := os.Remove(filepath.Join(m.dir, name)); err != nil {
			if !errors.Is(err, os.ErrNotExist) {
				errs = append(errs, err)
			}
			continue
		}

		if isPart {
			m.mu.Lock()
			if sz, ok := m.orphanFiles[name]; ok {
				delete(m.orphanFiles, name)
				m.orphanUsedBytes -= sz
			}
			m.mu.Unlock()
		}
		cleaned++
	}

	return cleaned, errors.Join(errs...)
}

func (m *Manager) isFileProtected(name string) bool {
	m.mu.Lock()
	defer m.mu.Unlock()
	if _, ok := m.inFlightFiles[name]; ok {
		return true
	}
	for _, sess := range m.sessions {
		if sess.PrimaryFile == name || sess.CompanionFile == name {
			return true
		}
	}
	return false
}

// StartCleanupLoop starts a background goroutine that periodically runs
// CleanupOrphans until ctx is canceled.
func (m *Manager) StartCleanupLoop(ctx context.Context, interval, maxAge time.Duration) {
	if ctx == nil || ctx.Err() != nil {
		return
	}
	if interval <= 0 {
		interval = DefaultCleanupInterval
	}
	if maxAge <= 0 {
		maxAge = DefaultOrphanMaxAge
	}

	go func() {
		ticker := time.NewTicker(interval)
		defer ticker.Stop()
		for {
			select {
			case <-ctx.Done():
				return
			case <-ticker.C:
				_, _ = m.CleanupOrphans(maxAge)
			}
		}
	}()
}
