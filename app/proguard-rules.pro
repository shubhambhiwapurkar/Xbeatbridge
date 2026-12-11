# MediaPipe LLM Inference calls back into Java from native code and reads its options as
# protobuf-lite messages by reflection: keep them as they are.
-keep class com.google.mediapipe.** { *; }
-dontwarn com.google.mediapipe.**
-keep class com.google.protobuf.** { *; }
-dontwarn com.google.protobuf.**
# AutoValue builders used by the MediaPipe options.
-dontwarn javax.lang.model.**
-dontwarn com.google.auto.value.**
