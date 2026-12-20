package com.iolmoapp.redeye;

interface IRedEyeShizukuService {
    // Reserved destroy transaction code required by Shizuku server
    void destroy() = 16777114;

    void exit() = 1;
    boolean disableDoze(String packageName) = 2;
    boolean enableDoze() = 3;
    boolean whitelistPackage(String packageName) = 4;
    boolean isDozeDisabled() = 5;
    int getUid() = 6;
}
