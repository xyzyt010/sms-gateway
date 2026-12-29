# Release is built without minification by default (see app/build.gradle.kts).
# If you enable minify, keep the JNI entry points:
-keepclasseswithmembernames class net.localgateway.bridge.NativeBridge {
    native <methods>;
}
