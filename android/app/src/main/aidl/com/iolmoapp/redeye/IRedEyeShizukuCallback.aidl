package com.iolmoapp.redeye;

oneway interface IRedEyeShizukuCallback {
    void onVolumeChordBlankRequest() = 1;
    void onVolumeWakeRequest() = 2;
}
