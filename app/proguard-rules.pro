# Keep line numbers for readable crash reports
-keepattributes SourceFile,LineNumberTable
# VpnService is instantiated by the system via the manifest
-keep class com.flowguard.app.vpn.SpeedControlVpnService { *; }
-dontwarn kotlin.**
