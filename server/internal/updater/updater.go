// Package updater performs zero-cloud, HTTPS-only update checks against
// GitHub Releases using only the Go standard library.
package updater

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"regexp"
	"strconv"
	"strings"
	"time"
)

const (
	// DefaultReleaseAPIURL is the GitHub Releases API endpoint for the latest release.
	DefaultReleaseAPIURL = "https://api.github.com/repos/badships/photosend/releases/latest"
	// DefaultReleasePageURL is the canonical fallback release page URL.
	DefaultReleasePageURL = "https://github.com/badships/photosend/releases/latest"
	// DefaultHTTPTimeout is the default timeout applied to update-check requests.
	DefaultHTTPTimeout = 8 * time.Second
	// MaxResponseBytes is the maximum accepted HTTP response body size (1 MiB).
	MaxResponseBytes = 1 << 20
	// CheckInterval is the recommended minimum interval between automatic checks.
	CheckInterval = 24 * time.Hour

	githubAcceptHeader     = "application/vnd.github+json"
	defaultSummaryMaxRunes = 160
	maxRedirects           = 10
)

// SemVer represents a parsed Semantic Versioning 2.0.0 version.
type SemVer struct {
	Major      int
	Minor      int
	Patch      int
	PreRelease []string
	Build      string
}

// String formats v as MAJOR.MINOR.PATCH with optional pre-release and build metadata.
func (v SemVer) String() string {
	var b strings.Builder
	fmt.Fprintf(&b, "%d.%d.%d", v.Major, v.Minor, v.Patch)
	if len(v.PreRelease) > 0 {
		b.WriteByte('-')
		b.WriteString(strings.Join(v.PreRelease, "."))
	}
	if v.Build != "" {
		b.WriteByte('+')
		b.WriteString(v.Build)
	}
	return b.String()
}

// NormalizeVersion trims surrounding whitespace and strips a single optional leading "v" or "V".
func NormalizeVersion(raw string) string {
	s := strings.TrimSpace(raw)
	if len(s) > 0 && (s[0] == 'v' || s[0] == 'V') {
		return s[1:]
	}
	return s
}

// ParseSemVer parses a SemVer 2.0.0 string with an optional single leading "v" or "V".
func ParseSemVer(raw string) (SemVer, error) {
	s := NormalizeVersion(raw)
	if s == "" {
		return SemVer{}, errors.New("updater: empty version string")
	}

	var build string
	if idx := strings.IndexByte(s, '+'); idx >= 0 {
		build = s[idx+1:]
		s = s[:idx]
		if build == "" {
			return SemVer{}, fmt.Errorf("updater: empty build metadata in %q", raw)
		}
		if strings.ContainsRune(build, '+') {
			return SemVer{}, fmt.Errorf("updater: multiple build metadata separators in %q", raw)
		}
		for _, part := range strings.Split(build, ".") {
			if !isValidIdent(part) {
				return SemVer{}, fmt.Errorf("updater: invalid build identifier %q in %q", part, raw)
			}
		}
	}

	var preRelease []string
	if idx := strings.IndexByte(s, '-'); idx >= 0 {
		pre := s[idx+1:]
		s = s[:idx]
		if pre == "" {
			return SemVer{}, fmt.Errorf("updater: empty pre-release in %q", raw)
		}
		parts := strings.Split(pre, ".")
		for _, part := range parts {
			if !isValidIdent(part) {
				return SemVer{}, fmt.Errorf("updater: invalid pre-release identifier %q in %q", part, raw)
			}
			if isAllDigits(part) && len(part) > 1 && part[0] == '0' {
				return SemVer{}, fmt.Errorf("updater: leading zero in numeric pre-release identifier %q", part)
			}
		}
		preRelease = parts
	}

	coreParts := strings.Split(s, ".")
	if len(coreParts) != 3 {
		return SemVer{}, fmt.Errorf("updater: version %q must have MAJOR.MINOR.PATCH", raw)
	}

	nums := [3]int{}
	for i, part := range coreParts {
		if !isAllDigits(part) {
			return SemVer{}, fmt.Errorf("updater: invalid numeric component %q in %q", part, raw)
		}
		if len(part) > 1 && part[0] == '0' {
			return SemVer{}, fmt.Errorf("updater: leading zero in version component %q in %q", part, raw)
		}
		n, err := strconv.Atoi(part)
		if err != nil {
			return SemVer{}, fmt.Errorf("updater: version component %q out of range in %q", part, raw)
		}
		nums[i] = n
	}

	return SemVer{
		Major:      nums[0],
		Minor:      nums[1],
		Patch:      nums[2],
		PreRelease: preRelease,
		Build:      build,
	}, nil
}

