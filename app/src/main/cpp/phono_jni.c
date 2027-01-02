// JNI bridge for phono-core (Apache-2.0) used by the optional arm64 PhonoP2C backend.
// All calls are serialized on a single Kotlin worker; the mutex also covers JNI callbacks
// from any test harness that might call concurrently.
#include <jni.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "phono_api.h"

#define PHONO_MAX_IDS 128

static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;
static phono_engine* g_engine = NULL;
static phono_context_manager* g_manager = NULL;
static phono_session* g_session = NULL;
static char g_last_error[512] = "";

static void set_error_locked(const char* stage, phono_status st) {
    const char* msg = phono_last_error_message();
    snprintf(g_last_error, sizeof(g_last_error), "%s: %s (%s)", stage,
             phono_error_name(st), msg ? msg : "");
}

static void destroy_locked(void) {
    if (g_session) {
        phono_session_destroy(g_session);
        g_session = NULL;
    }
    if (g_manager) {
        phono_context_manager_destroy(g_manager);
        g_manager = NULL;
    }
    if (g_engine) {
        phono_engine_destroy(g_engine);
        g_engine = NULL;
    }
}

static int parse_pinyin_ids(const char* json, int32_t* ids, int max_ids) {
    if (!json) return 0;
    const char* key = strstr(json, "\"pinyin_ids\"");
    if (!key) return 0;
    const char* p = strchr(key, '[');
    if (!p) return 0;
    p++;
    int count = 0;
    while (*p && *p != ']') {
        while (*p == ' ' || *p == ',' || *p == '\n' || *p == '\r' || *p == '\t') p++;
        if (*p == ']') break;
        char* end = NULL;
        long v = strtol(p, &end, 10);
        if (end == p) break;
        if (count < max_ids) ids[count++] = (int32_t)v;
        p = end;
    }
    return count;
}

static jobjectArray empty_string_array(JNIEnv* env) {
    jclass str_cls = (*env)->FindClass(env, "java/lang/String");
    if (!str_cls) return NULL;
    return (*env)->NewObjectArray(env, 0, str_cls, NULL);
}

static char* quote_json_input(const char* pinyin) {
    size_t len = strlen(pinyin);
    char* out = (char*)malloc(len * 2 + 64);
    if (!out) return NULL;
    int off = snprintf(out, len * 2 + 64, "{\"schema_version\":\"1.0\",\"input\":\"");
    for (size_t i = 0; i < len; i++) {
        unsigned char c = (unsigned char)pinyin[i];
        if (c == '"' || c == '\\') out[off++] = '\\';
        if (c >= 32 && c < 127) out[off++] = (char)c;
        else if (c == '\'') out[off++] = '\'';
    }
    out[off++] = '"';
    out[off++] = '}';
    out[off] = '\0';
    return out;
}

JNIEXPORT jboolean JNICALL
Java_com_milanime_PhonoBridge_nativeInit(JNIEnv* env, jclass clazz,
                                         jstring model_dir, jstring engine_cfg,
                                         jstring context_cfg) {
    (void)clazz;
    if (!model_dir || !engine_cfg || !context_cfg) return JNI_FALSE;
    const char* dir = (*env)->GetStringUTFChars(env, model_dir, NULL);
    const char* ecfg = (*env)->GetStringUTFChars(env, engine_cfg, NULL);
    const char* ccfg = (*env)->GetStringUTFChars(env, context_cfg, NULL);
    if (!dir || !ecfg || !ccfg) {
        if (dir) (*env)->ReleaseStringUTFChars(env, model_dir, dir);
        if (ecfg) (*env)->ReleaseStringUTFChars(env, engine_cfg, ecfg);
        if (ccfg) (*env)->ReleaseStringUTFChars(env, context_cfg, ccfg);
        return JNI_FALSE;
    }
    pthread_mutex_lock(&g_lock);
    destroy_locked();
    g_last_error[0] = '\0';
    phono_status st = phono_engine_create(dir, ecfg, &g_engine);
    if (st != PHONO_OK) {
        set_error_locked("engine_create", st);
        destroy_locked();
        pthread_mutex_unlock(&g_lock);
    } else {
        st = phono_context_manager_create(g_engine, ccfg, 1, &g_manager);
        if (st != PHONO_OK) {
            set_error_locked("context_manager_create", st);
            destroy_locked();
            pthread_mutex_unlock(&g_lock);
        } else {
            st = phono_session_create(g_engine, ccfg, &g_session);
            if (st != PHONO_OK) {
                set_error_locked("session_create", st);
                destroy_locked();
                pthread_mutex_unlock(&g_lock);
            } else {
                pthread_mutex_unlock(&g_lock);
                (*env)->ReleaseStringUTFChars(env, model_dir, dir);
                (*env)->ReleaseStringUTFChars(env, engine_cfg, ecfg);
                (*env)->ReleaseStringUTFChars(env, context_cfg, ccfg);
                return JNI_TRUE;
            }
        }
    }
    (*env)->ReleaseStringUTFChars(env, model_dir, dir);
    (*env)->ReleaseStringUTFChars(env, engine_cfg, ecfg);
    (*env)->ReleaseStringUTFChars(env, context_cfg, ccfg);
    return JNI_FALSE;
}

