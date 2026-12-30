package updater

import (
	"context"
	"fmt"
	"net/http"
	"net/http/httptest"
	"reflect"
	"strings"
	"testing"
	"time"
	"unicode/utf8"
)

func TestDefaults(t *testing.T) {
	if DefaultReleaseAPIURL != "https://api.github.com/repos/badships/photosend/releases/latest" {
		t.Fatalf("unexpected DefaultReleaseAPIURL: %q", DefaultReleaseAPIURL)
	}
	if DefaultReleasePageURL != "https://github.com/badships/photosend/releases/latest" {
		t.Fatalf("unexpected DefaultReleasePageURL: %q", DefaultReleasePageURL)
	}
	if DefaultHTTPTimeout != 8*time.Second {
		t.Fatalf("unexpected DefaultHTTPTimeout: %v", DefaultHTTPTimeout)
	}
	if MaxResponseBytes != 1<<20 {
		t.Fatalf("unexpected MaxResponseBytes: %d", MaxResponseBytes)
	}
	if CheckInterval != 24*time.Hour {
		t.Fatalf("unexpected CheckInterval: %v", CheckInterval)
	}

	c := NewChecker()
	if c.Endpoint != DefaultReleaseAPIURL {
		t.Fatalf("unexpected checker endpoint: %q", c.Endpoint)
	}
	if c.Client == nil || c.Client.Timeout != DefaultHTTPTimeout {
		t.Fatalf("unexpected checker client timeout: %+v", c.Client)
	}
}

func TestNormalizeVersion(t *testing.T) {
	cases := []struct {
		in   string
		want string
	}{
		{"", ""},
		{"   ", ""},
		{"0.2.0", "0.2.0"},
		{"v0.2.0", "0.2.0"},
		{"V1.2.3", "1.2.3"},
		{"  v0.2.0-rc.1+build.4  ", "0.2.0-rc.1+build.4"},
		{"vv0.2.0", "v0.2.0"},
	}
	for _, tc := range cases {
		if got := NormalizeVersion(tc.in); got != tc.want {
			t.Errorf("NormalizeVersion(%q) = %q, want %q", tc.in, got, tc.want)
		}
	}
}

func TestParseSemVerValid(t *testing.T) {
	cases := []struct {
		in      string
		want    SemVer
		wantStr string
	}{
		{
			in:      "0.0.0",
			want:    SemVer{Major: 0, Minor: 0, Patch: 0},
			wantStr: "0.0.0",
		},
		{
			in:      "v0.2.0",
			want:    SemVer{Major: 0, Minor: 2, Patch: 0},
			wantStr: "0.2.0",
		},
		{
			in:      "  V1.2.3-alpha.1+build.42  ",
			want:    SemVer{Major: 1, Minor: 2, Patch: 3, PreRelease: []string{"alpha", "1"}, Build: "build.42"},
			wantStr: "1.2.3-alpha.1+build.42",
		},
		{
			in:      "1.0.0-0a.alpha-2+001.meta",
			want:    SemVer{Major: 1, Minor: 0, Patch: 0, PreRelease: []string{"0a", "alpha-2"}, Build: "001.meta"},
			wantStr: "1.0.0-0a.alpha-2+001.meta",
		},
		{
			in:      "2.3.4-0",
			want:    SemVer{Major: 2, Minor: 3, Patch: 4, PreRelease: []string{"0"}},
			wantStr: "2.3.4-0",
		},
	}
	for _, tc := range cases {
		got, err := ParseSemVer(tc.in)
		if err != nil {
			t.Fatalf("ParseSemVer(%q) unexpected error: %v", tc.in, err)
		}
		if !reflect.DeepEqual(got, tc.want) {
			t.Errorf("ParseSemVer(%q) = %+v, want %+v", tc.in, got, tc.want)
		}
		if got.String() != tc.wantStr {
			t.Errorf("SemVer(%q).String() = %q, want %q", tc.in, got.String(), tc.wantStr)
		}
	}
}

