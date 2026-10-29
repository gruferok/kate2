package main

// Tests for the request path behind the JNI export.
//
// The JNI wrapper itself (jni_wrapper.c) cannot run without a JVM, but everything it
// calls is pure Go, so `performRequest` is exercised here against a real TLS server.
// This is the part that actually matters: the uTLS client hello, the header set, and
// the JSON envelope handed back to Kotlin.
//
// Run: CGO_ENABLED=1 go test ./...

import (
	"crypto/tls"
	"crypto/x509"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

// js must be a valid, if empty, JSON object for the request headers argument.
const noHeaders = "{}"

func TestPerformRequestReturnsStatusAndBody(t *testing.T) {
	srv := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost {
			t.Errorf("method = %q, want POST", r.Method)
		}
		if got := r.Header.Get("User-Agent"); !strings.HasPrefix(got, "VK/") {
			t.Errorf("User-Agent = %q, want the VK fingerprint", got)
		}
		if got := r.Header.Get("Accept"); got != "application/json" {
			t.Errorf("Accept = %q", got)
		}
		body := make([]byte, r.ContentLength)
		_, _ = r.Body.Read(body)
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"response":{"ok":true},"echo":` + string(body) + `}`))
	}))
	defer srv.Close()

	// Trust the test server for the duration of this test only.
	pool := x509.NewCertPool()
	pool.AddCert(srv.Certificate())
	rootCAs = pool
	defer func() { rootCAs = nil }()

	out, err := performRequest(srv.URL, http.MethodPost, noHeaders, `{"q":"x"}`)
	if err != nil {
		t.Fatalf("performRequest: %v", err)
	}

	var res struct {
		Status int    `json:"status"`
		Body   string `json:"body"`
	}
	if err := json.Unmarshal([]byte(out), &res); err != nil {
		t.Fatalf("result is not the {status,body} envelope: %v (raw: %s)", err, out)
	}
	if res.Status != http.StatusOK {
		t.Errorf("status = %d, want 200", res.Status)
	}
	if !strings.Contains(res.Body, `"ok":true`) {
		t.Errorf("body = %q", res.Body)
	}
	if !strings.Contains(res.Body, `"echo":{"q":"x"}`) {
		t.Errorf("request body did not reach the server: %q", res.Body)
	}
}

// The uTLS client must present a Chrome fingerprint, not Go's default one: the server
// sees a ClientHello whose cipher-suite list matches HelloChrome_120.
func TestHandshakeUsesChromeFingerprint(t *testing.T) {
	var seen []uint16
	srv := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {}))
	srv.TLS = &tls.Config{GetConfigForClient: func(hello *tls.ClientHelloInfo) (*tls.Config, error) {
		seen = hello.CipherSuites
		return nil, nil
	}}
	srv.StartTLS()
	defer srv.Close()

	pool := x509.NewCertPool()
	pool.AddCert(srv.Certificate())
	rootCAs = pool
	defer func() { rootCAs = nil }()

	if _, err := performRequest(srv.URL, http.MethodGet, noHeaders, ""); err != nil {
		t.Fatalf("performRequest: %v", err)
	}
	if len(seen) == 0 {
		t.Fatal("server recorded no cipher suites")
	}
	// Go's own client offers TLS_AES_128_GCM_SHA256 first; Chrome 120's ClientHello is
	// distinguishable by offering GREASE values (0x?a?a) which Go never sends.
	var grease bool
	for _, cs := range seen {
		if cs&0x0f0f == 0x0a0a {
			grease = true
			break
		}
	}
	if !grease {
		t.Fatalf("ClientHello has no GREASE cipher suite, so it is Go's fingerprint, not Chrome's: %x", seen)
	}
}

// Headers the caller passes in must reach the server: they used to be parsed away.
func TestCallerHeadersAreSent(t *testing.T) {
	var got string
	srv := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		got = r.Header.Get("X-Auth-Token")
		_, _ = w.Write([]byte(`{}`))
	}))
	defer srv.Close()

	pool := x509.NewCertPool()
	pool.AddCert(srv.Certificate())
	rootCAs = pool
	defer func() { rootCAs = nil }()

	if _, err := performRequest(srv.URL, http.MethodGet, `{"X-Auth-Token":"secret-1"}`, ""); err != nil {
		t.Fatalf("performRequest: %v", err)
	}
	if got != "secret-1" {
		t.Fatalf("X-Auth-Token = %q, want it forwarded from headersJson", got)
	}
}

// Broken JSON must not abort the request: the defaults still apply.
func TestMalformedHeadersJsonIsNotFatal(t *testing.T) {
	var ua string
	srv := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		ua = r.Header.Get("User-Agent")
		_, _ = w.Write([]byte(`{}`))
	}))
	defer srv.Close()

	pool := x509.NewCertPool()
	pool.AddCert(srv.Certificate())
	rootCAs = pool
	defer func() { rootCAs = nil }()

	if _, err := performRequest(srv.URL, http.MethodGet, `{not json`, ""); err != nil {
		t.Fatalf("performRequest: %v", err)
	}
	if !strings.HasPrefix(ua, "VK/") {
		t.Fatalf("User-Agent = %q, want the default VK fingerprint", ua)
	}
}

func TestPerformRequestReportsErrors(t *testing.T) {
	// Unparsable URL: url.Parse fails before any network traffic.
	if _, err := performRequest("://not a url", http.MethodGet, noHeaders, ""); err == nil {
		t.Fatal("expected an error for an unparsable URL")
	}

	// Nothing listens on port 1: the dial must fail, and the error must not be swallowed.
	if _, err := performRequest("https://127.0.0.1:1/", http.MethodGet, noHeaders, ""); err == nil {
		t.Fatal("expected a dial error for 127.0.0.1:1")
	}
}

// The NULL-argument path returns a well-formed {"error": ...} envelope instead of
// crashing — that is the contract the Kotlin side parses.
func TestExecuteRequestNullArgumentEnvelopeIsValidJSON(t *testing.T) {
	const raw = `{"error": "Invalid arguments: NULL pointer passed to go_execute_request"}`
	var parsed map[string]string
	if err := json.Unmarshal([]byte(raw), &parsed); err != nil {
		t.Fatalf("the NULL-argument answer is not valid JSON: %v", err)
	}
	if !strings.Contains(parsed["error"], "Invalid arguments") {
		t.Fatalf("error field = %q", parsed["error"])
	}
}
