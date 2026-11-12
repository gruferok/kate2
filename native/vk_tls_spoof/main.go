package main

/*
#include <jni.h>
#include <stdlib.h>

// Forward declaration of the Go function. The signature must EXACTLY match the
// prototype cgo generates for the //export below (non-const char* params):
// an incompatible redeclaration is a hard error on gcc 14+ (and a noisy warning
// on the NDK clang the production build uses).
extern char* go_execute_request(char* url, char* method, char* headersJson, char* body);

// JNI wrapper that handles the JVM object conversions
JNIEXPORT jstring JNICALL Java_com_katplus_app_data_remote_NativeVkClient_ExecuteRequest(JNIEnv *env, jobject thiz, jstring url, jstring method, jstring headersJson, jstring body) {
    const char *c_url = (*env)->GetStringUTFChars(env, url, NULL);
    const char *c_method = (*env)->GetStringUTFChars(env, method, NULL);
    const char *c_headers = (*env)->GetStringUTFChars(env, headersJson, NULL);
    const char *c_body = (body != NULL) ? (*env)->GetStringUTFChars(env, body, NULL) : NULL;

    char *result = go_execute_request((char*)c_url, (char*)c_method, (char*)c_headers, (char*)c_body);

    if (c_url) (*env)->ReleaseStringUTFChars(env, url, c_url);
    if (c_method) (*env)->ReleaseStringUTFChars(env, method, c_method);
    if (c_headers) (*env)->ReleaseStringUTFChars(env, headersJson, c_headers);
    if (c_body) (*env)->ReleaseStringUTFChars(env, body, c_body);

    jstring j_result = (*env)->NewStringUTF(env, result);
    free(result);
    return j_result;
}
*/
import "C"

import (
	"context"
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

func performRequest(urlStr, method, headersJson, body string) (string, error) {
	u, err := url.Parse(urlStr)
	if err != nil {
		return "", err
	}

	transport := &http.Transport{
		DialContext: func(ctx context.Context, network, addr string) (net.Conn, error) {
			// net.Dialer.DialContext, not the removed net.DialContext package
			// function (gone as of Go 1.26) — same behaviour, works everywhere.
			conn, err := (&net.Dialer{}).DialContext(ctx, network, addr)
			if err != nil {
				return nil, err
			}
			// utls.UClient is a constructor in current utls (v1.x), not a
			// struct literal — the old composite form predates it. It takes
			// utls.Config (utls's own TLS config type).
			uconn := utls.UClient(conn, &utls.Config{ServerName: u.Hostname()}, utls.HelloChrome_120)
			err = uconn.Handshake()
			if err != nil {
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

	// Official VK headers to match the fingerprint
	req.Header.Set("User-Agent", "VK/8.25 (Android 13; Pixel 7)")
	req.Header.Set("Accept", "application/json")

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
