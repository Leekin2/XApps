-keep class io.github.leekin2.xsecurity.XSecurityModule { <init>(); public *; }
-keep class io.github.leekin2.xsecurity.XAodModule { *; }
-keep enum io.github.leekin2.xsecurity.LockKits$Grid { *; }
-keep class io.github.leekin2.xapps.GameInstallReceiver { *; }
-dontwarn io.github.libxposed.**
-keep class io.github.libxposed.service.** { *; }
# DexKit is driven from native code.
-keep class org.luckypray.dexkit.** { *; }
-keep class io.github.leekin2.xsecurity.XSecurityApp { *; }
