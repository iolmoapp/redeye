# Keep Android manifest components & custom views referenced by class name
-keep class com.iolmoapp.redeye.MainActivity { *; }
-keep class com.iolmoapp.redeye.RedEyeService { *; }
-keep class com.iolmoapp.redeye.RedEyeTileService { *; }
-keep class com.iolmoapp.redeye.RedEyeScreenOffTileService { *; }
-keep class com.iolmoapp.redeye.TileTrampolineActivity { *; }

# Keep Shizuku UserService, AIDL interfaces, reflection bridge, and Shizuku API classes intact under R8
-keep class com.iolmoapp.redeye.RedEyeShizukuService { *; }
-keep class com.iolmoapp.redeye.DisplayPowerBridge { *; }
-keep class com.iolmoapp.redeye.IRedEyeShizukuService { *; }
-keep class com.iolmoapp.redeye.IRedEyeShizukuService$* { *; }
-keep class com.iolmoapp.redeye.IRedEyeShizukuCallback { *; }
-keep class com.iolmoapp.redeye.IRedEyeShizukuCallback$* { *; }
-keep class rikka.shizuku.** { *; }
-keep class rikka.sui.** { *; }
-keep class moe.shizuku.api.** { *; }
