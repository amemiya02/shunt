# JNA binds the UniFFI-generated native methods and Structure fields reflectively.
-dontwarn java.awt.**
-keep class com.sun.jna.** { *; }
-keepclassmembers class * extends com.sun.jna.** { public *; }
-keep class app.shunt.engine.http.ffi.** { *; }