// CompareSemVer compares two SemVer values according to SemVer 2.0.0 precedence.
// It returns -1 if a < b, 0 if a == b, and 1 if a > b. Build metadata is ignored.
func CompareSemVer(a, b SemVer) int {
	if cmp := compareInt(a.Major, b.Major); cmp != 0 {
		return cmp
	}
	if cmp := compareInt(a.Minor, b.Minor); cmp != 0 {
		return cmp
	}
	if cmp := compareInt(a.Patch, b.Patch); cmp != 0 {
		return cmp
	}

	aPre, bPre := len(a.PreRelease) > 0, len(b.PreRelease) > 0
	switch {
	case !aPre && !bPre:
		return 0
	case !aPre && bPre:
		return 1
	case aPre && !bPre:
		return -1
	}

	minLen := len(a.PreRelease)
	if len(b.PreRelease) < minLen {
		minLen = len(b.PreRelease)
	}
	for i := 0; i < minLen; i++ {
		pa, pb := a.PreRelease[i], b.PreRelease[i]
		if pa == pb {
			continue
		}
		aNum, bNum := isAllDigits(pa), isAllDigits(pb)
		switch {
		case aNum && bNum:
			if cmp := compareNumericIdent(pa, pb); cmp != 0 {
				return cmp
			}
		case aNum && !bNum:
			return -1
		case !aNum && bNum:
			return 1
		default:
			if pa < pb {
				return -1
			}
			return 1
		}
	}
	return compareInt(len(a.PreRelease), len(b.PreRelease))
}

func compareInt(a, b int) int {
	switch {
	case a < b:
		return -1
	case a > b:
		return 1
	default:
		return 0
	}
}

func compareNumericIdent(a, b string) int {
	a = strings.TrimLeft(a, "0")
	b = strings.TrimLeft(b, "0")
	if cmp := compareInt(len(a), len(b)); cmp != 0 {
		return cmp
	}
	switch {
	case a < b:
		return -1
	case a > b:
		return 1
	default:
		return 0
	}
}

func isAllDigits(s string) bool {
	if s == "" {
		return false
	}
	for i := 0; i < len(s); i++ {
		if s[i] < '0' || s[i] > '9' {
			return false
		}
	}
	return true
}

func isValidIdent(s string) bool {
	if s == "" {
		return false
	}
	for i := 0; i < len(s); i++ {
		c := s[i]
		isDigit := c >= '0' && c <= '9'
		isUpper := c >= 'A' && c <= 'Z'
		isLower := c >= 'a' && c <= 'z'
		if !isDigit && !isUpper && !isLower && c != '-' {
			return false
		}
	}
	return true
}

