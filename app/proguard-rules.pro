# Keep JNI class/method names: native entry points are exported by their exact
# Java/Kotlin symbol names from libplayfair.so and libalac.so.
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}
-keep class com.weekd.miracastreceiver.airplay.handshake.FairPlay {
    native <methods>;
}
-keep class com.weekd.miracastreceiver.airplay.handshake.AlacDecoder {
    native <methods>;
}

# Huawei Cast+ calls Binder/JNI and framework integration classes by fixed names.
# Keep this small vendor SDK intact; R8 can still shrink unrelated app/dependency code.
-keep class com.huawei.** { *; }

# dd-plist uses class-based parser/writer dispatch; retain its runtime entry points.
-keep class com.dd.plist.** { *; }

# WfdRootHelper launches this class by its literal fully-qualified name through
# /system/bin/app_process. R8 must preserve both the class name and static main()
# entry point in Release builds or system-UID Miracast advertisement will fail.
-keep class com.weekd.miracastreceiver.miracast.WfdSystemMain { *; }

# Preserve generic signatures and runtime annotations used by Kotlin, AndroidX,
# Gson and Media3 while allowing R8 to optimize and remove unused implementations.
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod

# UXPlay's prebuilt libairplay_native.so resolves these JNI methods by exact
# class/method names and calls RaopCallbackHandler methods from native threads.
-keep class io.github.jqssun.airplay.bridge.NativeBridge { *; }
-keep interface io.github.jqssun.airplay.bridge.RaopCallbackHandler { *; }
-keep class com.weekd.miracastreceiver.airplay.UxPlayReceiver { *; }
