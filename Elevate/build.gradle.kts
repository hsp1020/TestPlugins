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

// Anissia archive readers are Java-only. Explicitly include their required runtime
// jars because the CloudStream packager only dexes module output.
val anissiaArchiveLibraries = listOf(
    "org.apache.commons:commons-compress:1.28.0",
    "commons-io:commons-io:2.20.0",
    "commons-codec:commons-codec:1.19.0",
    "org.apache.commons:commons-lang3:3.18.0",
    "org.tukaani:xz:1.10",
    "com.github.junrar:junrar:8.1.2",
    "org.slf4j:slf4j-api:2.0.17"
)
val embeddedAnissiaArchives by configurations.creating {
    isCanBeConsumed = false
    isTransitive = false
}
val anissiaArchiveDexInput = layout.buildDirectory.dir("intermediates/anissiaArchiveDexInput")
val prepareAnissiaArchiveDex by tasks.registering(Sync::class) {
    from(embeddedAnissiaArchives.elements.map { files ->
        files.map { zipTree(it.asFile).matching { include("**/*.class"); exclude("META-INF/**", "module-info.class") } }
    })
    into(anissiaArchiveDexInput)
}
tasks.named<CompileDexTask>("compileDex") {
    dependsOn(prepareAnissiaArchiveDex)
    input.from(anissiaArchiveDexInput)
}
tasks.named<Zip>("make") {
    from(layout.projectDirectory.file("third-party/Junrar-LICENSE.txt")) { into("META-INF/archive-licenses/junrar") }
    // Separate each archive's license and notice even when the source names match.
    anissiaArchiveLibraries.forEach { coordinate ->
        val artifact = coordinate.split(':')[1]
        from(embeddedAnissiaArchives.elements.map { files ->
            val jar = files.single { it.asFile.name.startsWith("$artifact-") }
            zipTree(jar.asFile).matching { include("META-INF/LICENSE*", "META-INF/NOTICE*", "META-INF/COPYING*", "LICENSE*", "NOTICE*", "COPYING*") }
        }) {
            into("META-INF/archive-licenses/$artifact")
            includeEmptyDirs = false
        }
    }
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
// QuickSRNet is optional hardware inference via the Android system NNAPI. Build only
// the small ARM64 JNI bridge and package it as a raw resource (the cs3
// packager does not install JNI libraries into the host application's APK).
val quickSrNetNativeRes = layout.buildDirectory.dir("intermediates/quickSrNetNativeRes")
val quickSrNetNdkVersion = "27.2.12479018"
val quickSrNetNativeSource = layout.projectDirectory.file("src/main/cpp/quicksrnet_nnapi.cpp")
val compileQuickSrNetNative by tasks.registering(Exec::class) {
    inputs.file(quickSrNetNativeSource)
    inputs.file(layout.projectDirectory.file("src/main/cpp/quicksrnet_qnn.h"))
    inputs.file(layout.projectDirectory.file("src/main/cpp/quicksrnet_pixels.h"))
    inputs.dir(layout.projectDirectory.dir("src/main/cpp/ort"))
    inputs.property("ndkVersion", quickSrNetNdkVersion)
    val output = quickSrNetNativeRes.map { it.file("raw/upscaling_quicksrnet_nnapi.so") }
    outputs.file(output)
    // The CI cache key covers the entire native source tree and compiler options.
    // Local builds and cache misses still execute the same pinned NDK compiler.
    val restoredNative = providers.environmentVariable("ELEVATE_QUICKSRNET_NATIVE_CACHE_READY")
    onlyIf {
        val cached = restoredNative.orNull == "true" && output.get().asFile.let { it.isFile && it.length() > 0L }
        if (cached) logger.lifecycle("QuickSRNet native bridge restored from CI cache")
        !cached
    }
    doFirst {
        val sdk = project.extensions.getByType<com.android.build.gradle.BaseExtension>().sdkDirectory
        val os = System.getProperty("os.name").lowercase()
        val host = when {
            os.startsWith("windows") -> "windows-x86_64"
            os.startsWith("mac") -> "darwin-x86_64"
            else -> "linux-x86_64"
        }
        val suffix = if (os.startsWith("windows")) ".cmd" else ""
        val clang = sdk.resolve("ndk/$quickSrNetNdkVersion/toolchains/llvm/prebuilt/$host/bin/aarch64-linux-android29-clang++$suffix")
        require(clang.isFile) { "Install Android NDK $quickSrNetNdkVersion to build QuickSRNet" }
        val out = output.get().asFile
        out.parentFile.mkdirs()
        commandLine(clang.absolutePath, "-std=c++17", "-O2", "-fPIC", "-shared",
            "-static-libstdc++", "-Wl,-z,max-page-size=16384",
            "-I"+layout.projectDirectory.dir("src/main/cpp/ort").asFile.absolutePath,
            quickSrNetNativeSource.asFile.absolutePath, "-o", out.absolutePath, "-lneuralnetworks", "-llog", "-ldl")
    }
}
val upscalingRes = layout.buildDirectory.dir("intermediates/upscalingMergedRes")
val prepareUpscalingRes by tasks.registering(Sync::class) {
    dependsOn(extractUpscalingEffect, compileQuickSrNetNative)
    from(quickSrNetNativeRes)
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
        "Upscaling-GPL-3.0.txt", "Upscaling-NOTICE.txt", "QuickSRNet-LICENSE.txt", "QuickSRNet-NOTICE.txt",
        "ONNXRuntime-LICENSE.txt", "ONNXRuntime-ThirdPartyNotices.txt", "ONNXRuntime-QNN-LICENSE.txt").forEach {
        from(layout.projectDirectory.file("third-party/$it")) { into("META-INF") }
    }
}

dependencies {
    anissiaArchiveLibraries.forEach { coordinate ->
        compileOnly(coordinate)
        add(embeddedAnissiaArchives.name, "$coordinate@jar")
    }
    // Compile against only the effect class jar; do not alter the host SDK/Media3 dependencies.
    compileOnly(effectCompileJar)
    add(embeddedUpscalingEffect.name, "androidx.media3:media3-effect:$effectVersion@aar")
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

