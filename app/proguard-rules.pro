# Don't obfuscate names for clearer MediaCodec / crash diagnostics
-dontobfuscate

# Keep Gson-serialized AppleCast models
-keep class com.limelight.applecast.discovery.AppleCastInfoResponse { *; }
-keep class com.limelight.applecast.discovery.TailscaleDevicesResponse { *; }
-keep class com.limelight.applecast.discovery.TailscaleDevice { *; }
-keep class com.limelight.applecast.discovery.NetBirdPeer { *; }

# Okio / OkHttp
-dontwarn java.nio.file.*
-dontwarn org.codehaus.mojo.animal_sniffer.IgnoreJRERequirement
-dontwarn okio.**