// ValidateReleaseURL verifies that raw is an HTTPS URL with no userinfo,
// no non-standard port, no path traversal, and an allowlisted host and path prefix.
func ValidateReleaseURL(raw string) (string, error) {
	s := strings.TrimSpace(raw)
	if s == "" {
		return "", errors.New("updater: empty release URL")
	}
	if hasControlOrBackslash(s) {
		return "", errors.New("updater: release URL contains disallowed characters")
	}

	u, err := url.Parse(s)
	if err != nil {
		return "", fmt.Errorf("updater: invalid release URL: %w", err)
	}
	if !strings.EqualFold(u.Scheme, "https") {
		return "", errors.New("updater: release URL must use https")
	}
	if u.Opaque != "" {
		return "", errors.New("updater: release URL must not be opaque")
	}
	if u.User != nil {
		return "", errors.New("updater: release URL must not contain userinfo")
	}
	if strings.HasSuffix(u.Host, ":") {
		return "", errors.New("updater: release URL must not contain an empty port")
	}
	port := u.Port()
	if port != "" && port != "443" {
		return "", fmt.Errorf("updater: release URL port %q is not allowed", port)
	}

	host := strings.ToLower(u.Hostname())
	if host == "" {
		return "", errors.New("updater: release URL must contain a host")
	}

	escapedLower := strings.ToLower(u.EscapedPath())
	if strings.Contains(escapedLower, "%2e") ||
		strings.Contains(escapedLower, "%2f") ||
		strings.Contains(escapedLower, "%5c") {
		return "", errors.New("updater: release URL contains encoded path traversal or separator")
	}
	if hasTraversalSegment(u.Path) || (u.RawPath != "" && hasTraversalSegment(u.RawPath)) {
		return "", errors.New("updater: release URL contains path traversal segment")
	}

	if !isAllowedReleaseTarget(host, u.Path) {
		return "", fmt.Errorf("updater: release URL host/path is not allowlisted: %s%s", host, u.Path)
	}

	u.Scheme = "https"
	u.Host = host
	return u.String(), nil
}

// SanitizeReleaseURL validates raw and falls back to DefaultReleasePageURL on any error.
func SanitizeReleaseURL(raw string) string {
	validated, err := ValidateReleaseURL(raw)
	if err != nil {
		return DefaultReleasePageURL
	}
	return validated
}

func hasControlOrBackslash(s string) bool {
	for i := 0; i < len(s); i++ {
		c := s[i]
		if c < 0x20 || c == 0x7f || c == '\\' {
			return true
		}
	}
	return false
}

func hasTraversalSegment(p string) bool {
	if strings.ContainsRune(p, '\\') {
		return true
	}
	for _, seg := range strings.Split(p, "/") {
		if seg == ".." || seg == "." {
			return true
		}
	}
	return false
}

func isAllowedReleaseTarget(host, path string) bool {
	switch host {
	case "github.com":
		return path == "/badships/photosend" || strings.HasPrefix(path, "/badships/photosend/")
	case "badships.com":
		return path == "/photosend" || strings.HasPrefix(path, "/photosend/")
	default:
		return false
	}
}

var (
	reHTMLComment   = regexp.MustCompile(`(?s)<!--.*?-->`)
	reHTMLTag       = regexp.MustCompile(`<[^>]+>`)
	reMarkdownImage = regexp.MustCompile(`!\[[^\]]*\]\([^)]*\)`)
	reMarkdownLink  = regexp.MustCompile(`\[([^\]]+)\]\([^)]*\)`)
	reHeadingPrefix = regexp.MustCompile(`^#{1,6}\s+`)
	reBlockquote    = regexp.MustCompile(`^(?:>\s*)+`)
	reListPrefix    = regexp.MustCompile(`^(?:[-*+]|\d+[.)])\s+`)
	reTaskPrefix    = regexp.MustCompile(`^\[[ xX]\]\s+`)
	reHRule         = regexp.MustCompile(`^(?:-\s*){3,}$|^(?:\*\s*){3,}$|^(?:_\s*){3,}$`)
	reBold          = regexp.MustCompile(`\*\*([^*]+)\*\*|__([^_]+)__`)
	reStrike        = regexp.MustCompile(`~~([^~]+)~~`)
	reItalicStar    = regexp.MustCompile(`\*([^*\n]+)\*`)
)

