# Keep Room entities, DAOs, and core-engine models
-keep class com.moneyremember.autoledger.data.db.** { *; }
-keep class com.moneyremember.engine.model.** { *; }
-keep class com.moneyremember.engine.update.** { *; }
-keep class * extends androidx.room.RoomDatabase
-dontwarn org.jetbrains.annotations.**

# Keep zip4j encrypted bill archive extractor
-keep class net.lingala.zip4j.** { *; }
-dontwarn net.lingala.zip4j.**

# Keep ONNX Runtime Java/JNI bindings for offline PaddleOCR PP-OCRv4
-keep class ai.onnxruntime.** { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}
-dontwarn ai.onnxruntime.**

# Keep Shizuku API, Provider, AIDL interface, and remote UserService constructors
-keep class rikka.shizuku.** { *; }
-keep class moe.shizuku.** { *; }
-keep class com.moneyremember.autoledger.shizuku.** { *; }
-dontwarn rikka.shizuku.**
-dontwarn moe.shizuku.**
