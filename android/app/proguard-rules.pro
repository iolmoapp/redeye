# Keep Android manifest components & custom views referenced by class name
-keep class com.iolmoapp.redeye.MainActivity { *; }
-keep class com.iolmoapp.redeye.RedEyeService { *; }
-keep class com.iolmoapp.redeye.RedEyeTileService { *; }
-keep class com.iolmoapp.redeye.TileTrampolineActivity { *; }

# Keep Shizuku UserService, AIDL interface, and Shizuku API classes intact under R8
-keep class com.iolmoapp.redeye.RedEyeShizukuService { *; }
-keep class com.iolmoapp.redeye.IRedEyeShizukuService { *; }
-keep class com.iolmoapp.redeye.IRedEyeShizukuService$* { *; }
-keep class rikka.shizuku.** { *; }
-keep class rikka.sui.** { *; }
-keep class moe.shizuku.api.** { *; }
