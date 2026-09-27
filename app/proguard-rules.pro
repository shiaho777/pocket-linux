
-keep class kotlin.Metadata { *; }

-keep class dev.pocketlinux.data.model.** { *; }
-keep class dev.pocketlinux.data.repository.InstallInfo { *; }

# No blanket keep for androidx.compose.**: it kept all ~2000 icon objects in
# material-icons-extended plus the entire framework alive (~10MB+ of dex for
# ~20 used icons). The Compose AARs ship consumer rules that cover the
# compiler-generated references the runtime actually needs.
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

# Direct-call libraries need -dontwarn only, not -keep: nothing reaches them
# by reflection. Keeping them whole defeated R8 tree-shaking (okhttp,
# commons-compress' dozen archive format handlers, zstd-jni's encoder side).
-dontwarn okhttp3.**
-dontwarn okio.**

-dontwarn org.apache.commons.compress.**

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

-optimizations !code/simplification/arithmetic,!code/simplification/cast
-optimizationpasses 5
-allowaccessmodification
