-dontwarn com.google.errorprone.annotations.**
-dontwarn javax.annotation.**

# ONNX Runtime's native code looks up these classes and members by name
-keep class ai.onnxruntime.** { *; }
