import com.lagradost.cloudstream3.gradle.tasks.CompileDexTask
import com.lagradost.cloudstream3.gradle.tasks.CompileResourcesTask
import org.gradle.api.tasks.bundling.Zip

version = 3

cloudstream {
    description = "Enhance CloudStream"
    authors = listOf("hsp1020")
    language = "en"
    status = 1
    tvTypes = listOf("Other")
    requiresResources = true
}

// The pinned CloudStream packager dexes module output only. Give its D8 task
// just the official WebKit classes, without copying host libraries or AAR resources.
val webkitVersion = "1.9.0"
val embeddedAnissiaWebKit by configurations.creating {
    isCanBeConsumed = false
    isTransitive = false
}
val webkitClassesDir = layout.buildDirectory.dir("intermediates/embeddedAnissiaWebKit")
val extractAnissiaWebKit by tasks.registering(Sync::class) {
    from(embeddedAnissiaWebKit.elements.map { files ->
        zipTree(files.single().asFile).matching { include("classes.jar") }
    })
    into(webkitClassesDir)
}
// CompileDexTask closes archive inputs before consuming their class entries;
// provide a class directory just like its own Kotlin compiler output.
val webkitDexInput = layout.buildDirectory.dir("intermediates/anissiaWebKitDexInput")
val prepareAnissiaWebKitDex by tasks.registering(Sync::class) {
    dependsOn(extractAnissiaWebKit)
    from(webkitClassesDir.map { zipTree(it.file("classes.jar")).matching { include("**/*.class") } })
    into(webkitDexInput)
}
tasks.named<CompileDexTask>("compileDex") {
    dependsOn(prepareAnissiaWebKitDex)
    input.from(webkitDexInput)
}

// Only the missing effect package is bundled. Host Media3 classes stay compileOnly.
val effectVersion = "1.11.1"
val embeddedUpscalingEffect by configurations.creating {
    isCanBeConsumed = false
    isTransitive = false
}
val embeddedUpscalingRuntime by configurations.creating {
    isCanBeConsumed = false
    isTransitive = false
}
val effectExtractDir = layout.buildDirectory.dir("intermediates/upscalingEffectAar")
val extractUpscalingEffect by tasks.registering(Sync::class) {
    from(embeddedUpscalingEffect.elements.map { files ->
        zipTree(files.single().asFile).matching { include("classes.jar", "res/raw/**") }
    })
    into(effectExtractDir)
}
val effectCompileJar = files(effectExtractDir.map { it.file("classes.jar") }).builtBy(extractUpscalingEffect)
val effectDexInput = layout.buildDirectory.dir("intermediates/upscalingEffectDexInput")
val prepareUpscalingEffectDex by tasks.registering(Sync::class) {
    dependsOn(extractUpscalingEffect)
    from(effectExtractDir.map { zipTree(it.file("classes.jar")).matching { include("**/*.class") } })
    from(embeddedUpscalingRuntime.elements.map { files ->
        files.map { zipTree(it.asFile).matching { include("**/*.class"); exclude("META-INF/**", "module-info.class") } }
    })
    into(effectDexInput)
}
tasks.named<CompileDexTask>("compileDex") {
    dependsOn(prepareUpscalingEffectDex)
    input.from(effectDexInput)
}
// The pinned .cs3 packager links only the module's resource directory. Merge
// the effect's GLSL resources before AAPT2; never copy the host resource table.
// SPAN is optional hardware inference via the Android system NNAPI. Build only
// the small ARM64 JNI bridge and package it as a raw resource (the cs3
// packager does not install JNI libraries into the host application's APK).
// Pinned official ARM64 QNN runtime; packaged only for v69 (SM8450/SM8475).
// The native libraries are extracted lazily at runtime, never into the host APK.
val embeddedSpanOrt by configurations.creating {
    isCanBeConsumed = false
    isTransitive = false
}
val embeddedSpanQnn by configurations.creating {
    isCanBeConsumed = false
    isTransitive = false
}
val spanOrtDir = layout.buildDirectory.dir("intermediates/spanOrt")
val extractSpanOrt by tasks.registering(Sync::class) {
    from(embeddedSpanOrt.elements.map { files ->
        zipTree(files.single().asFile).matching { include("headers/**", "jni/arm64-v8a/libonnxruntime.so") }
    })
    into(spanOrtDir)
}
val spanQnnRes = layout.buildDirectory.dir("intermediates/spanQnnRes")
val prepareSpanQnnBundle by tasks.registering(Zip::class) {
    dependsOn(extractSpanOrt)
    archiveFileName.set("upscaling_span_qnn_bundle.zip")
    destinationDirectory.set(spanQnnRes.map { it.dir("raw") })
    from(spanOrtDir.map { it.dir("jni/arm64-v8a") }) { include("libonnxruntime.so") }
    from(embeddedSpanQnn.elements.map { files ->
        zipTree(files.single().asFile).matching {
            include("jni/arm64-v8a/libQnnHtp.so", "jni/arm64-v8a/libQnnSystem.so",
                "jni/arm64-v8a/libQnnHtpPrepare.so", "jni/arm64-v8a/libQnnHtpV69Stub.so",
                "jni/arm64-v8a/libQnnHtpV69Skel.so", "LICENSE.pdf", "NOTICE.txt")
        }
    }) {
        eachFile { path = name }
        includeEmptyDirs = false
    }
}
val compileSpanQnnModel by tasks.registering(Exec::class) {
    val script = layout.projectDirectory.file("tools/export_span_qnn.py")
    val model = layout.projectDirectory.file("src/main/res/raw/upscaling_span_model.bin")
    val output = spanQnnRes.map { it.file("raw/upscaling_span_qnn_model.onnx") }
    inputs.files(script, model)
    outputs.file(output)
    doFirst {
        output.get().asFile.parentFile.mkdirs()
        commandLine("python3", script.asFile.absolutePath, model.asFile.absolutePath, output.get().asFile.absolutePath)
    }
}
val spanNativeRes = layout.buildDirectory.dir("intermediates/spanNativeRes")
val spanNdkVersion = "27.2.12479018"
val spanNativeSource = layout.projectDirectory.file("src/main/cpp/span_nnapi.cpp")
val compileSpanNative by tasks.registering(Exec::class) {
    dependsOn(extractSpanOrt)
    inputs.file(spanNativeSource)
    inputs.file(layout.projectDirectory.file("src/main/cpp/span_qnn.h"))
    inputs.dir(spanOrtDir.map { it.dir("headers") })
    inputs.property("ndkVersion", spanNdkVersion)
    val output = spanNativeRes.map { it.file("raw/upscaling_span_nnapi.so") }
    outputs.file(output)
    doFirst {
        val sdk = project.extensions.getByType<com.android.build.gradle.BaseExtension>().sdkDirectory
        val os = System.getProperty("os.name").lowercase()
        val host = when {
            os.startsWith("windows") -> "windows-x86_64"
            os.startsWith("mac") -> "darwin-x86_64"
            else -> "linux-x86_64"
        }
        val suffix = if (os.startsWith("windows")) ".cmd" else ""
        val clang = sdk.resolve("ndk/$spanNdkVersion/toolchains/llvm/prebuilt/$host/bin/aarch64-linux-android29-clang++$suffix")
        require(clang.isFile) { "Install Android NDK $spanNdkVersion to build SPAN" }
        val out = output.get().asFile
        out.parentFile.mkdirs()
        commandLine(clang.absolutePath, "-std=c++17", "-O2", "-fPIC", "-shared",
            "-static-libstdc++", "-Wl,-z,max-page-size=16384",
            "-I"+spanOrtDir.get().dir("headers").asFile.absolutePath,
            spanNativeSource.asFile.absolutePath, "-o", out.absolutePath, "-lneuralnetworks", "-llog", "-ldl")
    }
}
val upscalingRes = layout.buildDirectory.dir("intermediates/upscalingMergedRes")
val prepareUpscalingRes by tasks.registering(Sync::class) {
    dependsOn(extractUpscalingEffect, compileSpanNative, prepareSpanQnnBundle, compileSpanQnnModel)
    from(spanNativeRes)
    from(spanQnnRes)
    from(layout.projectDirectory.dir("src/main/res"))
    from(effectExtractDir.map { it.dir("res") })
    into(upscalingRes)
}
tasks.named<CompileResourcesTask>("compileResources") {
    dependsOn(prepareUpscalingRes)
    input.set(upscalingRes)
}