// SummarizeReleaseNotes strips common Markdown noise from body and truncates
// the result to at most maxRunes Unicode code points.
func SummarizeReleaseNotes(body string, maxRunes int) string {
	if maxRunes <= 0 {
		return ""
	}
	s := strings.ReplaceAll(body, "\r\n", "\n")
	s = strings.ReplaceAll(s, "\r", "\n")
	s = reHTMLComment.ReplaceAllString(s, " ")
	s = stripFencedCodeBlocks(s)
	s = reMarkdownImage.ReplaceAllString(s, " ")

	lines := strings.Split(s, "\n")
	cleaned := make([]string, 0, len(lines))
	for _, line := range lines {
		line = strings.TrimSpace(line)
		if line == "" || reHRule.MatchString(line) {
			continue
		}
		line = reBlockquote.ReplaceAllString(line, "")
		line = reHeadingPrefix.ReplaceAllString(line, "")
		line = reListPrefix.ReplaceAllString(line, "")
		line = reTaskPrefix.ReplaceAllString(line, "")
		line = reMarkdownLink.ReplaceAllString(line, "$1")
		line = reHTMLTag.ReplaceAllString(line, " ")
		line = reBold.ReplaceAllString(line, "$1$2")
		line = reStrike.ReplaceAllString(line, "$1")
		line = reItalicStar.ReplaceAllString(line, "$1")
		line = strings.ReplaceAll(line, "`", "")
		line = strings.Join(strings.Fields(line), " ")
		if line != "" {
			cleaned = append(cleaned, line)
		}
	}

	if len(cleaned) == 0 {
		return ""
	}
	joined := strings.Join(cleaned, " · ")
	runes := []rune(joined)
	if len(runes) <= maxRunes {
		return joined
	}
	if maxRunes == 1 {
		return "…"
	}
	return strings.TrimSpace(string(runes[:maxRunes-1])) + "…"
}

func stripFencedCodeBlocks(s string) string {
	lines := strings.Split(s, "\n")
	out := make([]string, 0, len(lines))
	var fenceChar byte
	fenceLen := 0
	for _, line := range lines {
		trimmed := strings.TrimLeft(line, " \t")
		if fenceLen == 0 {
			if ch, n := parseFencePrefix(trimmed); n >= 3 {
				fenceChar = ch
				fenceLen = n
				continue
			}
			out = append(out, line)
			continue
		}
		if ch, n := parseFencePrefix(trimmed); ch == fenceChar && n >= fenceLen {
			rest := strings.TrimSpace(trimmed[n:])
			if rest == "" {
				fenceChar = 0
				fenceLen = 0
			}
		}
	}
	return strings.Join(out, "\n")
}

func parseFencePrefix(s string) (byte, int) {
	if len(s) == 0 || (s[0] != '`' && s[0] != '~') {
		return 0, 0
	}
	ch := s[0]
	n := 0
	for n < len(s) && s[n] == ch {
		n++
	}
	return ch, n
}

// Result contains the outcome of a single release check.
type Result struct {
	HasUpdate      bool
	CurrentVersion string
	LatestVersion  string
	ReleaseURL     string
	Summary        string
}

// Checker fetches the latest GitHub release metadata over HTTPS and compares it
// against the running application version.
type Checker struct {
	Endpoint  string
	Client    *http.Client
	UserAgent string
}

// NewChecker returns a Checker configured with the default GitHub Releases API
// endpoint, an 8-second timeout, and HTTPS-only redirect enforcement.
func NewChecker() *Checker {
	return &Checker{
		Endpoint: DefaultReleaseAPIURL,
		Client: &http.Client{
			Timeout:       DefaultHTTPTimeout,
			CheckRedirect: enforceHTTPSRedirect(nil),
		},
	}
}

type githubRelease struct {
	TagName    string `json:"tag_name"`
	Draft      bool   `json:"draft"`
	Prerelease bool   `json:"prerelease"`
	HTMLURL    string `json:"html_url"`
	Body       string `json:"body"`
}

