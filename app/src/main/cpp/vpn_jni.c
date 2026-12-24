#include <arpa/inet.h>
#include <jni.h>
#include <pthread.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/random.h>
#include <sys/socket.h>
#include <unistd.h>

#include "libmihomo.h"

typedef struct
{
    uintptr_t instance;
    int (*protect)(uintptr_t, int);
    int (*lookup)(uintptr_t, int, const char *, const char *, char *, int);
    void (*startup)(uintptr_t, int, const char *, int, int, int);
    void (*tailscale)(uintptr_t, int, const char *, int);
} vpn_callbacks;

typedef struct
{
    JavaVM *vm;
    jobject platform;
    jmethodID protect;
    jmethodID owner_uid;
    jmethodID package_name;
    jmethodID startup;
    jmethodID tailscale;
    vpn_callbacks callbacks;
} vpn_session;

static pthread_mutex_t lifecycle = PTHREAD_MUTEX_INITIALIZER;
static vpn_session *active;

static JNIEnv *callback_env(JavaVM *vm, int *attached)
{
    JNIEnv *env = NULL;
    jint status = (*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6);
    *attached = 0;
    if (status == JNI_OK)
        return env;
    if (status != JNI_EDETACHED || (*vm)->AttachCurrentThread(vm, &env, NULL) != JNI_OK)
        return NULL;
    *attached = 1;
    return env;
}

static int clear_exception(JNIEnv *env)
{
    if (!(*env)->ExceptionCheck(env))
        return 0;
    (*env)->ExceptionClear(env);
    return 1;
}

static int protect_socket(uintptr_t instance, int fd)
{
    vpn_session *s = (vpn_session *)instance;
    int attached;
    JNIEnv *env = callback_env(s->vm, &attached);
    if (!env)
        return 0;
    jboolean ok = (*env)->CallBooleanMethod(env, s->platform, s->protect, (jint)fd);
    if (clear_exception(env))
        ok = JNI_FALSE;
    if (attached)
        (*s->vm)->DetachCurrentThread(s->vm);
    return ok == JNI_TRUE;
}

static int lookup_owner(uintptr_t instance, int protocol, const char *source, const char *target,
                        char *name, int capacity)
{
    vpn_session *s = (vpn_session *)instance;
    int attached;
    JNIEnv *env = callback_env(s->vm, &attached);
    if (!env || !name || capacity <= 0)
        return -1;
    name[0] = '\0';
    jint uid = -1;
    if ((*env)->PushLocalFrame(env, 4) == JNI_OK)
    {
        jstring src = (*env)->NewStringUTF(env, source);
        jstring dst = src ? (*env)->NewStringUTF(env, target) : NULL;
        if (dst)
        {
            uid = (*env)->CallIntMethod(env, s->platform, s->owner_uid, (jint)protocol, src, dst);
            if (clear_exception(env))
                uid = -1;
            if (uid >= 0)
            {
                jstring pkg = (*env)->CallObjectMethod(env, s->platform, s->package_name, uid);
                if (!clear_exception(env) && pkg && (*env)->GetStringUTFLength(env, pkg) < capacity)
                {
                    const char *bytes = (*env)->GetStringUTFChars(env, pkg, NULL);
                    if (bytes)
                    {
                        strcpy(name, bytes);
                        (*env)->ReleaseStringUTFChars(env, pkg, bytes);
                    }
                }
            }
        }
        (*env)->PopLocalFrame(env, NULL);
    }
    if (clear_exception(env))
        uid = -1;
    if (attached)
        (*s->vm)->DetachCurrentThread(s->vm);
    return uid;
}

static void report_startup(uintptr_t instance, int stage, const char *detail, int size, int current, int total)
{
    vpn_session *s = (vpn_session *)instance;
    int attached;
    JNIEnv *env = callback_env(s->vm, &attached);
    if (!env)
        return;
    jbyteArray text = size > 0 ? (*env)->NewByteArray(env, size) : NULL;
    if (text)
        (*env)->SetByteArrayRegion(env, text, 0, size, (const jbyte *)detail);
    if (!clear_exception(env))
        (*env)->CallVoidMethod(env, s->platform, s->startup, stage, text, current, total);
    clear_exception(env);
    if (text)
        (*env)->DeleteLocalRef(env, text);
    if (attached)
        (*s->vm)->DetachCurrentThread(s->vm);
}

