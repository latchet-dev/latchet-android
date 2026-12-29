// SPDX-License-Identifier: Apache-2.0
#include <jni.h>
#include <pthread.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>
#include "latchet_packet.h"

typedef struct {
    latchet_packet handle;
    pthread_mutex_t lock;
    int dns_fd;
    int tun_fd;
    uint8_t dns[4];
    int has_dns;
} packet_context;

// Only the stack's own REFUSED replies may leave the network. Reuse its
// normalized question, never an application's original DNS packet.
static int is_refused(const uint8_t *bytes, size_t len, const uint8_t resolver[4]) {
    return len >= 40 &&
        bytes[0] == 0x45 &&
        bytes[9] == 17 &&
        memcmp(bytes + 12, resolver, 4) == 0 &&
        bytes[20] == 0 &&
        bytes[21] == 53 &&
        (bytes[30] & 0x80) != 0 &&
        (bytes[31] & 15) == 5;
}

// Runs sequentially on library threads and must never block or call latchet_packet_detach.
// Holding ctx->lock across the non-blocking write/send guarantees setTarget() cannot race
// with closing a previous TUN descriptor.
static int32_t output(void *context, const uint8_t *bytes, size_t len) {
    packet_context *ctx = (packet_context *)context;
    if (!ctx || !bytes || len == 0) return -1;
    pthread_mutex_lock(&ctx->lock);
    ssize_t written = -1;
    if (ctx->tun_fd >= 0) {
        if (ctx->has_dns && is_refused(bytes, len, ctx->dns)) {
            written = send(ctx->dns_fd, bytes, len, MSG_DONTWAIT | MSG_NOSIGNAL);
        } else {
            written = write(ctx->tun_fd, bytes, len);
        }
    }
    pthread_mutex_unlock(&ctx->lock);
    return written == (ssize_t)len ? 0 : -1;
}

static latchet_node node_handle(JNIEnv *env, jobject node) {
    jfieldID field = (*env)->GetFieldID(env, (*env)->GetObjectClass(env, node), "handle", "J");
    return field ? (*env)->GetLongField(env, node, field) : 0;
}

#define JNI(name) JNIEXPORT JNICALL Java_dev_latchet_app_Packet_##name
jlong JNI(open)(JNIEnv *env, jobject self, jstring dir, jint fd) {
    (void)self;
    packet_context *ctx = (packet_context *)calloc(1, sizeof(packet_context));
    if (!ctx) return 0;
    if (pthread_mutex_init(&ctx->lock, NULL) != 0) {
        free(ctx);
        return 0;
    }
    ctx->dns_fd = fd;
    ctx->tun_fd = -1;
    ctx->has_dns = 0;
    const char *path = (*env)->GetStringUTFChars(env, dir, NULL);
    int32_t result = path ? latchet_packet_open(path, output, ctx, &ctx->handle, NULL) : LATCHET_ERROR;
    if (path) (*env)->ReleaseStringUTFChars(env, dir, path);
    if (result != LATCHET_OK || ctx->handle == 0) {
        pthread_mutex_destroy(&ctx->lock);
        free(ctx);
        return 0;
    }
    return (jlong)(intptr_t)ctx;
}

jboolean JNI(add)(JNIEnv *env, jobject self, jlong handle, jobject node) {
    (void)self;
    packet_context *ctx = (packet_context *)(intptr_t)handle;
    return latchet_packet_add(ctx->handle, node_handle(env, node), NULL) == LATCHET_OK;
}

void JNI(remove)(JNIEnv *env, jobject self, jlong handle, jobject node) {
    (void)self;
    packet_context *ctx = (packet_context *)(intptr_t)handle;
    latchet_packet_remove(ctx->handle, node_handle(env, node), NULL);
}

static int32_t with_dir(JNIEnv *env, jlong handle, jstring dir,
                        int32_t (*call)(latchet_packet, const char *, char **)) {
    packet_context *ctx = (packet_context *)(intptr_t)handle;
    const char *path = (*env)->GetStringUTFChars(env, dir, NULL);
    if (!path) return LATCHET_ERROR;
    int32_t result = call(ctx->handle, path, NULL);
    (*env)->ReleaseStringUTFChars(env, dir, path);
    return result;
}

jboolean JNI(reserve)(JNIEnv *env, jobject self, jlong handle, jstring dir) {
    (void)self;
    return with_dir(env, handle, dir, latchet_packet_reserve) == LATCHET_OK;
}

void JNI(release)(JNIEnv *env, jobject self, jlong handle, jstring dir) {
    (void)self;
    with_dir(env, handle, dir, latchet_packet_release);
}

void JNI(setTarget)(JNIEnv *env, jobject self, jlong handle, jint tun_fd, jbyteArray dns) {
    (void)self;
    if (handle == 0) return;
    uint8_t dns_bytes[4] = {0, 0, 0, 0};
    int has_dns = 0;
    if (dns != NULL && (*env)->GetArrayLength(env, dns) == 4) {
        (*env)->GetByteArrayRegion(env, dns, 0, 4, (jbyte *)dns_bytes);
        if (!(*env)->ExceptionCheck(env)) {
            has_dns = 1;
        }
    }
    packet_context *ctx = (packet_context *)(intptr_t)handle;
    pthread_mutex_lock(&ctx->lock);
    ctx->tun_fd = tun_fd;
    if (has_dns) {
        memcpy(ctx->dns, dns_bytes, 4);
        ctx->has_dns = 1;
    } else {
        ctx->has_dns = 0;
    }
    pthread_mutex_unlock(&ctx->lock);
}