func TestParseSemVerInvalid(t *testing.T) {
	invalids := []string{
		"",
		"   ",
		"v",
		"vv1.0.0",
		"1",
		"1.2",
		"1.2.3.4",
		"01.2.3",
		"1.02.3",
		"1.2.03",
		"-1.2.3",
		"1.-2.3",
		"1.2.-3",
		"1.2.3-",
		"1.2.3+",
		"1.2.3-+",
		"1.2.3-alpha..1",
		"1.2.3-01",
		"1.2.3-00",
		"1.2.3+build..1",
		"1.2.3+a+b",
		"1.2.3-alpha_1",
		"1.2.3+build_1",
		"1.2.a",
		"1. 2.3",
		"1.2.3-alpha beta",
		"999999999999999999999999.0.0",
	}
	for _, raw := range invalids {
		if got, err := ParseSemVer(raw); err == nil {
			t.Errorf("ParseSemVer(%q) succeeded with %+v, want error", raw, got)
		}
	}
}

func TestCompareSemVer(t *testing.T) {
	// SemVer 2.0.0 Section 11 precedence chain.
	ordered := []string{
		"0.1.0",
		"0.2.0",
		"1.0.0-1",
		"1.0.0-2",
		"1.0.0-10",
		"1.0.0-999999999999999999999999998",
		"1.0.0-999999999999999999999999999",
		"1.0.0-alpha",
		"1.0.0-alpha.1",
		"1.0.0-alpha.beta",
		"1.0.0-beta",
		"1.0.0-beta.2",
		"1.0.0-beta.11",
		"1.0.0-rc.1",
		"1.0.0",
		"1.0.1",
		"1.1.0",
		"2.0.0",
	}
	parsed := make([]SemVer, len(ordered))
	for i, s := range ordered {
		v, err := ParseSemVer(s)
		if err != nil {
			t.Fatalf("ParseSemVer(%q) failed: %v", s, err)
		}
		parsed[i] = v
	}

	for i := range parsed {
		if got := CompareSemVer(parsed[i], parsed[i]); got != 0 {
			t.Errorf("CompareSemVer(%s, %s) = %d, want 0", ordered[i], ordered[i], got)
		}
		for j := i + 1; j < len(parsed); j++ {
			if got := CompareSemVer(parsed[i], parsed[j]); got != -1 {
				t.Errorf("CompareSemVer(%s, %s) = %d, want -1", ordered[i], ordered[j], got)
			}
			if got := CompareSemVer(parsed[j], parsed[i]); got != 1 {
				t.Errorf("CompareSemVer(%s, %s) = %d, want 1", ordered[j], ordered[i], got)
			}
		}
	}

	a, _ := ParseSemVer("1.2.3+build.1")
	b, _ := ParseSemVer("1.2.3+build.2")
	if got := CompareSemVer(a, b); got != 0 {
		t.Errorf("CompareSemVer build metadata ignored = %d, want 0", got)
	}
	pa, _ := ParseSemVer("1.2.3-alpha.1+001")
	pb, _ := ParseSemVer("1.2.3-alpha.1+002")
	if got := CompareSemVer(pa, pb); got != 0 {
		t.Errorf("CompareSemVer prerelease build metadata ignored = %d, want 0", got)
	}
}

