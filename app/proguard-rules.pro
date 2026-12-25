-dontoptimize
-keepattributes *Annotation*,InnerClasses,Signature,EnclosingMethod
-keep class com.basira.phone.data.** { *; }
-dontwarn org.codehaus.mojo.animal_sniffer.**
-dontwarn javax.annotation.**


# On-device runtime: JNI entry points and reflected names must survive shrinking.
-keep class com.google.ai.edge.litertlm.** { *; }
-keepclassmembers class com.google.ai.edge.litertlm.** { *; }
-dontwarn com.google.ai.edge.litertlm.**


# On-device translation: ML Kit loads its internals reflectively and through a provider.
-keep class com.google.mlkit.** { *; }
-keep class com.google.android.gms.internal.mlkit_** { *; }
-keep class com.google.firebase.components.** { *; }
-keep class com.google.firebase.encoders.** { *; }
-dontwarn com.google.mlkit.**
-dontwarn com.google.android.gms.internal.mlkit_**

# Offline Arabic recognition: Vosk drives its native library through JNA reflection.
-keep class org.vosk.** { *; }
-keep class com.sun.jna.** { *; }
-dontwarn com.sun.jna.**
-dontwarn java.awt.**

# Tesseract reaches its Java side by name from native code, so the classes, the native
# methods and the fields they touch are kept exactly as they are.
-keep class com.googlecode.tesseract.android.** { *; }
-keep class com.googlecode.leptonica.android.** { *; }
-keepclasseswithmembernames class * { native <methods>; }
