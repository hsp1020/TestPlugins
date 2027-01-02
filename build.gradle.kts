// 버전 정보: v1.5 (CloudStream pre-release JVM 11 바이트코드 대응)
import com.android.build.gradle.BaseExtension
import com.lagradost.cloudstream3.gradle.CloudstreamExtension
import com.lagradost.cloudstream3.gradle.tasks.CompileDexTask
import org.gradle.kotlin.dsl.register
import org.gradle.api.tasks.Exec
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile
import java.io.File
import java.util.Properties


buildscript {
    repositories {
        google()
        mavenCentral()
        // Shitpack repo which contains our tools and dependencies
        maven("https://jitpack.io")
    }

    dependencies {

        // 기존부터 사용하던 AGP 8.x 환경 유지
        // R8 버그 방지를 위해 8.8.2로 상향한 상태 유지
        classpath("com.android.tools.build:gradle:8.8.2")

        classpath("com.github.recloudstream:gradle:81b1d424d2")

        // 메타데이터 컴파일 에러 해결을 위해 맞춘 Kotlin 2.3.0 유지
        classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.3.0")
    }
}

allprojects {
    repositories {
        google()
        mavenCentral()
        maven("https://jitpack.io")
    }
}

fun Project.cloudstream(
    configuration: CloudstreamExtension.() -> Unit
) = extensions.getByName<CloudstreamExtension>("cloudstream").configuration()

fun Project.android(
    configuration: BaseExtension.() -> Unit
) = extensions.getByName<BaseExtension>("android").configuration()

// Compile the shared bridge with its isolated Compose 2.4 compiler. The
// individual plugin builds stay on Kotlin 2.3; host classes are compile-only.
val composeHomeModules = setOf("AnilifeProvider", "DaddyLive", "YouTube", "StremioC", "Elevate")
val composeHomeDir = layout.buildDirectory.dir("compose-home-api")
val composeHomeApi = composeHomeDir.map { it.file("compile-api.jar") }
val composeHomeClasses = composeHomeDir.map { it.dir("bridge-classes") }
val composeHomeJar = composeHomeDir.map { it.file("bridge.jar") }
val composePluginApi = composeHomeDir.map { it.file("plugin-api.jar") }
val composeHomeScript = layout.projectDirectory.file(".github/scripts/prepare_compose_home.py")
val composeHomeSource = layout.projectDirectory.file("ComposeHomeBridge.kt")
val elevateComposeSource = layout.projectDirectory.dir("Elevate/src/compose/kotlin")
val elevateComposeClasses = composeHomeDir.map { it.dir("elevate-compose-classes") }
val elevateComposeJar = composeHomeDir.map { it.file("elevate-compose.jar") }
fun androidJarPath(): String {
    val sdk = System.getenv("ANDROID_HOME") ?: System.getenv("ANDROID_SDK_ROOT") ?: run {
        val props = Properties()
        val local = rootProject.file("local.properties")
        if (local.isFile) local.inputStream().use { props.load(it) }
        props.getProperty("sdk.dir") ?: error("Android SDK path required for Compose bridge")
    }
    return File(sdk, "platforms/android-35/android.jar").absolutePath
}
val prepareComposeHomeApi = tasks.register<Exec>("prepareComposeHomeApi") {
    inputs.file(composeHomeScript)
    outputs.file(composeHomeApi)
    // The official prerelease asset can change; the script verifies the
    // current release digest and caches the derived ABI by SHA.
    outputs.upToDateWhen { false }
    commandLine("python3", composeHomeScript.asFile.absolutePath,
        "--out", composeHomeApi.get().asFile.absolutePath)
}
val compileComposeHomeBridge = tasks.register<Exec>("compileComposeHomeBridge") {
    dependsOn(prepareComposeHomeApi)
    inputs.file(composeHomeApi)
    inputs.file(composeHomeScript)
    inputs.file(composeHomeSource)
    outputs.dir(composeHomeClasses)
    outputs.file(composeHomeJar)
    outputs.file(composePluginApi)
    doFirst {
        commandLine("python3", composeHomeScript.asFile.absolutePath,
            "--compile-bridge",
            "--out", composeHomeApi.get().asFile.absolutePath,
            "--bridge-source", composeHomeSource.asFile.absolutePath,
            "--bridge-classes", composeHomeClasses.get().asFile.absolutePath,
            "--bridge-jar", composeHomeJar.get().asFile.absolutePath,
            "--plugin-api", composePluginApi.get().asFile.absolutePath,
            "--android-jar", androidJarPath())
    }
}

val compileElevateComposeHome = tasks.register<Exec>("compileElevateComposeHome") {
    dependsOn(compileComposeHomeBridge)
    inputs.file(composeHomeApi)
    inputs.file(composeHomeJar)
    inputs.file(composeHomeScript)
    inputs.dir(elevateComposeSource)
    outputs.dir(elevateComposeClasses)
    outputs.file(elevateComposeJar)
    doFirst {
        commandLine("python3", composeHomeScript.asFile.absolutePath,
            "--compile-elevate",
            "--out", composeHomeApi.get().asFile.absolutePath,
            "--bridge-jar", composeHomeJar.get().asFile.absolutePath,
            "--elevate-source", elevateComposeSource.asFile.absolutePath,
            "--elevate-classes", elevateComposeClasses.get().asFile.absolutePath,
            "--elevate-jar", elevateComposeJar.get().asFile.absolutePath,
            "--android-jar", androidJarPath())
    }
}

