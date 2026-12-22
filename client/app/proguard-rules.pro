# R8 / ProGuard rules for Mumla Walkie-Talkie Edition
# Ensures Rust JNI (OCB-AES128, X.509/PKCS#12, Opus/Speex audio), Protobuf, and Android components stay intact.

-dontobfuscate
-optimizations !code/simplification/arithmetic,!code/simplification/cast,!field/*,!class/merging/*

# 1. Unified Rust/Native JNI bindings (libmumla_native.so)
-keep class se.lublin.humla.audio.NativeAudio { *; }
-keep class se.lublin.humla.net.LinkNative { *; }
-keep class se.lublin.humla.net.ProbeNative { *; }
# Rust calls these back by name (jni_link.rs), so R8 must keep every callback method.
-keep interface se.lublin.humla.net.LinkCallbacks { *; }
-keep class * implements se.lublin.humla.net.LinkCallbacks { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}
-keepattributes *Annotation*,RuntimeVisibleAnnotations,Signature,InnerClasses,EnclosingMethod

# 2. Protocol Buffers (Mumble protocol messages)
-keep class se.lublin.humla.protobuf.** { *; }
-keep class com.google.protobuf.** { *; }

# 5. Android Fragments, Preferences, Parcelables, Views, Services, Receivers
-keep public class * extends androidx.fragment.app.Fragment { public <init>(); }
-keep public class * extends androidx.preference.Preference { public <init>(...); }
-keep public class * extends android.view.View {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
}
-keep class * implements android.os.Parcelable {
    public static final android.os.Parcelable$Creator *;
}

# 6. Keep Mumla fragments instantiated dynamically by class name (Fragment.instantiate)
-keep class se.lublin.mumla.channel.** { *; }
-keep class se.lublin.mumla.servers.** { *; }
-keep class se.lublin.mumla.preference.** { *; }

# 7. Silence harmless warnings for optional desktop/javax references in dependencies
-dontwarn java.lang.management.**
-dontwarn javax.naming.**
-dontwarn javax.annotation.**
-dontwarn org.ietf.jgss.**
-dontwarn sun.misc.Unsafe
