# FlowGuard R8 / ProGuard rules
-keep class com.flowguard.app.vpn.** { *; }
-keep class com.flowguard.app.data.** { *; }
-keep class com.flowguard.app.network.** { *; }
-dontwarn javax.crypto.**
-dontwarn org.conscrypt.**