jboolean JNI(chooseExit)(JNIEnv *env, jobject self, jlong handle, jstring dir, jstring router) {
    (void)self;
    packet_context *ctx = (packet_context *)(intptr_t)handle;
    const char *key = router ? (*env)->GetStringUTFChars(env, router, NULL) : NULL;
    if (router && !key) return JNI_FALSE;
    const char *path = dir ? (*env)->GetStringUTFChars(env, dir, NULL) : NULL;
    int32_t result = dir && !path ? LATCHET_ERROR : latchet_packet_choose_exit(ctx->handle, path, key, NULL);
    if (path) (*env)->ReleaseStringUTFChars(env, dir, path);
    if (key) (*env)->ReleaseStringUTFChars(env, router, key);
    return result == LATCHET_OK ? JNI_TRUE : JNI_FALSE;
}

jstring JNI(describe)(JNIEnv *env, jobject self, jlong handle) {
    (void)self;
    packet_context *ctx = (packet_context *)(intptr_t)handle;
    char *json = NULL;
    if (latchet_packet_describe(ctx->handle, &json, NULL)) return NULL;
    jstring result = (*env)->NewStringUTF(env, json);
    latchet_string_free(json);
    return result;
}

jboolean JNI(mayForward)(JNIEnv *env, jobject self, jlong handle, jbyteArray question) {
    (void)self;
    packet_context *ctx = (packet_context *)(intptr_t)handle;
    jsize len = (*env)->GetArrayLength(env, question);
    jbyte *bytes = (*env)->GetByteArrayElements(env, question, NULL);
    if (!bytes) return JNI_FALSE;
    int32_t allowed = latchet_packet_may_forward(ctx->handle, (const uint8_t *)bytes, (size_t)len);
    (*env)->ReleaseByteArrayElements(env, question, bytes, JNI_ABORT);
    return allowed == 1;
}

// False only while the queue is full, so the caller can offer the packet again.
jboolean JNI(input)(JNIEnv *env, jobject self, jlong handle, jobject buffer, jint len) {
    (void)self;
    if (handle == 0 || !buffer || len <= 0) return JNI_TRUE;
    void *bytes = (*env)->GetDirectBufferAddress(env, buffer);
    jlong cap = (*env)->GetDirectBufferCapacity(env, buffer);
    if (!bytes || cap < 0 || (jlong)len > cap) return JNI_TRUE;
    packet_context *ctx = (packet_context *)(intptr_t)handle;
    int32_t result = latchet_packet_input(ctx->handle, (const uint8_t *)bytes, (size_t)len, NULL);
    return result != LATCHET_ERROR;
}

jboolean JNI(resetRoutes)(JNIEnv *env, jobject self, jlong handle, jobjectArray routes) {
    (void)self;
    if (handle == 0) return JNI_FALSE;
    packet_context *ctx = (packet_context *)(intptr_t)handle;
    if (!routes) {
        return latchet_packet_reset_routes(ctx->handle, NULL, 0, NULL) == LATCHET_OK ? JNI_TRUE : JNI_FALSE;
    }
    jsize count = (*env)->GetArrayLength(env, routes);
    if (count <= 0) {
        return latchet_packet_reset_routes(ctx->handle, NULL, 0, NULL) == LATCHET_OK ? JNI_TRUE : JNI_FALSE;
    }
    const char **cidrs = (const char **)calloc((size_t)count, sizeof(const char *));
    jstring *items = (jstring *)calloc((size_t)count, sizeof(jstring));
    if (!cidrs || !items) {
        free(cidrs);
        free(items);
        return JNI_FALSE;
    }
    int ok = 1;
    jsize acquired = 0;
    for (jsize i = 0; i < count; i++) {
        jstring item = (jstring)(*env)->GetObjectArrayElement(env, routes, i);
        if (!item || (*env)->ExceptionCheck(env)) {
            ok = 0;
            break;
        }
        const char *utf = (*env)->GetStringUTFChars(env, item, NULL);
        if (!utf) {
            (*env)->DeleteLocalRef(env, item);
            ok = 0;
            break;
        }
        items[acquired] = item;
        cidrs[acquired] = utf;
        acquired++;
    }
    int32_t result = ok ? latchet_packet_reset_routes(ctx->handle, cidrs, (size_t)count, NULL) : LATCHET_ERROR;
    for (jsize i = 0; i < acquired; i++) {
        (*env)->ReleaseStringUTFChars(env, items[i], cidrs[i]);
        (*env)->DeleteLocalRef(env, items[i]);
    }
    free(cidrs);
    free(items);
    return result == LATCHET_OK ? JNI_TRUE : JNI_FALSE;
}

jboolean JNI(resetAll)(JNIEnv *env, jobject self, jlong handle) {
    (void)env;
    (void)self;
    if (handle == 0) return JNI_FALSE;
    packet_context *ctx = (packet_context *)(intptr_t)handle;
    return latchet_packet_reset_all(ctx->handle, NULL) == LATCHET_OK ? JNI_TRUE : JNI_FALSE;
}

void JNI(detach)(JNIEnv *env, jobject self, jlong handle) {
    (void)env;
    (void)self;
    if (handle == 0) return;
    packet_context *ctx = (packet_context *)(intptr_t)handle;
    pthread_mutex_lock(&ctx->lock);
    ctx->tun_fd = -1;
    ctx->has_dns = 0;
    pthread_mutex_unlock(&ctx->lock);
    if (latchet_packet_detach(ctx->handle, NULL) == LATCHET_OK) {
        pthread_mutex_destroy(&ctx->lock);
        free(ctx);
    }
}