static void report_tailscale(uintptr_t instance, int phase, const char *detail, int size)
{
    vpn_session *s = (vpn_session *)instance;
    int attached;
    JNIEnv *env = callback_env(s->vm, &attached);
    if (!env)
        return;
    jbyteArray text = size > 0 ? (*env)->NewByteArray(env, size) : NULL;
    if (text)
        (*env)->SetByteArrayRegion(env, text, 0, size, (const jbyte *)detail);
    if (!clear_exception(env))
        (*env)->CallVoidMethod(env, s->platform, s->tailscale, phase, text);
    clear_exception(env);
    if (text)
        (*env)->DeleteLocalRef(env, text);
    if (attached)
        (*s->vm)->DetachCurrentThread(s->vm);
}

static void release_session(JNIEnv *env, vpn_session *s)
{
    if (s->platform)
        (*env)->DeleteGlobalRef(env, s->platform);
    free(s);
}

JNIEXPORT jboolean JNICALL
Java_top_yukonga_mishka_service_EmbeddedVpnNative_prepare(JNIEnv *env, jobject self)
{
    return mishkaPrepareVPN() == 1;
}

JNIEXPORT jstring JNICALL
Java_top_yukonga_mishka_service_EmbeddedVpnNative_start(JNIEnv *env, jobject self, jstring config,
                                                        jint tun_fd, jint http_fd, jobject platform)
{
    pthread_mutex_lock(&lifecycle);
    jstring result = NULL;
    if (active)
    {
        result = (*env)->NewStringUTF(env, "error: VPN already running");
        goto done;
    }
    vpn_session *s = calloc(1, sizeof(*s));
    if (!s)
    {
        result = (*env)->NewStringUTF(env, "error: unable to allocate VPN session");
        goto done;
    }
    if ((*env)->GetJavaVM(env, &s->vm) != JNI_OK)
        goto failed;
    s->platform = (*env)->NewGlobalRef(env, platform);
    if (!s->platform)
        goto failed;
    jclass cls = (*env)->GetObjectClass(env, platform);
    if (!cls)
        goto failed;
    s->protect = (*env)->GetMethodID(env, cls, "protectSocket", "(I)Z");
    if (!s->protect)
        goto failed;
    s->owner_uid = (*env)->GetMethodID(env, cls, "ownerUid", "(ILjava/lang/String;Ljava/lang/String;)I");
    if (!s->owner_uid)
        goto failed;
    s->package_name = (*env)->GetMethodID(env, cls, "packageForUid", "(I)Ljava/lang/String;");
    if (!s->package_name)
        goto failed;
    s->startup = (*env)->GetMethodID(env, cls, "reportStartup", "(I[BII)V");
    if (!s->startup)
        goto failed;
    s->tailscale = (*env)->GetMethodID(env, cls, "reportTailscale", "(I[B)V");
    if (!s->tailscale)
        goto failed;
    s->callbacks = (vpn_callbacks){(uintptr_t)s, protect_socket, lookup_owner, report_startup, report_tailscale};
    // JNI modified UTF-8 无法透传代理名中的非 BMP 字符。用 Java 的标准 UTF-8 编码。
    jclass str = (*env)->FindClass(env, "java/lang/String");
    if (!str)
        goto failed;
    jmethodID encode = (*env)->GetMethodID(env, str, "getBytes", "(Ljava/lang/String;)[B");
    if (!encode)
        goto failed;
    jmethodID decode = (*env)->GetMethodID(env, str, "<init>", "([BLjava/lang/String;)V");
    if (!decode)
        goto failed;
    jstring utf8 = (*env)->NewStringUTF(env, "UTF-8");
    if (!utf8)
        goto failed;
    jbyteArray bytes = (*env)->CallObjectMethod(env, config, encode, utf8);
    if (!bytes || (*env)->ExceptionCheck(env))
        goto failed;
    jsize len = (*env)->GetArrayLength(env, bytes);
    char *payload = malloc((size_t)len + 1);
    if (!payload)
        goto failed;
    (*env)->GetByteArrayRegion(env, bytes, 0, len, (jbyte *)payload);
    if ((*env)->ExceptionCheck(env))
    {
        free(payload);
        goto failed;
    }
    payload[len] = '\0';
    char *answer = mishkaStartVPN(payload, tun_fd, http_fd, (uintptr_t)&s->callbacks);
    free(payload);
    if (!answer)
        goto failed;
    int started = strncmp(answer, "error: ", 7) != 0;
    size_t n = strlen(answer);
    jbyteArray text = (*env)->NewByteArray(env, (jsize)n);
    if (text)
    {
        (*env)->SetByteArrayRegion(env, text, 0, (jsize)n, (const jbyte *)answer);
        if (!(*env)->ExceptionCheck(env))
            result = (*env)->NewObject(env, str, decode, text, utf8);
    }
    mishkaFreeString(answer);
    if (started && result)
        active = s;
    else
    {
        if (started)
            mishkaStopVPN();
        release_session(env, s);
    }
    goto done;
failed:
    release_session(env, s);
    if (!(*env)->ExceptionCheck(env))
        result = (*env)->NewStringUTF(env, "error: unable to prepare VPN callbacks");
done:
    pthread_mutex_unlock(&lifecycle);
    return result;
}

