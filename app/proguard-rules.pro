-keep class dev.jdtech.mpv.MPVLib { *; }
-keep interface dev.jdtech.mpv.MPVLib$EventObserver { *; }
-keep interface dev.jdtech.mpv.MPVLib$LogObserver { *; }
-keep class * implements dev.jdtech.mpv.MPVLib$EventObserver { *; }
-dontwarn org.checkerframework.**
-dontwarn com.google.errorprone.**
-dontwarn javax.annotation.**

# the Brotli dictionary class is loaded by Class.forName and fills the dictionary in its static initialiser
-keep class com.thoxy.teluma.util.brotli.DictionaryData { *; }

# iroh (feature/link/iroh): the native library calls Iroh.onNative and binds IrohJni's natives by name
-keep class com.thoxy.teluma.feature.link.iroh.IrohJni { native <methods>; }
-keepclassmembers class com.thoxy.teluma.feature.link.iroh.Iroh { private void onNative(int, java.lang.String, byte[], long, long, java.lang.String); }