func TestValidateAndSanitizeReleaseURL(t *testing.T) {
	valid := []struct {
		in   string
		want string
	}{
		{"https://github.com/badships/photosend", "https://github.com/badships/photosend"},
		{"https://github.com/badships/photosend/", "https://github.com/badships/photosend/"},
		{"https://github.com/badships/photosend/releases/latest", "https://github.com/badships/photosend/releases/latest"},
		{"https://github.com/badships/photosend/releases/tag/v0.2.0", "https://github.com/badships/photosend/releases/tag/v0.2.0"},
		{"https://github.com:443/badships/photosend/releases/latest", "https://github.com/badships/photosend/releases/latest"},
		{"HTTPS://GITHUB.COM/badships/photosend/releases/tag/v0.2.0?src=app#notes", "https://github.com/badships/photosend/releases/tag/v0.2.0?src=app#notes"},
		{"https://badships.com/photosend", "https://badships.com/photosend"},
		{"https://badships.com/photosend/", "https://badships.com/photosend/"},
		{"https://badships.com/photosend/download/v0.2.0", "https://badships.com/photosend/download/v0.2.0"},
	}
	for _, tc := range valid {
		got, err := ValidateReleaseURL(tc.in)
		if err != nil {
			t.Errorf("ValidateReleaseURL(%q) unexpected error: %v", tc.in, err)
			continue
		}
		if got != tc.want {
			t.Errorf("ValidateReleaseURL(%q) = %q, want %q", tc.in, got, tc.want)
		}
		if sgot := SanitizeReleaseURL(tc.in); sgot != tc.want {
			t.Errorf("SanitizeReleaseURL(%q) = %q, want %q", tc.in, sgot, tc.want)
		}
	}

	invalid := []string{
		"",
		"   ",
		"http://github.com/badships/photosend/releases/latest",
		"javascript:alert(1)",
		"file:///etc/passwd",
		"https:github.com/badships/photosend",
		"https://user:pass@github.com/badships/photosend/releases/latest",
		"https://user@github.com/badships/photosend/releases/latest",
		"https://@github.com/badships/photosend/releases/latest",
		"https://github.com:8443/badships/photosend/releases/latest",
		"https://github.com:/badships/photosend/releases/latest",
		"https://github.com/badships/photosend2",
		"https://github.com/badships/other",
		"https://github.com/badships/photosend/../other",
		"https://github.com/badships/photosend/./releases",
		"https://github.com/badships/photosend/%2e%2e/other",
		"https://github.com/badships/photosend/%2E%2E/other",
		"https://github.com/badships/photosend/releases/%2f../evil",
		`https://github.com/badships/photosend\..\other`,
		"https://github.com/Badships/PhotoSend",
		"https://badships.com/photosend-beta",
		"https://badships.com/photosend/../admin",
		"https://badships.com/",
		"https://evil.com/badships/photosend",
		"https://evil-github.com/badships/photosend",
		"https://sub.github.com/badships/photosend",
		"https://github.com.evil.com/badships/photosend",
		"https://api.github.com/repos/badships/photosend/releases/latest",
		"https://github.com/badships/photosend/releases\x00latest",
		"https://github.com/badships/photosend/releases\nlatest",
	}
	for _, raw := range invalid {
		if got, err := ValidateReleaseURL(raw); err == nil {
			t.Errorf("ValidateReleaseURL(%q) succeeded with %q, want error", raw, got)
		}
		if got := SanitizeReleaseURL(raw); got != DefaultReleasePageURL {
			t.Errorf("SanitizeReleaseURL(%q) = %q, want fallback %q", raw, got, DefaultReleasePageURL)
		}
	}
}