// Check queries the configured HTTPS endpoint and determines whether a newer
// stable release is available relative to currentVersion.
func (c *Checker) Check(ctx context.Context, currentVersion string) (Result, error) {
	if c == nil {
		return Result{}, errors.New("updater: nil checker")
	}
	if ctx == nil {
		ctx = context.Background()
	}

	currentVer, err := ParseSemVer(currentVersion)
	if err != nil {
		return Result{}, fmt.Errorf("updater: invalid current version: %w", err)
	}
	normCurrent := NormalizeVersion(currentVersion)

	endpoint := strings.TrimSpace(c.Endpoint)
	if endpoint == "" {
		endpoint = DefaultReleaseAPIURL
	}
	if err := validateEndpointURL(endpoint); err != nil {
		return Result{}, err
	}

	client := cloneClientWithHTTPSRedirect(c.Client)

	req, err := http.NewRequestWithContext(ctx, http.MethodGet, endpoint, nil)
	if err != nil {
		return Result{}, fmt.Errorf("updater: create request: %w", err)
	}

	userAgent := strings.TrimSpace(c.UserAgent)
	if userAgent == "" {
		userAgent = "PhotoSend/" + normCurrent
	}
	req.Header.Set("User-Agent", userAgent)
	req.Header.Set("Accept", githubAcceptHeader)

	resp, err := client.Do(req)
	if err != nil {
		return Result{}, fmt.Errorf("updater: request failed: %w", err)
	}
	defer resp.Body.Close()

	if resp.StatusCode != http.StatusOK {
		return Result{}, fmt.Errorf("updater: unexpected HTTP status %d", resp.StatusCode)
	}
	if resp.ContentLength > MaxResponseBytes {
		return Result{}, fmt.Errorf("updater: response body exceeds %d bytes", MaxResponseBytes)
	}

	data, err := io.ReadAll(io.LimitReader(resp.Body, MaxResponseBytes+1))
	if err != nil {
		return Result{}, fmt.Errorf("updater: read response: %w", err)
	}
	if len(data) > MaxResponseBytes {
		return Result{}, fmt.Errorf("updater: response body exceeds %d bytes", MaxResponseBytes)
	}

	var rel githubRelease
	if err := json.Unmarshal(data, &rel); err != nil {
		return Result{}, fmt.Errorf("updater: decode release JSON: %w", err)
	}

	latestVer, err := ParseSemVer(rel.TagName)
	if err != nil {
		return Result{}, fmt.Errorf("updater: invalid release tag_name: %w", err)
	}
	normLatest := NormalizeVersion(rel.TagName)
	releaseURL := SanitizeReleaseURL(rel.HTMLURL)

	if rel.Draft || rel.Prerelease || len(latestVer.PreRelease) > 0 {
		return Result{
			HasUpdate:      false,
			CurrentVersion: normCurrent,
			LatestVersion:  normLatest,
			ReleaseURL:     releaseURL,
		}, nil
	}

	hasUpdate := CompareSemVer(latestVer, currentVer) > 0
	summary := ""
	if hasUpdate {
		summary = SummarizeReleaseNotes(rel.Body, defaultSummaryMaxRunes)
	}

	return Result{
		HasUpdate:      hasUpdate,
		CurrentVersion: normCurrent,
		LatestVersion:  normLatest,
		ReleaseURL:     releaseURL,
		Summary:        summary,
	}, nil
}

func validateEndpointURL(raw string) error {
	if hasControlOrBackslash(raw) {
		return errors.New("updater: endpoint URL contains disallowed characters")
	}
	u, err := url.Parse(raw)
	if err != nil {
		return fmt.Errorf("updater: invalid endpoint URL: %w", err)
	}
	if !strings.EqualFold(u.Scheme, "https") {
		return errors.New("updater: endpoint must use https")
	}
	if u.Opaque != "" {
		return errors.New("updater: endpoint must not be opaque")
	}
	if u.User != nil {
		return errors.New("updater: endpoint must not contain userinfo")
	}
	if u.Hostname() == "" {
		return errors.New("updater: endpoint must contain a host")
	}
	return nil
}

func cloneClientWithHTTPSRedirect(base *http.Client) *http.Client {
	if base == nil {
		return &http.Client{
			Timeout:       DefaultHTTPTimeout,
			CheckRedirect: enforceHTTPSRedirect(nil),
		}
	}
	cloned := *base
	cloned.CheckRedirect = enforceHTTPSRedirect(base.CheckRedirect)
	return &cloned
}

func enforceHTTPSRedirect(prev func(req *http.Request, via []*http.Request) error) func(req *http.Request, via []*http.Request) error {
	return func(req *http.Request, via []*http.Request) error {
		if req.URL == nil || !strings.EqualFold(req.URL.Scheme, "https") || req.URL.Opaque != "" || req.URL.User != nil || req.URL.Hostname() == "" {
			return errors.New("updater: redirect target must use https")
		}
		if prev != nil {
			return prev(req, via)
		}
		if len(via) >= maxRedirects {
			return fmt.Errorf("updater: stopped after %d redirects", maxRedirects)
		}
		return nil
	}
}
