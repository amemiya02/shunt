# libtorrent4j: JNI entry points are bound by class and method name, and SWIG directors are
# called back from native code, so the generated bindings must survive shrinking untouched.
-keep class org.libtorrent4j.swig.** { *; }
-keepclasseswithmembernames class org.libtorrent4j.** {
    native <methods>;
}
