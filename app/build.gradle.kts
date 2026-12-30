plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

val signReleaseWithDebugKey = providers.gradleProperty("signReleaseWithDebugKey").orNull?.let {
    requireNotNull(it.toBooleanStrictOrNull()) { "signReleaseWithDebugKey must be true or false." }
} ?: false

val engineNdk = "30.0.16248370"
android {
    namespace = "com.lunanet.app"
    compileSdk = 37
    ndkVersion = engineNdk
    defaultConfig {
        applicationId = "com.lunanet.app"
        minSdk = 29
        ndk { abiFilters.addAll(listOf("arm64-v8a", "x86_64")) }
        targetSdk = 37
        versionCode = 60
        versionName = "1.1.0"
    }
    buildFeatures { compose = true }
    // Go already strips its shared libraries.
    packaging.jniLibs.keepDebugSymbols.add("**/liblunanet.so")
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (signReleaseWithDebugKey) signingConfig = signingConfigs.getByName("debug")
        }
    }
    lint { abortOnError = true }
    testOptions { unitTests.isIncludeAndroidResources = true }
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.08.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended:1.7.8")
    implementation("androidx.activity:activity-compose:1.11.0")
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.18.1")
    testImplementation("androidx.test:core:1.7.0")
    testImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}

val engine = rootProject.file("engine")
val engineSources = fileTree(engine) { exclude("**/*_test.go", "android.sh") }
val nativeOutput = layout.buildDirectory.dir("generated/nativeLibs")
val nativeBuild = tasks.register<Exec>("buildEngine") {
    val ndk = androidComponents.sdkComponents.sdkDirectory.map { it.dir("ndk/$engineNdk") }
    inputs.files(engineSources, engine.resolve("android.sh"))
    inputs.property("ndkVersion", engineNdk)
    outputs.dir(nativeOutput)
    workingDir(engine)
    commandLine("bash", "android.sh", ndk.get().asFile, nativeOutput.get().asFile)
}
android.sourceSets.getByName("main").jniLibs.directories.add(nativeOutput.get().asFile.path)
tasks.named("preBuild") { dependsOn(nativeBuild) }

val hostOutput = layout.buildDirectory.dir("nativeTests")
val hostEngine = tasks.register<Exec>("buildHostEngine") {
    inputs.files(engineSources)
    outputs.dir(hostOutput)
    workingDir(engine)
    val headers = file(System.getProperty("java.home")).resolve("include")
    val platform = if (System.getProperty("os.name").startsWith("Mac")) "darwin" else "linux"
    inputs.dir(headers)
    environment("CGO_CFLAGS", "'-I$headers' '-I${headers.resolve(platform)}'")
    commandLine("go", "build", "-buildvcs=false", "-mod=readonly", "-buildmode=c-shared",
        "-tags", engine.resolve("tags").readText().trim() + ",jni",
        "-o", hostOutput.get().file(System.mapLibraryName("lunanet")).asFile, ".")
}
tasks.withType<Test>().configureEach {
    dependsOn(hostEngine)
    inputs.dir(hostOutput)
    systemProperty("java.library.path", hostOutput.get().asFile.absolutePath)
    providers.environmentVariable("LUNA_ROBOLECTRIC_DIR").orNull?.let { root ->
        val sdks = rootProject.file("$root/sdk")
        systemProperty("robolectric.dependency.dir", sdks.absolutePath)
        systemProperty("robolectric.offline", "true")
        inputs.files(sdks).withPropertyName("robolectricSdks").withPathSensitivity(PathSensitivity.RELATIVE)
    }
    jvmArgs("--enable-native-access=ALL-UNNAMED", "--add-opens=java.base/java.lang=ALL-UNNAMED", "--add-opens=java.base/java.io=ALL-UNNAMED")
    if (name == "testDebugUnitTest" && providers.gradleProperty("previews").orNull == "true") {
        val previews = layout.buildDirectory.dir("previews")
        outputs.dir(previews)
        systemProperty("lunanet.previews", previews.get().asFile.absolutePath)
    }
}
