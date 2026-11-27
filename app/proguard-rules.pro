# Keep Room entities, DAOs, and core-engine models
-keep class com.moneyremember.autoledger.data.db.** { *; }
-keep class com.moneyremember.engine.model.** { *; }
-keep class com.moneyremember.engine.update.** { *; }
-keep class * extends androidx.room.RoomDatabase
-dontwarn org.jetbrains.annotations.**

# Keep zip4j encrypted bill archive extractor
-keep class net.lingala.zip4j.** { *; }
-dontwarn net.lingala.zip4j.**
