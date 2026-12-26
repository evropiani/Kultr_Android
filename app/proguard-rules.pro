# kotlinx.serialization: keep generated serializers of Kultr's own models.
-keepattributes *Annotation*, InnerClasses, Signature
-keepclassmembers @kotlinx.serialization.Serializable class app.kultr.** {
    *** Companion;
    *** INSTANCE;
    kotlinx.serialization.KSerializer serializer(...);
}
-keepclasseswithmembers class app.kultr.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-dontwarn org.slf4j.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# JSch (SFTP for saving edited songs) picks its ciphers, key exchanges and
# signatures by class name, and has optional parts for libraries Kultr
# doesn't ship (Bouncy Castle, JNA, Kerberos, unix sockets, loggers).
-keep class com.jcraft.jsch.** { *; }
-dontwarn com.sun.jna.**
-dontwarn org.ietf.jgss.**
-dontwarn org.newsclub.net.unix.**
-dontwarn org.apache.logging.log4j.**

# WebRTC's native half calls its Java half by name.
-keep class org.webrtc.** { *; }
-dontwarn org.webrtc.**