JNIEXPORT jobjectArray JNICALL
Java_com_milanime_PhonoBridge_nativeGenerate(JNIEnv* env, jclass clazz,
                                             jstring pinyin, jstring context,
                                             jint max_candidates) {
    (void)clazz;
    if (!pinyin) return empty_string_array(env);
    const char* py = (*env)->GetStringUTFChars(env, pinyin, NULL);
    const char* ctx = context ? (*env)->GetStringUTFChars(env, context, NULL) : "";
    if (!py) return empty_string_array(env);
    if (!ctx) {
        (*env)->ReleaseStringUTFChars(env, pinyin, py);
        return empty_string_array(env);
    }

    jobjectArray result_arr = NULL;
    pthread_mutex_lock(&g_lock);
    if (!g_engine || !g_manager || !g_session) {
        snprintf(g_last_error, sizeof(g_last_error), "engine not initialized");
        pthread_mutex_unlock(&g_lock);
        goto cleanup_strings;
    }

    char* req = quote_json_input(py);
    if (!req) {
        pthread_mutex_unlock(&g_lock);
        goto cleanup_strings;
    }
    char* seg = NULL;
    phono_status st = phono_engine_segment_pinyin(g_engine, req, &seg);
    free(req);
    if (st != PHONO_OK || !seg) {
        set_error_locked("segment_pinyin", st);
        if (seg) phono_free(seg);
        pthread_mutex_unlock(&g_lock);
        goto cleanup_strings;
    }

    int32_t ids[PHONO_MAX_IDS];
    int n_ids = parse_pinyin_ids(seg, ids, PHONO_MAX_IDS);
    phono_free(seg);
    if (n_ids <= 0) {
        snprintf(g_last_error, sizeof(g_last_error), "segment_pinyin: no pinyin ids");
        pthread_mutex_unlock(&g_lock);
        goto cleanup_strings;
    }

    int32_t* context_ids = NULL;
    int32_t context_count = 0;
    st = phono_tokenizer_encode_context(g_engine, ctx, &context_ids, &context_count);
    if (st != PHONO_OK) {
        set_error_locked("encode_context", st);
        pthread_mutex_unlock(&g_lock);
        goto cleanup_strings;
    }
    phono_context* slot = phono_context_manager_get_auto(g_manager, context_ids, context_count);
    if (!slot) {
        snprintf(g_last_error, sizeof(g_last_error), "context_manager_get_auto failed");
        phono_free(context_ids);
        pthread_mutex_unlock(&g_lock);
        goto cleanup_strings;
    }

    phono_generate_result res;
    memset(&res, 0, sizeof(res));
    st = phono_session_generate(g_session, slot, ids, n_ids,
                                context_ids, context_count, NULL, NULL, &res);
    phono_free(context_ids);
    if (st != PHONO_OK) {
        set_error_locked("session_generate", st);
        phono_generate_result_free(&res);
        pthread_mutex_unlock(&g_lock);
        goto cleanup_strings;
    }

    int limit = (int)max_candidates;
    if (limit < 1) limit = 1;
    if (limit > 8) limit = 8;
    int out_count = 0;
    for (int i = 0; i < res.beam_count && out_count < limit; i++) {
        if (res.beams[i].decoded && res.beams[i].decoded[0]) out_count++;
    }
    jclass str_cls = (*env)->FindClass(env, "java/lang/String");
    if (str_cls) {
        result_arr = (*env)->NewObjectArray(env, out_count, str_cls, NULL);
        int at = 0;
        for (int i = 0; i < res.beam_count && at < out_count; i++) {
            const char* decoded = res.beams[i].decoded;
            if (!decoded || !decoded[0]) continue;
            jstring js = (*env)->NewStringUTF(env, decoded);
            (*env)->SetObjectArrayElement(env, result_arr, at++, js);
            (*env)->DeleteLocalRef(env, js);
        }
    }
    phono_generate_result_free(&res);
    pthread_mutex_unlock(&g_lock);

cleanup_strings:
    (*env)->ReleaseStringUTFChars(env, pinyin, py);
    if (context) (*env)->ReleaseStringUTFChars(env, context, ctx);
    return result_arr ? result_arr : empty_string_array(env);
}

JNIEXPORT jstring JNICALL
Java_com_milanime_PhonoBridge_nativeInfo(JNIEnv* env, jclass clazz) {
    (void)clazz;
    pthread_mutex_lock(&g_lock);
    char* info = g_engine ? phono_engine_info_json(g_engine) : NULL;
    pthread_mutex_unlock(&g_lock);
    jstring out = (*env)->NewStringUTF(env, info ? info : "");
    if (info) phono_free(info);
    return out;
}

JNIEXPORT jstring JNICALL
Java_com_milanime_PhonoBridge_nativeLastError(JNIEnv* env, jclass clazz) {
    (void)clazz;
    pthread_mutex_lock(&g_lock);
    char copy[sizeof(g_last_error)];
    snprintf(copy, sizeof(copy), "%s", g_last_error);
    pthread_mutex_unlock(&g_lock);
    return (*env)->NewStringUTF(env, copy);
}

JNIEXPORT void JNICALL
Java_com_milanime_PhonoBridge_nativeDestroy(JNIEnv* env, jclass clazz) {
    (void)env;
    (void)clazz;
    pthread_mutex_lock(&g_lock);
    destroy_locked();
    g_last_error[0] = '\0';
    pthread_mutex_unlock(&g_lock);
}
