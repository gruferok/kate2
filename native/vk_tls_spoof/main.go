package main

/*
// JNI glue lives in jni_wrapper.c. A function *definition* in a cgo preamble is
// emitted into BOTH main.cgo2.c and _cgo_export.c, so the linker stops with
// "multiple definition of Java_..._ExecuteRequest". Only declarations belong here;
// the only C symbols this file uses are C.CString / C.GoString / C.char.
//
// Note: cgo hands the TEXT of this comment to the C compiler, so every line here
// must be C code or a // comment — bare prose is a compile error.
#include <stdlib.h>
*/
import "C"

import (
	"context"
	"crypto/x509"
	"encoding/json"
	"io"
	"net"
	"net/http"
	"net/url"
	"strings"
	"time"

	utls "github.com/refraction-networking/utls"
)

func main() {}

//export go_execute_request
func go_execute_request(url *C.char, method *C.char, headersJson *C.char, body *C.char) *C.char {
	if url == nil || method == nil || headersJson == nil {
		return C.CString("{\"error\": \"Invalid arguments: NULL pointer passed to go_execute_request\"}")
	}
	goUrl := C.GoString(url)
	goMethod := C.GoString(method)
	goHeadersJson := C.GoString(headersJson)

	var goBody string
	if body != nil {
		goBody = C.GoString(body)
	}

	result, err := performRequest(goUrl, goMethod, goHeadersJson, goBody)
	if err != nil {
		errRes := map[string]string{"error": err.Error()}
		errBytes, _ := json.Marshal(errRes)
		return C.CString(string(errBytes))
	}
	return C.CString(result)
}

// rootCAs is nil in production, so the uTLS client uses the system trust store.
// Tests point it at an httptest server's certificate: that is the only way to run the
// full ClientHello/handshake round trip without reaching a real VK endpoint. It is a
// package variable, not a parameter, so go_execute_request's C signature stays as the
// JNI wrapper expects it.
var rootCAs *x509.CertPool

func performRequest(urlStr, method, headersJson, body string) (string, error) {
	u, err := url.Parse(urlStr)
	if err != nil {
		return "", err
	}

	// DialTLSContext, not DialContext: the transport performs its OWN TLS handshake on
	// whatever DialContext returns, so a uTLS connection handed back from DialContext
	// gets wrapped in a second TLS layer and every request dies with
	// "server gave HTTP response to HTTPS client". DialTLSContext is the hook that says
	// "this connection is already TLS", which is exactly what uTLS produces.
	transport := &http.Transport{
		DialTLSContext: func(ctx context.Context, network, addr string) (net.Conn, error) {
			conn, err := (&net.Dialer{}).DialContext(ctx, network, addr)
			if err != nil {
				return nil, err
			}
			// utls v1.8.2 API: UClient(conn, config, id) builds the UConn with the
			// Chrome fingerprint already selected, and the handshake is performed by
			// Handshake(). (Older utls had a UClient struct with a Hello() method;
			// UConn.Hello no longer exists, so the previous code did not compile.)
			uconn := utls.UClient(conn, &utls.Config{ServerName: u.Hostname(), RootCAs: rootCAs}, utls.HelloChrome_120)
			if err := uconn.Handshake(); err != nil {
				conn.Close()
				return nil, err
			}
			return uconn, nil
		},
	}

	client := &http.Client{
		Transport: transport,
		Timeout:   30 * time.Second,
	}

	req, err := http.NewRequest(method, urlStr, strings.NewReader(body))
	if err != nil {
		return "", err
	}

	// Official VK headers to match the fingerprint. The caller's headers are applied
	// AFTER these, so an explicit value from Kotlin still wins; the defaults are there
	// only so a bare call is indistinguishable from the real client.
	req.Header.Set("User-Agent", "VK/8.25 (Android 13; Pixel 7)")
	req.Header.Set("Accept", "application/json")

	// headersJson used to be accepted and then ignored, so every header Kotlin passed
	// in (auth tokens included) was silently dropped. Malformed JSON is not fatal: the
	// request still goes out with the defaults above.
	if strings.TrimSpace(headersJson) != "" {
		var headers map[string]string
		if err := json.Unmarshal([]byte(headersJson), &headers); err == nil {
			for name, value := range headers {
				if strings.TrimSpace(name) != "" {
					req.Header.Set(name, value)
				}
			}
		}
	}

	resp, err := client.Do(req)
	if err != nil {
		return "", err
	}
	defer resp.Body.Close()

	bodyBytes, _ := io.ReadAll(resp.Body)
	res := struct {
		Status int    `json:"status"`
		Body   string `json:"body"`
	}{
		Status: resp.StatusCode,
		Body:   string(bodyBytes),
	}
	resBytes, err := json.Marshal(res)
	if err != nil {
		return "", err
	}
	return string(resBytes), nil
}
