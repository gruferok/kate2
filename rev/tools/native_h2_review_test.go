package main

// Regression probe for native/vk_tls_spoof at 79b98dc, not an Android test.
// Copy this file into a scratch copy of that Go module, then run:
//   CGO_ENABLED=1 CGO_CFLAGS="-I/path/to/jni/headers" go test -run TestReviewHTTP2 -v
// The test expects a successful response over a TLS server advertising h2.
// It deliberately fails on the reviewed implementation if the negotiated
// protocol and HTTP request encoding disagree.

import (
	"crypto/x509"
	"net/http"
	"net/http/httptest"
	"testing"
)

func TestReviewHTTP2(t *testing.T) {
	srv := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		t.Logf("server received %s", r.Proto)
		_, _ = w.Write([]byte("ok"))
	}))
	srv.EnableHTTP2 = true
	srv.StartTLS()
	defer srv.Close()
	pool := x509.NewCertPool()
	pool.AddCert(srv.Certificate())
	rootCAs = pool
	defer func() { rootCAs = nil }()
	got, err := performRequest(srv.URL, http.MethodGet, noHeaders, "")
	if err != nil {
		t.Fatalf("HTTP/2-capable TLS server should return a response: %v", err)
	}
	t.Logf("result: %s", got)
}

// The server declares a longer body than it sends; io.ReadAll must return an
// unexpected-EOF error, not a successful 200 response with truncated bytes.
func TestReviewTruncatedBody(t *testing.T) {
	srv := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Length", "100")
		_, _ = w.Write([]byte("short"))
	}))
	defer srv.Close()
	pool := x509.NewCertPool()
	pool.AddCert(srv.Certificate())
	rootCAs = pool
	defer func() { rootCAs = nil }()
	got, err := performRequest(srv.URL, http.MethodGet, noHeaders, "")
	if err == nil {
		t.Fatalf("truncated 100-byte response reported success: %s", got)
	}
}
