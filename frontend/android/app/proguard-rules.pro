# Native WebRTC resolves Java callbacks and field names through JNI.
-keep class org.webrtc.** { *; }
# WebRTC loads JniInit by name from JNI_OnLoad before any session signalling.
-keep class org.jni_zero.** { *; }
