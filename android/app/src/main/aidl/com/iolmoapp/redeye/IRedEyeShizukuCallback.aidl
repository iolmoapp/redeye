package com.iolmoapp.redeye;

oneway interface IRedEyeShizukuCallback {
    void onVolumeChordBlankRequest() = 1;
    void onVolumeWakeRequest() = 2;
    void onPowerKeyBlankRequest() = 3;
    void onPowerKeyWakeRequest() = 4;
    void onScreenshotReady(long shotId, int totalBytes, String error) = 5;
}
