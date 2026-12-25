#include <jni.h>
#include <stdlib.h>
#include <string.h>

#include "libmihomo.h"

static char *jstring_to_cstr(JNIEnv *env, jstring s)
{
    if (!s)
        return NULL;
    const char *tmp = (*env)->GetStringUTFChars(env, s, NULL);
    if (!tmp)
        return NULL;
    char *copy = strdup(tmp);
    (*env)->ReleaseStringUTFChars(env, s, tmp);
    return copy;
}

static jstring go_cstr_to_jstring(JNIEnv *env, char *s)
{
    if (!s)
        return NULL;
    jstring out = (*env)->NewStringUTF(env, s);
    mishkaFreeString(s);
    return out;
}

JNIEXPORT void JNICALL
Java_top_yukonga_mishka_data_bridge_MishkaCoreBridge_nativeCoreInit(
    JNIEnv *env, jclass clazz, jstring jHomeDir, jstring jUserAgent)
{
    char *homeDir = jstring_to_cstr(env, jHomeDir);
    char *userAgent = jstring_to_cstr(env, jUserAgent);
    mishkaCoreInit(homeDir ? homeDir : "", userAgent ? userAgent : "");
    free(homeDir);
    free(userAgent);
}

JNIEXPORT jstring JNICALL
Java_top_yukonga_mishka_data_bridge_MishkaCoreBridge_nativeFetchAndValid(
    JNIEnv *env, jclass clazz,
    jstring jWorkDir, jstring jUrl, jboolean jForce, jstring jProfileEgress, jstring jUserAgent,
    jint jToken)
{
    char *workDir = jstring_to_cstr(env, jWorkDir);
    char *url = jstring_to_cstr(env, jUrl);
    char *profileEgress = jstring_to_cstr(env, jProfileEgress);
    char *userAgent = jstring_to_cstr(env, jUserAgent);

    char *result = mishkaFetchAndValid(
        workDir ? workDir : "",
        url ? url : "",
        jForce ? 1 : 0,
        profileEgress ? profileEgress : (jProfileEgress ? "" : NULL),
        userAgent ? userAgent : "",
        (int)jToken);

    free(workDir);
    free(url);
    free(profileEgress);
    free(userAgent);

    return go_cstr_to_jstring(env, result);
}

JNIEXPORT void JNICALL
Java_top_yukonga_mishka_data_bridge_MishkaCoreBridge_nativePrepareFetch(
    JNIEnv *env, jclass clazz, jint token)
{
    mishkaPrepareFetch((int)token);
}

JNIEXPORT void JNICALL
Java_top_yukonga_mishka_data_bridge_MishkaCoreBridge_nativeCancel(
    JNIEnv *env, jclass clazz, jint jToken)
{
    mishkaCancel((int)jToken);
}

JNIEXPORT jstring JNICALL
Java_top_yukonga_mishka_data_bridge_MishkaCoreBridge_nativeQueryProgress(
    JNIEnv *env, jclass clazz, jint jToken)
{
    char *progress = mishkaQueryProgress((int)jToken);
    return go_cstr_to_jstring(env, progress);
}

JNIEXPORT void JNICALL
Java_top_yukonga_mishka_data_bridge_MishkaCoreBridge_nativeSetAgeSecretKey(
    JNIEnv *env, jclass clazz, jstring jKey)
{
    char *key = jstring_to_cstr(env, jKey);
    mishkaSetAgeSecretKey(key ? key : "");
    free(key);
}

JNIEXPORT jstring JNICALL
Java_top_yukonga_mishka_data_bridge_MishkaCoreBridge_nativeGenAgeKeyPair(
    JNIEnv *env, jclass clazz)
{
    char *result = mishkaGenAgeKeyPair();
    return go_cstr_to_jstring(env, result);
}

JNIEXPORT jstring JNICALL
Java_top_yukonga_mishka_data_bridge_MishkaCoreBridge_nativeGenAgeHybridKeyPair(
    JNIEnv *env, jclass clazz)
{
    char *result = mishkaGenAgeHybridKeyPair();
    return go_cstr_to_jstring(env, result);
}

JNIEXPORT jstring JNICALL
Java_top_yukonga_mishka_data_bridge_MishkaCoreBridge_nativeUpdateSystemDns(
    JNIEnv *env, jclass clazz, jlong handle, jstring jServers, jstring jInterface, jstring jGateway)
{
    const char *servers = (*env)->GetStringUTFChars(env, jServers, NULL);
    if (!servers)
        return NULL;
    char *result = NULL;
    const char *iface = (*env)->GetStringUTFChars(env, jInterface, NULL);
    if (iface)
    {
        const char *gateway = (*env)->GetStringUTFChars(env, jGateway, NULL);
        if (gateway)
        {
            result = mishkaUpdateSystemDNS((char *)servers, (long long)handle, (char *)iface, (char *)gateway);
            (*env)->ReleaseStringUTFChars(env, jGateway, gateway);
        }
        (*env)->ReleaseStringUTFChars(env, jInterface, iface);
    }
    (*env)->ReleaseStringUTFChars(env, jServers, servers);
    return go_cstr_to_jstring(env, result);
}

JNIEXPORT jstring JNICALL
Java_top_yukonga_mishka_data_bridge_MishkaCoreBridge_nativeMergeSubscriptionInfo(
    JNIEnv *env, jclass clazz, jstring jSeed, jstring jDestination)
{
    const char *seed = (*env)->GetStringUTFChars(env, jSeed, NULL);
    if (!seed)
        return NULL;
    const char *destination = (*env)->GetStringUTFChars(env, jDestination, NULL);
    char *result = NULL;
    if (destination)
    {
        result = mishkaMergeSubscriptionInfo((char *)seed, (char *)destination);
        (*env)->ReleaseStringUTFChars(env, jDestination, destination);
    }
    (*env)->ReleaseStringUTFChars(env, jSeed, seed);
    return go_cstr_to_jstring(env, result);
}
