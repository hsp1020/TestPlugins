import com.android.build.gradle.internal.errors.MessageReceiverImpl
import com.android.build.gradle.options.SyncOptions.ErrorFormatMode
import com.android.builder.dexing.ClassFileInputs
import com.android.builder.dexing.DexArchiveBuilder
import com.android.builder.dexing.DexParameters
import com.android.builder.dexing.r8.ClassFileProviderFactory
import com.google.common.io.Closer
import com.lagradost.cloudstream3.gradle.tasks.CompileDexTask
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.FieldInsnNode
import org.objectweb.asm.tree.FrameNode
import org.objectweb.asm.tree.InsnList
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.JumpInsnNode
import org.objectweb.asm.tree.LabelNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode
import org.slf4j.LoggerFactory
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipFile
import java.nio.file.Path
import java.util.stream.Collectors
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
// Prune only the private archive implementation. We keep all SevenZ/XZ/RAR/SLF4J
// APIs and their transitive dependencies, with no renaming or optimization.
val archiveClassJar = tasks.register<Zip>("packAnissiaArchiveClasses") {
    from(embeddedAnissiaArchives.elements.map { files ->
        files.map { zipTree(it.asFile).matching { include("**/*.class"); exclude("META-INF/**", "module-info.class") } }
    })
    destinationDirectory.set(layout.buildDirectory.dir("intermediates/anissiaArchiveClasses"))
    archiveFileName.set("archive-input.jar")
    duplicatesStrategy = DuplicatesStrategy.FAIL
}
val archiveKeepRules = layout.projectDirectory.file("archive-keep.pro")
val shrunkArchiveJar = layout.buildDirectory.file("intermediates/anissiaArchiveClasses/archive-shrunk.jar")
val shrinkAnissiaArchives by tasks.registering(JavaExec::class) {
    dependsOn(archiveClassJar)
    val inputJar = archiveClassJar.flatMap { it.archiveFile }
    inputs.file(inputJar)
    inputs.file(archiveKeepRules)
    outputs.file(shrunkArchiveJar)
    classpath = files(com.android.tools.r8.R8::class.java.protectionDomain.codeSource.location)
    mainClass.set("com.android.tools.r8.R8")
    maxHeapSize = "2g"
    doFirst {
        val output = shrunkArchiveJar.get().asFile
        output.parentFile.mkdirs()
        output.delete()
        args("--classfile", "--release", "--pg-compat", "--no-data-resources",
            "--lib", System.getProperty("java.home"),
            "--pg-conf", archiveKeepRules.asFile.absolutePath,
            "--output", output.absolutePath, inputJar.get().asFile.absolutePath)
    }
}
val anissiaArchiveDexInput = layout.buildDirectory.dir("intermediates/anissiaArchiveDexInput")
val prepareAnissiaArchiveDex by tasks.registering(Sync::class) {
    dependsOn(shrinkAnissiaArchives)
    from(shrunkArchiveJar.map { zipTree(it.asFile).matching { include("**/*.class") } })
    into(anissiaArchiveDexInput)
}
tasks.named<CompileDexTask>("compileDex") {
    dependsOn(prepareAnissiaArchiveDex)
    input.from(anissiaArchiveDexInput)
}
tasks.named<Zip>("make") {
    from(layout.projectDirectory.file("third-party/Silero-VAD-NOTICE.txt")) { into("META-INF/audio-licenses/silero") }
    from(layout.projectDirectory.file("third-party/NuvioTV-NOTICE.txt")) { into("META-INF/audio-licenses/nuvio") }
    from(layout.projectDirectory.file("third-party/NuvioTV-GPL-3.0.txt")) { into("META-INF/audio-licenses/nuvio") }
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
// Media3 #2956: a flush may leave a SurfaceTexture callback without a
// corresponding registered frame. Guard the bundled effect class at build
// time (not the host APK or a runtime hook). Keep all valid input and shaders.
fun guardExternalTextureQueue(bytes: ByteArray): ByteArray {
    val hash = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }
    check(hash == "d7b848d9cb48ba220c12b006eb5f922711f8e82e647f344a183f9a043ee6c72c") {
        "Review ExternalTextureManager queue guard for the changed Media3 effect artifact"
    }
    val node = ClassNode()
    ClassReader(bytes).accept(node, 0)
    check(node.name == "androidx/media3/effect/ExternalTextureManager")
    fun queueCall(methodName: String, operation: String): Pair<MethodNode, MethodInsnNode> {
        val method = node.methods.single { it.name == methodName && it.desc == "()V" }
        val call = method.instructions.toArray().filterIsInstance<MethodInsnNode>().single {
            it.opcode == Opcodes.INVOKEINTERFACE && it.owner == "java/util/Queue" &&
                it.name == operation && it.desc == "()Ljava/lang/Object;"
        }
        val field = generateSequence(call.previous) { it.previous }
            .first { it.opcode >= 0 } as? FieldInsnNode
        check(field != null && field.owner == node.name && field.name == "pendingFrames")
        return method to call
    }
    // The original method already consumes the SurfaceTexture and decrements
    // availableFrameCount before reading metadata. For an orphan callback,
    // return without consuming shader capacity or queuing an invalid frame.
    val (queue, head) = queueCall("maybeQueueFrameToExternalShaderProgram", "element")
    head.name = "peek"
    val present = LabelNode()
    queue.instructions.insert(head, InsnList().apply {
        add(InsnNode(Opcodes.DUP))
        add(JumpInsnNode(Opcodes.IFNONNULL, present))
        add(InsnNode(Opcodes.POP))
        add(InsnNode(Opcodes.RETURN))
        add(present)
        add(FrameNode(Opcodes.F_FULL, 1, arrayOf(node.name), 1, arrayOf("java/lang/Object")))
    })
    // Flush already discards each available texture; there may be more
    // callbacks than metadata entries. Drain the surplus safely.
    val (_, discard) = queueCall("removeAllSurfaceTextureFrames", "remove")
    discard.name = "poll"
    val writer = ClassWriter(ClassWriter.COMPUTE_MAXS)
    node.accept(writer)
    return writer.toByteArray()
}
// CloudStream desugars java.time.Duration to j$.time.Duration in its Media3
// common artifact, but the bundled effect DEX retains java.time.Duration.
// The four upstream fence waits use Duration.ofMillis(500) and awaitMs uses
// this same millisecond duration on both host versions. Keep their timeout,
// result, exception and cleanup handling; only adapt the call descriptor.
val fenceAwaitClasses = mapOf(
    "BitmapToHardwareBufferProcessor" to "9ff0ab7c96fea3795e2607035f90fa16cbc30989c89d11971e1eac57fc057d2e",
    "DefaultHardwareBufferEffectsPipeline" to "7f7d27e026f333b47567a3ad0054222191092d950d3db49b2527d1471c80a761",
    "FrameProcessorUtils" to "9e198e8e3d967a70a185a7f39addcf57035e38d998c3bad1e5dffa10415adb08",
    "SimpleGlFrameProcessor" to "24e05e07e9926547f6dd3047b08bc58cac7fe013d604f341239660f4650f8ac2"
)
fun bridgeEffectFenceAwait(bytes: ByteArray, className: String, expectedHash: String): ByteArray {
    val hash = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }
    check(hash == expectedHash) { "Review SyncFenceWrapper ABI for changed Media3 effect class $className" }
    val node = ClassNode()
    ClassReader(bytes).accept(node, 0)
    check(node.name == "androidx/media3/effect/$className")
    val owner = "androidx/media3/common/video/SyncFenceWrapper"
    val (method, call) = node.methods.flatMap { method ->
        method.instructions.toArray().filterIsInstance<MethodInsnNode>().filter {
            it.opcode == Opcodes.INVOKEVIRTUAL && it.owner == owner && it.name == "await" &&
                it.desc == "(Ljava/time/Duration;)Z"
        }.map { method to it }
    }.single()
    method.instructions.insertBefore(call, MethodInsnNode(
        Opcodes.INVOKEVIRTUAL, "java/time/Duration", "toMillis", "()J", false
    ))
    call.name = "awaitMs"
    call.desc = "(J)Z"
    val writer = ClassWriter(ClassWriter.COMPUTE_MAXS)
    node.accept(writer)
    return writer.toByteArray()
}
val effectDexInput = layout.buildDirectory.dir("intermediates/upscalingEffectDexInput")
val prepareUpscalingEffectDex by tasks.registering(Sync::class) {
    dependsOn(extractUpscalingEffect)
    inputs.property("externalTextureQueueGuard", 1)
    inputs.property("syncFenceAwaitAbi", 1)
    from(effectExtractDir.map { zipTree(it.file("classes.jar")).matching { include("**/*.class") } })
    from(embeddedUpscalingRuntime.elements.map { files ->
        files.map { zipTree(it.asFile).matching { include("**/*.class"); exclude("META-INF/**", "module-info.class") } }
    })
    into(effectDexInput)
    doLast {
        val path = "androidx/media3/effect/ExternalTextureManager.class"
        // Always patch the pristine AAR input so repeated builds are idempotent.
        ZipFile(effectExtractDir.get().file("classes.jar").asFile).use { jar ->
            fun original(classPath: String) = jar.getInputStream(checkNotNull(jar.getEntry(classPath))).use { it.readBytes() }
            effectDexInput.get().file(path).asFile.writeBytes(guardExternalTextureQueue(original(path)))
            fenceAwaitClasses.forEach { (className, expectedHash) ->
                val classPath = "androidx/media3/effect/$className.class"
                effectDexInput.get().file(classPath).asFile.writeBytes(
                    bridgeEffectFenceAwait(original(classPath), className, expectedHash)
                )
            }
        }
    }
}
tasks.named<CompileDexTask>("compileDex") {
    dependsOn(prepareUpscalingEffectDex)
    input.from(effectDexInput)
}
// CloudStream's pinned compileDex hardcodes debuggable=true. Only Elevate switches
// to release D8; keep the same host ABI, desugaring, annotation discovery, task
// inputs/outputs and package layout. No R8 shrinking/renaming of plugin code.
tasks.named<CompileDexTask>("compileDex") {
    inputs.property("elevateReleaseDex", true)
    setActions(emptyList())
    doLast {
        val dexDir = outputFile.get().asFile.parentFile
        dexDir.mkdirs()
        val classNames = mutableListOf<String>()
        Closer.create().use { closer ->
            val dexBuilder = DexArchiveBuilder.createD8DexBuilder(
                DexParameters(
                    minSdkVersion = minSdk.get(),
                    debuggable = false,
                    dexPerClass = false,
                    withDesugaring = true,
                    desugarBootclasspath = ClassFileProviderFactory(bootClasspath.files.map(File::toPath))
                        .also { closer.register(it) },
                    desugarClasspath = ClassFileProviderFactory(emptyList<Path>()).also { closer.register(it) },
                    coreLibDesugarConfig = null,
                    messageReceiver = MessageReceiverImpl(ErrorFormatMode.HUMAN_READABLE,
                        LoggerFactory.getLogger(CompileDexTask::class.java)),
                    enableApiModeling = false
                )
            )
            val files = input.files.flatMap { root ->
                val source = ClassFileInputs.fromPath(root.toPath())
                closer.register(source)
                source.entries { _, _ -> true }.use { it.collect(Collectors.toList()) }
            }
            for (file in files) {
                val node = ClassNode()
                ClassReader(file.readAllBytes()).accept(node, ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
                if (node.visibleAnnotations.orEmpty().any { it.desc == "Lcom/lagradost/cloudstream3/plugins/CloudstreamPlugin;" })
                    classNames.add(node.name.replace('/', '.'))
            }
            require(classNames.size == 1) { "Expected one Elevate plugin class, got $classNames" }
            // Remove a previous build's dex files so the single-dex check is meaningful.
            dexDir.listFiles()?.filter { it.name.matches(Regex("classes[0-9]*[.]dex")) }?.forEach { it.delete() }
            dexBuilder.convert(files.stream(), dexDir.toPath(), null)
        }
        check(outputFile.get().asFile.isFile && dexDir.listFiles()?.count { it.name.matches(Regex("classes[0-9]*[.]dex")) } == 1) {
            "Elevate must produce exactly one DEX"
        }
        pluginClassFile.get().asFile.writeText(classNames.single())
    }
}
// The pinned .cs3 packager links only the module's resource directory. Merge
// the effect's GLSL resources before AAPT2; never copy the host resource table.
val upscalingRes = layout.buildDirectory.dir("intermediates/upscalingMergedRes")
val prepareUpscalingRes by tasks.registering(Sync::class) {
    dependsOn(extractUpscalingEffect)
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
        "Upscaling-GPL-3.0.txt", "Upscaling-NOTICE.txt").forEach {
        from(layout.projectDirectory.file("third-party/$it")) { into("META-INF") }
    }
}

// The prerelease classes.jar omits two host types referenced by Elevate.
// Reuse the verified APK declarations prepared for the Compose bridge.
// Keep these compile-only and out of the plugin's D8 inputs.
val elevateHostApi by tasks.registering(Jar::class) {
    dependsOn(rootProject.tasks.named("prepareComposeHomeApi"))
    val api = rootProject.layout.buildDirectory.file("compose-home-api/compile-api.jar")
    from(api.map { zipTree(it) }) {
        include("com/lagradost/cloudstream3/ui/APIRepository*.class",
            "com/lagradost/cloudstream3/utils/videoskip/SkipType*.class")
    }
    archiveFileName.set("elevate-host-api.jar")
    destinationDirectory.set(layout.buildDirectory.dir("intermediates/elevateHostApi"))
}

dependencies {
    compileOnly(files(elevateHostApi))
    testImplementation("junit:junit:4.13.2")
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

