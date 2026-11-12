// JNI glue for the uTLS request worker. Lives in its own translation unit on
// purpose: a file with //export directives copies its cgo preamble into TWO
// generated .c files, so a function DEFINITION in the preamble ends up as a
// duplicate symbol at link time (gcc 10+ defaults to -fno-common). Only
// declarations may sit in the Go preamble; real C code goes here.
#include <jni.h>
#include <stdlib.h>

// Signature must match the prototype cgo generates for //export go_execute_request.
extern char* go_execute_request(char* url, char* method, char* headersJson, char* body);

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
