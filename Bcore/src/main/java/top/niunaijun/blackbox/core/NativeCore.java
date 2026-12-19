package top.niunaijun.blackbox.core;


import android.os.Process;
import android.util.Log;

import androidx.annotation.Keep;

import java.io.File;
import java.lang.reflect.Method;
import java.util.List;

import dalvik.system.DexFile;
import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.app.BActivityThread;
import top.niunaijun.blackbox.utils.compat.DexFileCompat;

import top.niunaijun.blackbox.core.system.JarManager;
import top.niunaijun.blackbox.core.xposed.VirtualRootManager;
import top.niunaijun.blackbox.utils.Slog;


public class NativeCore {
    public static final String TAG = "NativeCore";
    private static volatile boolean nativeInitialized;

    static {

        System.loadLibrary("blackbox");
    }

    public static boolean isVirtualRootEnabled() {
        return VirtualRootManager.isCurrentProcessEnabledSafe();
    }

    public static void init(int apiLevel) {
        try {
            nativeInit(apiLevel);
            nativeInitialized = true;
        } catch (Throwable failure) {
            // Never let native/virtual-root init break guest startup;
            // degrade to baseline (virtual root off) instead.
            Log.w(TAG, "NativeCore init failed; continuing without it", failure);
            nativeInitialized = false;
            return;
        }
        updateVirtualRootState(isVirtualRootEnabled());
    }

    /**
     * Tell native code whether this guest opted into virtual su. The
     * libc execve hook is only installed for opted-in guests, restoring
     * baseline native behaviour for everyone else. Must be called
     * before enableIO() for the gate to take effect.
     */
    public static void updateSuHookOptedIn(boolean optedIn) {
        if (nativeInitialized) {
            try {
                nativeSetSuHookOptedIn(optedIn);
            } catch (Throwable failure) {
                Log.w(TAG, "Unable to set su hook opt-in flag", failure);
            }
        }
    }

    @Keep
    private static native void nativeInit(int apiLevel);

    @Keep
    private static native void nativeSetVirtualRootEnabled(boolean enabled, boolean oneShot);

    @Keep
    private static native void nativeSetSuHookOptedIn(boolean optedIn);

    /**
     * Initialize LSPlant in this process. Returns {@code null} on
     * success, otherwise the native failure reason (symbol miss,
     * inline-hook failure, ...). Only call for guests that opted into
     * hooks/modules; baseline guests never pay for it.
     */
    @Keep
    public static native String initLsPlant();

    private static volatile String lsPlantInitError;
    private static volatile boolean lsPlantInitAttempted;
    private static volatile boolean lsPlantInitSucceeded;

    /**
     * Idempotent LSPlant init; returns null or an "ok ..." detail on
     * success (native reports which symbol-resolution strategies were
     * used), else the failure reason.
     */
    public static String ensureLsPlantInitialized() {
        if (lsPlantInitAttempted && lsPlantInitSucceeded) return lsPlantInitError;
        try {
            lsPlantInitError = initLsPlant();
        } catch (Throwable failure) {
            lsPlantInitError = failure.getClass().getSimpleName()
                    + ": " + failure.getMessage();
            Log.w(TAG, "LSPlant init failed", failure);
        }
        lsPlantInitAttempted = true;
        lsPlantInitSucceeded = lsPlantInitError == null
                || lsPlantInitError.startsWith("ok");
        return lsPlantInitError;
    }

    @Keep
    public static native Method hookMethod(Method target, Object hooker, Method callback);

    @Keep
    public static native boolean unhookMethod(Method target);

    @Keep
    public static native boolean deoptimizeMethod(Method target);

    public static void updateVirtualRootState(boolean enabled) {
        updateVirtualRootState(enabled, false);
    }

    public static void updateVirtualRootState(boolean enabled, boolean oneShot) {
        if (nativeInitialized) {
            try {
                nativeSetVirtualRootEnabled(enabled, oneShot);
            } catch (Throwable failure) {
                Log.w(TAG, "Unable to update virtual root native state", failure);
            }
        }
    }

    public static native void enableIO();

    public static native void addIORule(String targetPath, String relocatePath);

    public static native void hideXposed();

    public static native boolean disableHiddenApi();
    
    public static native boolean disableResourceLoading();

    public static native void setDeviceSpoof(
            String manufacturer,
            String brand,
            String model,
            String device,
            String product,
            String fingerprint,
            String serial
    );


