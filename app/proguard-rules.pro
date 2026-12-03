# Readable crash logs (they are uploaded and read later).
-keepattributes SourceFile,LineNumberTable

# Onyx SDK: reflection and native code throughout; keep it whole (from Notable's rules).
-keep class com.onyx.** { *; }
-dontwarn com.onyx.**
-keep class com.alibaba.fastjson2.** { *; }
-dontwarn com.alibaba.fastjson2.**
-dontwarn org.joda.convert.**
-dontwarn java.lang.management.**

# okhttp (transitive, via the Onyx SDK) optional TLS providers.
-dontwarn org.bouncycastle.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**
