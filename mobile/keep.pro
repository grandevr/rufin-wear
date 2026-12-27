# smbj's message bus finds its receivers by their annotations. The rest is what it can do without on Android.
-keepattributes RuntimeVisibleAnnotations
-keep class net.engio.mbassy.** { *; }
-keepclassmembers class * { @net.engio.mbassy.listener.Handler <methods>; }
-dontwarn javax.el.**
-dontwarn org.ietf.jgss.**

# Kadb makes its certificate with what Android has, and names Bouncy Castle's provider only in case that fails. Here it
# never could step in, as it finds its algorithms by name; filling it would only bring half a megabyte of them along.
-assumenosideeffects class org.bouncycastle.jce.provider.BouncyCastleProvider { private void setup(); }
