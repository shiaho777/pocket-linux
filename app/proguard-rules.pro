
-keep class kotlin.Metadata { *; }

-keep class dev.pocketlinux.data.model.** { *; }
-keep class dev.pocketlinux.data.repository.InstallInfo { *; }

-keep class androidx.compose.** { *; }
-dontwarn androidx.compose.**

-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory {}
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler {}
-keepclassmembers class kotlinx.coroutines.** {
    volatile <fields>;
}

-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class dev.pocketlinux.**$$serializer { *; }
-keepclassmembers class dev.pocketlinux.** {
    *** Companion;
}
-keepclasseswithmembers class dev.pocketlinux.** {
    kotlinx.serialization.KSerializer serializer(...);
}

-dontwarn okhttp3.**
-dontwarn okio.**
-keep class okhttp3.** { *; }
-keep interface okhttp3.** { *; }

-keep class org.apache.commons.compress.** { *; }
-dontwarn org.apache.commons.compress.**

-keep class com.github.luben.zstd.** { *; }
-dontwarn com.github.luben.zstd.**

-keepclasseswithmembernames class * {
    native <methods>;
}

-keepclassmembers class **.R$* {
    public static <fields>;
}

-keep class dev.pocketlinux.BuildConfig { *; }

-keep class * extends androidx.lifecycle.ViewModel {
    <init>();
}

-keep class * extends android.app.Service { *; }

-keep class * implements android.os.Parcelable {
    public static final android.os.Parcelable$Creator *;
}

-keepattributes Signature
-keepattributes Exceptions
-keepattributes SourceFile,LineNumberTable

-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
    public static int i(...);
}

-optimizations !code/simplification/arithmetic,!code/simplification/cast,!field/*,!class/merging/*
-optimizationpasses 5
-allowaccessmodification
