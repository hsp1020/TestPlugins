# Shrink only embedded archive jars. The Elevate and Media3 classes never enter R8.
-dontobfuscate
-dontoptimize
-keepattributes *
-keep class org.apache.commons.compress.archivers.sevenz.** { *; }
-keep class org.apache.commons.io.build.** { *; }
-keep class org.tukaani.xz.** { *; }
-keep class com.github.junrar.** { *; }
-keep class org.slf4j.** { *; }
