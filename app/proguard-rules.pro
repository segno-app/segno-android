# JNA (used by UniFFI Kotlin bindings for libsegno_core_ffi.so).
# libjnidispatch.so looks up JNA classes/fields via JNI and JNA reflects
# Structure @FieldOrder fields and Library/Callback methods at runtime.
-dontwarn java.awt.*
-keep class com.sun.jna.** { *; }
-keepclassmembers class * extends com.sun.jna.** { *; }
-keep class * implements com.sun.jna.Library { *; }
-keep class * implements com.sun.jna.Callback { *; }
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod

# UniFFI-generated Kotlin bindings for segno-core-ffi.
-keep class uniffi.segno_core_ffi.** { *; }
