



#ifndef VIRTUALM_VMCORE_H
#define VIRTUALM_VMCORE_H

#include <jni.h>
#include <atomic>

#define VMCORE_CLASS "top/niunaijun/blackbox/core/NativeCore"

extern std::atomic<bool> virtualRootEnabled;
extern std::atomic<bool> virtualRootOnce;
// Set from Java before enableIO(): only guests that opted into virtual
// su get the libc execve hook (baseline guests stay unhooked).
extern std::atomic<bool> suHookOptedIn;

class BoxCore {
public:
    static JavaVM *getJavaVM();
    static int getApiLevel();
    static int getCallingUid(JNIEnv *env, int orig);
    static jstring redirectPathString(JNIEnv *env, jstring path);
    static jobject redirectPathFile(JNIEnv *env, jobject path);
    static jlongArray loadEmptyDex(JNIEnv *env);
};


#endif 
