/**
 * agent.27 — optional MsQuic JNI (`liblanquic`).
 *
 * Build (when MsQuic is vendored):
 *   1. Clone https://github.com/microsoft/msquic and build for Android ABIs.
 *   2. Set MSQUIC_ROOT to the install prefix (include/ + lib/).
 *   3. Enable externalNativeBuild in android/build.gradle.
 *
 * Phase 1 ships without linking: Kotlin [QuicNative] treats missing .so as stub.
 * This folder holds the future bridge; a no-op probe is provided for local NDK smoke tests.
 */
#include <jni.h>
#include <stdint.h>

extern "C" {

JNIEXPORT jint JNICALL
Java_expo_modules_lantransport_QuicNative_nativeProbe(JNIEnv *, jclass) {
  /* Return 0 until MsQuic listener is wired; Kotlin treats !=1 as not ready. */
  return 0;
}

JNIEXPORT jint JNICALL
Java_expo_modules_lantransport_QuicNative_nativeStartListener(
    JNIEnv *, jclass, jint, jbyteArray, jbyteArray) {
  return -1;
}

JNIEXPORT jint JNICALL
Java_expo_modules_lantransport_QuicNative_nativeStopListener(JNIEnv *, jclass) {
  return 0;
}

JNIEXPORT jstring JNICALL
Java_expo_modules_lantransport_QuicNative_nativeDial(
    JNIEnv *env, jclass, jstring, jint, jstring) {
  return nullptr;
}

JNIEXPORT jint JNICALL
Java_expo_modules_lantransport_QuicNative_nativeSend(
    JNIEnv *, jclass, jstring, jbyteArray) {
  return -1;
}

JNIEXPORT jint JNICALL
Java_expo_modules_lantransport_QuicNative_nativeClose(JNIEnv *, jclass, jstring) {
  return 0;
}

}  // extern "C"
