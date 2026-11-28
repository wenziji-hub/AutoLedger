# Keep Room entities, DAOs, and core-engine models
-keep class com.moneyremember.autoledger.data.db.** { *; }
-keep class com.moneyremember.engine.model.** { *; }
-keep class com.moneyremember.engine.update.** { *; }
-keep class * extends androidx.room.RoomDatabase
-dontwarn org.jetbrains.annotations.**

# Keep zip4j encrypted bill archive extractor
-keep class net.lingala.zip4j.** { *; }
-dontwarn net.lingala.zip4j.**

# Keep ML Kit offline Chinese OCR and native JNI bindings
-keep class com.google.mlkit.** { *; }
-keep class com.google.android.gms.internal.** { *; }
-keep class com.google.android.libraries.vision.** { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}
-dontwarn com.google.mlkit.**
-dontwarn com.google.android.gms.**
-dontwarn com.google.android.libraries.vision.**

# Keep Shizuku API, Provider, AIDL interface, and remote UserService constructors
-keep class rikka.shizuku.** { *; }
-keep class moe.shizuku.** { *; }
-keep class com.moneyremember.autoledger.shizuku.** { *; }
-dontwarn rikka.shizuku.**
-dontwarn moe.shizuku.**