tasks.named<Zip>("make") {
    from(layout.projectDirectory.file("third-party/AndroidX-WebKit-LICENSE.txt")) { into("META-INF") }
    from(layout.projectDirectory.file("third-party/Anime4K-LICENSE.txt")) { into("META-INF") }
    from(layout.projectDirectory.file("third-party/Media3-LICENSE.txt")) { into("META-INF") }
    listOf("FSR-LICENSE.txt", "SGSR-LICENSE.txt", "Upscaling-LGPL-3.0.txt",
        "Upscaling-GPL-3.0.txt", "Upscaling-NOTICE.txt", "SPAN-LICENSE.txt", "SPAN-NOTICE.txt",
        "ONNXRuntime-LICENSE.txt", "ONNXRuntime-ThirdPartyNotices.txt").forEach {
        from(layout.projectDirectory.file("third-party/$it")) { into("META-INF") }
    }
}

dependencies {
    // Compile against only the effect class jar; do not alter the host SDK/Media3 dependencies.
    compileOnly(effectCompileJar)
    add(embeddedUpscalingEffect.name, "androidx.media3:media3-effect:$effectVersion@aar")
    add(embeddedSpanOrt.name, "com.microsoft.onnxruntime:onnxruntime-android-qnn:1.29.0@aar")
    add(embeddedSpanQnn.name, "com.qualcomm.qti:qnn-runtime:2.42.0@aar")
    add(embeddedUpscalingRuntime.name, "androidx.concurrent:concurrent-futures:1.2.0@jar")
    add(embeddedUpscalingRuntime.name, "org.jetbrains.kotlinx:kotlinx-coroutines-guava:1.9.0@jar")
    compileOnly("androidx.webkit:webkit:$webkitVersion")
    add(embeddedAnissiaWebKit.name, "androidx.webkit:webkit:$webkitVersion@aar")
    compileOnly("io.coil-kt.coil3:coil:3.3.0")
    compileOnly("io.coil-kt.coil3:coil-network-okhttp:3.3.0")
    compileOnly("com.github.LagradOst:SafeFile:0.0.8")
    compileOnly("androidx.navigation:navigation-common:2.9.8")
    compileOnly("androidx.navigation:navigation-fragment:2.9.8")
    compileOnly("com.facebook.shimmer:shimmer:0.5.0")
    compileOnly("androidx.media3:media3-ui:1.9.3")
    compileOnly("androidx.media3:media3-exoplayer:1.9.3")
    compileOnly("androidx.constraintlayout:constraintlayout:2.0.1")
    compileOnly("org.jetbrains.kotlinx:kotlinx-collections-immutable-jvm:0.4.0")
}