func TestSummarizeReleaseNotes(t *testing.T) {
	raw := strings.Join([]string{
		"## 更新内容",
		"<!-- internal comment -->",
		"![badge](https://badships.com/photosend/badge.svg)",
		"- **新增** Tailscale 自动探测",
		"- 修复 `macOS` *偶发* 崩溃 ([PR #12](https://github.com/badships/photosend/pull/12))",
		"---",
		"```go",
		"fmt.Println(\"should be stripped\")",
		"```",
		"> 详情见官网",
		"1. 优化界面",
	}, "\n")

	got := SummarizeReleaseNotes(raw, 200)
	for _, noise := range []string{"##", "<!--", "![badge]", "**", "`", "PR #12](", "```", "should be stripped", "---", ">"} {
		if strings.Contains(got, noise) {
			t.Errorf("SummarizeReleaseNotes leaked markdown noise %q in %q", noise, got)
		}
	}
	for _, keep := range []string{"更新内容", "新增 Tailscale 自动探测", "修复 macOS 偶发 崩溃", "PR #12", "详情见官网", "优化界面"} {
		if !strings.Contains(got, keep) {
			t.Errorf("SummarizeReleaseNotes missing expected text %q in %q", keep, got)
		}
	}

	// Rune-safe truncation on CJK content.
	trunc := SummarizeReleaseNotes("这是一段非常长的中文更新说明，用来测试截断边界是否严格按字符执行。", 12)
	if !strings.HasSuffix(trunc, "…") {
		t.Errorf("expected ellipsis suffix in %q", trunc)
	}
	if n := utf8.RuneCountInString(trunc); n > 12 {
		t.Errorf("rune count %d exceeds limit 12: %q", n, trunc)
	}
	if !utf8.ValidString(trunc) {
		t.Errorf("truncated string is not valid UTF-8: %q", trunc)
	}

	if got := SummarizeReleaseNotes("hello", 0); got != "" {
		t.Errorf("expected empty summary for maxRunes=0, got %q", got)
	}
	if got := SummarizeReleaseNotes("   \n---\n", 50); got != "" {
		t.Errorf("expected empty summary for noise-only notes, got %q", got)
	}
	if got := SummarizeReleaseNotes("hello", 1); got != "…" {
		t.Errorf("expected single ellipsis for maxRunes=1, got %q", got)
	}
}

func TestCheckerUpdateAvailableAndHeaders(t *testing.T) {
	var gotUA, gotAccept, gotMethod string
	srv := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		gotMethod = r.Method
		gotUA = r.Header.Get("User-Agent")
		gotAccept = r.Header.Get("Accept")
		w.Header().Set("Content-Type", "application/json")
		fmt.Fprint(w, `{
			"tag_name": "v0.3.0",
			"draft": false,
			"prerelease": false,
			"html_url": "https://github.com/badships/photosend/releases/tag/v0.3.0",
			"body": "### Highlights\n- **Faster** LAN sync\n- Fixed crash"
		}`)
	}))
	defer srv.Close()

	c := &Checker{
		Endpoint: srv.URL,
		Client:   srv.Client(),
	}
	res, err := c.Check(context.Background(), "v0.2.0")
	if err != nil {
		t.Fatalf("Check returned error: %v", err)
	}
	if gotMethod != http.MethodGet {
		t.Errorf("method = %q, want GET", gotMethod)
	}
	if gotUA != "PhotoSend/0.2.0" {
		t.Errorf("User-Agent = %q, want PhotoSend/0.2.0", gotUA)
	}
	if gotAccept != "application/vnd.github+json" {
		t.Errorf("Accept = %q, want application/vnd.github+json", gotAccept)
	}
	if !res.HasUpdate {
		t.Fatalf("expected HasUpdate=true, got %+v", res)
	}
	if res.CurrentVersion != "0.2.0" || res.LatestVersion != "0.3.0" {
		t.Errorf("unexpected versions: %+v", res)
	}
	if res.ReleaseURL != "https://github.com/badships/photosend/releases/tag/v0.3.0" {
		t.Errorf("unexpected ReleaseURL: %q", res.ReleaseURL)
	}
	if !strings.Contains(res.Summary, "Faster LAN sync") {
		t.Errorf("unexpected Summary: %q", res.Summary)
	}
}