JNIEXPORT void JNICALL
Java_top_yukonga_mishka_service_EmbeddedVpnNative_stop(JNIEnv *env, jobject self)
{
    mishkaStopVPN();
    pthread_mutex_lock(&lifecycle);
    if (active)
    {
        release_session(env, active);
        active = NULL;
    }
    pthread_mutex_unlock(&lifecycle);
}

JNIEXPORT jboolean JNICALL
Java_top_yukonga_mishka_service_EmbeddedVpnNative_prepareTailscaleProbe(JNIEnv *env, jobject self, jlong token)
{
    return mishkaPrepareTailscaleProbe(token) != 0;
}

JNIEXPORT jlong JNICALL
Java_top_yukonga_mishka_service_EmbeddedVpnNative_runTailscaleProbe(JNIEnv *env, jobject self, jlong token, jbyteArray id, jbyteArray address)
{
    jsize idSize = (*env)->GetArrayLength(env, id);
    jsize addressSize = (*env)->GetArrayLength(env, address);
    jbyte *idBytes = (*env)->GetByteArrayElements(env, id, NULL);
    if (!idBytes)
        return -1;
    jbyte *addressBytes = (*env)->GetByteArrayElements(env, address, NULL);
    if (!addressBytes) {
        (*env)->ReleaseByteArrayElements(env, id, idBytes, JNI_ABORT);
        return -1;
    }
    jlong result = mishkaRunTailscaleProbe(token, (char *)idBytes, idSize, (char *)addressBytes, addressSize);
    (*env)->ReleaseByteArrayElements(env, address, addressBytes, JNI_ABORT);
    (*env)->ReleaseByteArrayElements(env, id, idBytes, JNI_ABORT);
    return result;
}

JNIEXPORT void JNICALL
Java_top_yukonga_mishka_service_EmbeddedVpnNative_cancelTailscaleProbe(JNIEnv *env, jobject self, jlong token)
{
    mishkaCancelTailscaleProbe(token);
}

JNIEXPORT jint JNICALL
Java_top_yukonga_mishka_service_EmbeddedVpnNative_createHttpListener(JNIEnv *env, jobject self)
{
    uint8_t octets[3];
    if (getrandom(octets, sizeof(octets), 0) != sizeof(octets))
        return -1;
    uint32_t ip = 127u << 24 | (1u + octets[0] % 199u) << 16 |
                  (1u + octets[1] % 199u) << 8 | (1u + octets[2] % 199u);
    struct sockaddr_in addr = {.sin_family = AF_INET, .sin_addr.s_addr = htonl(ip)};
    int fd = socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0)
        return -1;
    if (bind(fd, (struct sockaddr *)&addr, sizeof(addr)) || listen(fd, SOMAXCONN))
    {
        close(fd);
        return -1;
    }
    return fd;
}

static int listener_address(int fd, struct sockaddr_in *address)
{
    socklen_t len = sizeof(*address);
    return getsockname(fd, (struct sockaddr *)address, &len) == 0 && len == sizeof(*address) && address->sin_family == AF_INET;
}

JNIEXPORT jstring JNICALL
Java_top_yukonga_mishka_service_EmbeddedVpnNative_httpListenerAddress(JNIEnv *env, jobject self, jint fd)
{
    struct sockaddr_in address;
    char host[INET_ADDRSTRLEN];
    if (!listener_address(fd, &address) || !inet_ntop(AF_INET, &address.sin_addr, host, sizeof(host)))
        return NULL;
    return (*env)->NewStringUTF(env, host);
}

JNIEXPORT jint JNICALL
Java_top_yukonga_mishka_service_EmbeddedVpnNative_httpListenerPort(JNIEnv *env, jobject self, jint fd)
{
    struct sockaddr_in address;
    return listener_address(fd, &address) ? ntohs(address.sin_port) : -1;
}
