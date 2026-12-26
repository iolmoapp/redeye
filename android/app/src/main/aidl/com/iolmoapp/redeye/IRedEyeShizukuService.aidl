package com.iolmoapp.redeye;

import com.iolmoapp.redeye.IRedEyeShizukuCallback;

interface IRedEyeShizukuService {
    // Reserved destroy transaction code required by Shizuku server
    void destroy() = 16777114;

    void exit() = 1;
    boolean disableDoze(String packageName) = 2;
    boolean enableDoze() = 3;
    boolean whitelistPackage(String packageName) = 4;
    boolean isDozeDisabled() = 5;
    int getUid() = 6;
    boolean setDisplayPower(boolean on) = 7;
    boolean isDisplayPowerSupported() = 8;
    void registerClient(IBinder clientToken, IRedEyeShizukuCallback callback) = 9;
    void unregisterClient() = 10;
    boolean startVolumeKeyMonitor() = 11;
    void stopVolumeKeyMonitor() = 12;
    void notifySystemSleepReset() = 13;
    boolean collapseStatusBar() = 14;
    boolean startPowerKeyGrab() = 15;
    void stopPowerKeyGrab() = 16;
    String getPowerKeyGrabStatus() = 17;
    void setKeepScreenOn(boolean keepScreenOn) = 18;
    byte[] readScreenshotChunk(long shotId, int offset, int maxLength) = 19;
    void clearScreenshotBuffer(long shotId) = 20;
    String saveScreenshotDirect(long shotId) = 21;
}
