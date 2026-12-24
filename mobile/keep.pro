# Kadb finds Conscrypt by name, and Conscrypt's library calls back into its classes.
-keep class org.conscrypt.** { *; }
-dontwarn org.conscrypt.**
-dontwarn com.android.org.conscrypt.**
-dontwarn org.apache.harmony.xnet.provider.jsse.**
-dontwarn org.bouncycastle.**
-dontwarn javax.naming.**

# smbj's message bus finds its receivers by their annotations. The rest is what it can do without on Android.
-keepattributes RuntimeVisibleAnnotations
-keep class net.engio.mbassy.** { *; }
-keepclassmembers class * { @net.engio.mbassy.listener.Handler <methods>; }
-dontwarn javax.el.**
-dontwarn org.ietf.jgss.**