subprojects {

    apply(plugin = "com.android.library")
    apply(plugin = "kotlin-android")
    apply(plugin = "com.lagradost.cloudstream3.gradle")

    if (name in composeHomeModules) {
        // All new @Composable bodies are lowered by the isolated 2.4 compiler.
        dependencies {
            add("compileOnly", files(composePluginApi).builtBy(compileComposeHomeBridge))
            add("compileOnly", files(composeHomeJar).builtBy(compileComposeHomeBridge))
            if (project.name == "Elevate") add("compileOnly", files(elevateComposeJar).builtBy(compileElevateComposeHome))
        }
        tasks.withType<KotlinJvmCompile>().configureEach {
            dependsOn(compileComposeHomeBridge)
            if (project.name == "Elevate") dependsOn(compileElevateComposeHome)
        }
        // CloudStream's make task dexes Kotlin output, not implementation JARs.
        // Add only our bridge class directory, never the host API/AAR classes.
        tasks.named<CompileDexTask>("compileDex") {
            dependsOn(compileComposeHomeBridge)
            input.from(composeHomeClasses)
            if (project.name == "Elevate") {
                dependsOn(compileElevateComposeHome)
                input.from(elevateComposeClasses)
            }
        }
    }

    cloudstream {

        // when running through github workflow,
        // GITHUB_REPOSITORY should contain current repository name
        setRepo("hsp1020/TestPlugins-build")
    }

    android {

        namespace = "com.example"

        defaultConfig {
            minSdk = 21
            compileSdkVersion(35)
            targetSdk = 35
        }

        /*
         * CloudStream pre-release 측 일부 inline bytecode가 JVM 11로 빌드되므로
         * 플러그인도 Java/Kotlin JVM target을 11로 통일한다.
         *
         * 기존:
         * sourceCompatibility = JavaVersion.VERSION_1_8
         * targetCompatibility = JavaVersion.VERSION_1_8
         *
         * 변경:
         * VERSION_11
         */
        compileOptions {

            sourceCompatibility = JavaVersion.VERSION_11
            targetCompatibility = JavaVersion.VERSION_11
        }

        tasks.withType<KotlinJvmCompile> {

            compilerOptions {
                /*
                 * 기존 JVM_1_8에서는 CloudStream pre-release의 JVM 11 inline
                 * bytecode를 사용할 수 없어 다음 오류 발생:
                 *
                 * Cannot inline bytecode built with JVM target 11 into
                 * bytecode that is being built with JVM target 1.8
                 *
                 * 따라서 Kotlin bytecode target도 JVM 11로 통일한다.
                 */
                jvmTarget.set(JvmTarget.JVM_11)

                freeCompilerArgs.addAll(
                    "-Xno-call-assertions",
                    "-Xno-param-assertions",
                    "-Xno-receiver-assertions"
                )
            }
        }
    }

    dependencies {

        val cloudstream by configurations
        val implementation by configurations

        // Stubs for all cloudstream classes
        cloudstream("com.github.recloudstream:cloudstream:pre-release")

        // UI 컴파일 에러 해결을 위한 AndroidX 및 Material 라이브러리
        implementation("androidx.core:core-ktx:1.12.0")
        implementation("androidx.appcompat:appcompat:1.6.1")
        implementation("androidx.fragment:fragment-ktx:1.6.2")
        implementation("androidx.recyclerview:recyclerview:1.3.2")
        implementation("com.google.android.material:material:1.11.0")
        implementation("androidx.preference:preference-ktx:1.2.1")

        implementation(kotlin("stdlib"))
        implementation("com.github.Blatzar:NiceHttp:0.4.16")
        implementation("org.jsoup:jsoup:1.22.1")
        implementation("androidx.annotation:annotation:1.9.1")
        implementation("com.fasterxml.jackson.module:jackson-module-kotlin:2.20.1")
        implementation("com.fasterxml.jackson.core:jackson-databind:2.20.1")
        implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
        implementation("org.mozilla:rhino:1.9.0")
        implementation("me.xdrop:fuzzywuzzy:1.4.0")
        implementation("com.google.code.gson:gson:2.13.2")
        implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
        implementation("com.github.vidstige:jadb:v1.2.1")
        implementation("org.bouncycastle:bcpkix-jdk15on:1.70")
    }

    // v1.4부터 유지:
    // 컴파일이 정상적으로 뚫린 후 Cloudstream make 태스크에서 발생하는
    // AGP 8.x res.apk 누락 에러 방지
    tasks.configureEach {
        if (name.contains("make")) {
            doFirst {
                val resApk = file("build/intermediates/res.apk")

                if (!resApk.exists()) {


                    resApk.parentFile.mkdirs()

                    java.util.zip.ZipOutputStream(
                        java.io.FileOutputStream(resApk)
                    ).use { zout ->
                        zout.putNextEntry(
                            java.util.zip.ZipEntry("dummy.txt")
                        )
                        zout.write("dummy".toByteArray())
                        zout.closeEntry()
                    }
                }
            }
        }
    }
}

task<Delete>("clean") {
    delete(rootProject.layout.buildDirectory)
}