func TestCheckerNoUpdateStates(t *testing.T) {
	cases := []struct {
		name    string
		current string
		payload string
	}{
		{
			name:    "same version",
			current: "0.2.0",
			payload: `{"tag_name":"v0.2.0","draft":false,"prerelease":false,"html_url":"https://github.com/badships/photosend/releases/tag/v0.2.0"}`,
		},
		{
			name:    "older release",
			current: "0.3.0",
			payload: `{"tag_name":"v0.2.0","draft":false,"prerelease":false,"html_url":"https://github.com/badships/photosend/releases/tag/v0.2.0"}`,
		},
		{
			name:    "draft release",
			current: "0.2.0",
			payload: `{"tag_name":"v0.9.0","draft":true,"prerelease":false,"html_url":"https://github.com/badships/photosend/releases/tag/v0.9.0","body":"secret draft"}`,
		},
		{
			name:    "prerelease flag",
			current: "0.2.0",
			payload: `{"tag_name":"v0.9.0","draft":false,"prerelease":true,"html_url":"https://github.com/badships/photosend/releases/tag/v0.9.0","body":"beta"}`,
		},
		{
			name:    "prerelease tag suffix",
			current: "0.2.0",
			payload: `{"tag_name":"v0.9.0-rc.1","draft":false,"prerelease":false,"html_url":"https://github.com/badships/photosend/releases/tag/v0.9.0-rc.1","body":"rc"}`,
		},
		{
			name:    "untrusted html_url falls back",
			current: "0.2.0",
			payload: `{"tag_name":"v0.3.0","draft":false,"prerelease":false,"html_url":"https://evil.com/badships/photosend/releases/tag/v0.3.0"}`,
		},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			srv := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				fmt.Fprint(w, tc.payload)
			}))
			defer srv.Close()

			c := &Checker{Endpoint: srv.URL, Client: srv.Client()}
			res, err := c.Check(context.Background(), tc.current)
			if err != nil {
				t.Fatalf("Check returned error: %v", err)
			}
			if tc.name == "untrusted html_url falls back" {
				if !res.HasUpdate || res.ReleaseURL != DefaultReleasePageURL {
					t.Fatalf("expected HasUpdate=true with fallback URL, got %+v", res)
				}
				return
			}
			if res.HasUpdate {
				t.Fatalf("expected HasUpdate=false, got %+v", res)
			}
			if res.Summary != "" {
				t.Errorf("expected empty summary when HasUpdate=false, got %q", res.Summary)
			}
		})
	}
}

func TestCheckerRejectsNonHTTPSEndpoint(t *testing.T) {
	endpoints := []string{
		"http://127.0.0.1:8080/releases/latest",
		"http://api.github.com/repos/badships/photosend/releases/latest",
		"ftp://example.com/releases/latest",
		"file:///tmp/release.json",
		"https://user@api.github.com/repos/badships/photosend/releases/latest",
		"https:api.github.com/repos/badships/photosend/releases/latest",
	}
	for _, ep := range endpoints {
		c := &Checker{Endpoint: ep, Client: &http.Client{Timeout: time.Second}}
		if _, err := c.Check(context.Background(), "0.2.0"); err == nil {
			t.Errorf("Check accepted disallowed endpoint %q", ep)
		}
	}
}

func TestCheckerBlocksHTTPDowngradeRedirect(t *testing.T) {
	httpSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		t.Error("checker followed redirect to plaintext HTTP")
		fmt.Fprint(w, `{"tag_name":"v9.9.9"}`)
	}))
	defer httpSrv.Close()

	tlsSrv := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		http.Redirect(w, r, httpSrv.URL+"/latest", http.StatusFound)
	}))
	defer tlsSrv.Close()

	c := &Checker{Endpoint: tlsSrv.URL, Client: tlsSrv.Client()}
	if _, err := c.Check(context.Background(), "0.2.0"); err == nil {
		t.Fatal("expected error when redirecting from HTTPS to HTTP")
	}
}