    @Keep
    public static int getCallingUid(int origCallingUid) {
        try {
            
            if (origCallingUid > 0 && origCallingUid < Process.FIRST_APPLICATION_UID)
                return origCallingUid;
            
            if (origCallingUid > Process.LAST_APPLICATION_UID)
                return origCallingUid;

            if (origCallingUid == BlackBoxCore.getHostUid()) {
                
                String appPackageName = BlackBoxCore.getAppPackageName();
                if (appPackageName != null && appPackageName.equals("com.google.android.gms")){
                    
                }
                
                
                
                if (appPackageName != null && appPackageName.equals("com.google.android.webview")){
                    return Process.myUid();
                }
                
                
                try {
                    int callingBUid = BlackBoxCore.getCallingBUid();
                    if (callingBUid > 0 && callingBUid < Process.LAST_APPLICATION_UID) {
                        return callingBUid;
                    }
                } catch (Exception e) {
                    Log.w(TAG, "Error getting calling BUid: " + e.getMessage());
                }
                
                
                try {
                    StackTraceElement[] stackTrace = Thread.currentThread().getStackTrace();
                    for (StackTraceElement element : stackTrace) {
                        String className = element.getClassName();
                        String methodName = element.getMethodName();
                        
                        
                        if ((className.contains("Settings") || className.contains("FeatureFlag")) &&
                            (methodName.contains("getString") || methodName.contains("getInt") || 
                             methodName.contains("getLong") || methodName.contains("getFloat"))) {
                            
                            Log.d(TAG, "System settings access detected, using system UID to prevent mismatch");
                            
                            return Process.SYSTEM_UID; 
                        }
                    }
                } catch (Exception e) {
                    Log.w(TAG, "Error analyzing stack trace for UID resolution: " + e.getMessage());
                }
                
                
                return BlackBoxCore.getHostUid();
            }
            return origCallingUid;
        } catch (Exception e) {
            Log.e(TAG, "Error in getCallingUid: " + e.getMessage());
            
            return Process.myUid();
        }
    }

    @Keep
    public static String redirectPath(String path) {
        return IOCore.get().redirectPath(path);
    }

    @Keep
    public static File redirectPath(File path) {
        return IOCore.get().redirectPath(path);
    }

    @Keep
    public static long[] loadEmptyDex() {
        try {
            File emptyJar = JarManager.getInstance().getEmptyJar();
            if (emptyJar == null) {
                Log.w(TAG, "Empty JAR not available, attempting sync initialization");
                JarManager.getInstance().initializeSync();
                emptyJar = JarManager.getInstance().getEmptyJar();
            }
            
            if (emptyJar == null || !emptyJar.exists()) {
                Log.e(TAG, "Empty JAR file not found or invalid");
                return new long[]{};
            }
            
            DexFile dexFile = new DexFile(emptyJar);
            List<Long> cookies = DexFileCompat.getCookies(dexFile);
            long[] longs = new long[cookies.size()];
            for (int i = 0; i < cookies.size(); i++) {
                longs[i] = cookies.get(i);
            }
            Log.d(TAG, "Successfully loaded empty DEX with " + cookies.size() + " cookies");
            return longs;
        } catch (Exception e) {
            Log.e(TAG, "Failed to load empty DEX", e);
        }
        return new long[]{};
    }
    
    
    private static long[] createFallbackEmptyDex() {
        try {
            Slog.d(TAG, "Creating fallback empty DEX");
            
            
            
            byte[] emptyDexBytes = createMinimalDexBytes();
            
            
            File tempDexFile = File.createTempFile("fallback_empty", ".dex");
            tempDexFile.deleteOnExit();
            
            java.io.FileOutputStream fos = new java.io.FileOutputStream(tempDexFile);
            fos.write(emptyDexBytes);
            fos.close();
            
            
            DexFile dexFile = new DexFile(tempDexFile);
            List<Long> cookies = DexFileCompat.getCookies(dexFile);
            
            if (cookies != null && !cookies.isEmpty()) {
                long[] longs = new long[cookies.size()];
                for (int i = 0; i < cookies.size(); i++) {
                    longs[i] = cookies.get(i);
                }
                
                Slog.d(TAG, "Successfully created fallback empty DEX with " + cookies.size() + " cookies");
                return longs;
            }
            
        } catch (Exception e) {
            Slog.e(TAG, "Error creating fallback empty DEX: " + e.getMessage());
        }
        
        
        Slog.w(TAG, "Returning empty DEX array as last resort");
        return new long[]{};
    }
    
    
    private static byte[] createMinimalDexBytes() {
        
        
        
        
        
        byte[] dexHeader = {
            'd', 'e', 'x', '\n',  
            0x30, 0x33, 0x35, 0x00,  
            0x00, 0x00, 0x00, 0x00,  
            0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,  
            0x00, 0x00, 0x00, 0x00,  
            0x70, 0x00, 0x00, 0x00,  
            0x00, 0x00, 0x00, 0x00,  
            0x00, 0x00, 0x00, 0x00,  
            0x00, 0x00, 0x00, 0x00,  
            0x00, 0x00, 0x00, 0x00,  
            0x00, 0x00, 0x00, 0x00,  
            0x00, 0x00, 0x00, 0x00,  
            0x00, 0x00, 0x00, 0x00,  
            0x00, 0x00, 0x00, 0x00,  
            0x00, 0x00, 0x00, 0x00,  
            0x00, 0x00, 0x00, 0x00,  
            0x00, 0x00, 0x00, 0x00,  
            0x00, 0x00, 0x00, 0x00,  
            0x00, 0x00, 0x00, 0x00,  
            0x00, 0x00, 0x00, 0x00,  
            0x00, 0x00, 0x00, 0x00,  
            0x00, 0x00, 0x00, 0x00,  
            0x00, 0x00, 0x00, 0x00,  
            0x00, 0x00, 0x00, 0x00   
        };
        
        return dexHeader;
    }
}
