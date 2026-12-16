import org.gradle.api.tasks.Exec

// The MEGA SDK (git submodule at ../megasdk), built from source: libmega.so per ABI plus
// its SWIG Java bindings, packaged as an Android library the app depends on.
//
// Choose ABIs with the Gradle property megaSdk.abis (space-separated), e.g. in
// ~/.gradle/gradle.properties: megaSdk.abis=arm64-v8a
// The default builds all four. The first build of an ABI takes several minutes;
// later builds are incremental.

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android) // some of the SDK's binding sources are Kotlin
}

val ndkVersionPin = "30.0.16248370"
val generatedRoot = layout.buildDirectory.dir("generated/mega-sdk")
val ndkDirectory = androidComponents.sdkComponents.ndkDirectory

val buildMegaSdk by tasks.registering(Exec::class) {
    group = "build"
    description = "Builds the native MEGA SDK and generates its Java bindings."

    val sdkDirectory = rootProject.layout.projectDirectory.dir("megasdk")
    val scripts = rootProject.layout.projectDirectory.dir("scripts")
    val abis = providers.gradleProperty("megaSdk.abis").orElse("armeabi-v7a arm64-v8a x86 x86_64")

    inputs.files(scripts.file("build-native.sh"), scripts.file("setup-vcpkg.sh"))
    inputs.dir(layout.projectDirectory.dir("vcpkg-triplets"))
    inputs.dir(layout.projectDirectory.dir("patches"))
    inputs.dir(layout.projectDirectory.dir("vcpkg-ports"))
    inputs.property("abis", abis)
    inputs.property("ndkVersion", ndkVersionPin)
    inputs.files(
        sdkDirectory.file("CMakeLists.txt"),
        sdkDirectory.file("CMakePresets.json"),
        sdkDirectory.file("vcpkg.json"),
        sdkDirectory.dir("bindings"),
        sdkDirectory.dir("cmake"),
        sdkDirectory.dir("include"),
        sdkDirectory.dir("src"),
        sdkDirectory.dir("third_party"),
    )
    outputs.dir(generatedRoot)

    environment("MEGA_OUTPUT_DIR", generatedRoot.get().asFile.absolutePath)
    environment("BUILD_ABIS", abis.get())
    // SWIG's Java bindings need a JDK; use Gradle's own when JAVA_HOME isn't set (e.g. in an IDE).
    if (System.getenv("JAVA_HOME") == null) environment("JAVA_HOME", System.getProperty("java.home"))
    doFirst { environment("ANDROID_NDK_HOME", ndkDirectory.get().asFile.absolutePath) }
    commandLine(scripts.file("build-native.sh").asFile.absolutePath)
}

android {
    namespace = "nz.mega.sdk"
    compileSdk = 36
    ndkVersion = ndkVersionPin

    defaultConfig {
        minSdk = 28
        consumerProguardFiles("consumer-rules.pro")
    }

    sourceSets.named("main") {
        java.srcDir(rootProject.file("megasdk/bindings/java"))
        java.srcDir(generatedRoot.map { it.dir("java") })
        java.exclude("**/MegaApiSwing.java")
        jniLibs.srcDir(generatedRoot.map { it.dir("jniLibs") })
        resources.srcDir(generatedRoot.map { it.dir("resources") })
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
}

dependencies {
    api(libs.exifinterface)
    compileOnly(libs.androidx.annotation)
    compileOnly(libs.jetbrains.annotations)
}

kotlin {
    jvmToolchain(21)
}

tasks.named("preBuild").configure {
    dependsOn(buildMegaSdk)
}