func TestCheckerAllowsHTTPSRedirect(t *testing.T) {
	redirectSrv := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/redirect" {
			http.Redirect(w, r, "/final", http.StatusFound)
			return
		}
		fmt.Fprint(w, `{"tag_name":"v0.3.0","html_url":"https://github.com/badships/photosend/releases/tag/v0.3.0"}`)
	}))
	defer redirectSrv.Close()

	c := &Checker{Endpoint: redirectSrv.URL + "/redirect", Client: redirectSrv.Client()}
	res, err := c.Check(context.Background(), "0.2.0")
	if err != nil {
		t.Fatalf("expected HTTPS redirect to succeed, got error: %v", err)
	}
	if !res.HasUpdate || res.LatestVersion != "0.3.0" {
		t.Fatalf("unexpected result after HTTPS redirect: %+v", res)
	}
}

func TestCheckerErrors(t *testing.T) {
	t.Run("oversized body rejected", func(t *testing.T) {
		srv := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			w.Header().Set("Content-Type", "application/json")
			fmt.Fprintf(w, `{"tag_name":"v0.3.0","body":"%s"}`, strings.Repeat("a", MaxResponseBytes+128))
		}))
		defer srv.Close()

		c := &Checker{Endpoint: srv.URL, Client: srv.Client()}
		if _, err := c.Check(context.Background(), "0.2.0"); err == nil {
			t.Fatal("expected error for oversized response body")
		}
	})

	t.Run("oversized streamed body rejected", func(t *testing.T) {
		srv := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			w.Header().Set("Content-Type", "application/json")
			flusher, ok := w.(http.Flusher)
			fmt.Fprint(w, `{"tag_name":"v0.3.0","body":"`)
			if ok {
				flusher.Flush()
			}
			chunk := strings.Repeat("b", 64*1024)
			for written := 0; written <= MaxResponseBytes+len(chunk); written += len(chunk) {
				fmt.Fprint(w, chunk)
				if ok {
					flusher.Flush()
				}
			}
			fmt.Fprint(w, `"}`)
		}))
		defer srv.Close()

		c := &Checker{Endpoint: srv.URL, Client: srv.Client()}
		if _, err := c.Check(context.Background(), "0.2.0"); err == nil {
			t.Fatal("expected error for oversized streamed response body")
		}
	})

	t.Run("non-200 status rejected", func(t *testing.T) {
		srv := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			w.WriteHeader(http.StatusTooManyRequests)
		}))
		defer srv.Close()

		c := &Checker{Endpoint: srv.URL, Client: srv.Client()}
		if _, err := c.Check(context.Background(), "0.2.0"); err == nil {
			t.Fatal("expected error for HTTP 429")
		}
	})

	t.Run("malformed JSON rejected", func(t *testing.T) {
		srv := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			fmt.Fprint(w, `{invalid json`)
		}))
		defer srv.Close()

		c := &Checker{Endpoint: srv.URL, Client: srv.Client()}
		if _, err := c.Check(context.Background(), "0.2.0"); err == nil {
			t.Fatal("expected error for malformed JSON")
		}
	})

	t.Run("invalid tag_name rejected", func(t *testing.T) {
		srv := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			fmt.Fprint(w, `{"tag_name":"nightly"}`)
		}))
		defer srv.Close()

		c := &Checker{Endpoint: srv.URL, Client: srv.Client()}
		if _, err := c.Check(context.Background(), "0.2.0"); err == nil {
			t.Fatal("expected error for invalid tag_name")
		}
	})

	t.Run("invalid current version rejected", func(t *testing.T) {
		c := NewChecker()
		if _, err := c.Check(context.Background(), "bad"); err == nil {
			t.Fatal("expected error for invalid current version")
		}
	})

	t.Run("timeout respected", func(t *testing.T) {
		srv := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			select {
			case <-time.After(500 * time.Millisecond):
			case <-r.Context().Done():
			}
		}))
		defer srv.Close()

		client := srv.Client()
		client.Timeout = 40 * time.Millisecond
		c := &Checker{Endpoint: srv.URL, Client: client}
		if _, err := c.Check(context.Background(), "0.2.0"); err == nil {
			t.Fatal("expected timeout error")
		}
	})
}
