package com.iolmoapp.redeye;

import android.os.ParcelFileDescriptor;

oneway interface IRedEyeShizukuCallback {
    void onVolumeChordBlankRequest() = 1;
    void onVolumeWakeRequest() = 2;
    void onPowerKeyBlankRequest() = 3;
    void onPowerKeyWakeRequest() = 4;
    void onScreenshotCaptured(in ParcelFileDescriptor pngPipe) = 5;
}
