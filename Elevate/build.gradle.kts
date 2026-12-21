import com.lagradost.cloudstream3.gradle.tasks.CompileDexTask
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

tasks.named<Zip>("make") {
    from(layout.projectDirectory.file("third-party/AndroidX-WebKit-LICENSE.txt")) { into("META-INF") }
}

dependencies {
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
