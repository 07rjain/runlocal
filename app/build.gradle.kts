import java.time.LocalDate

plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }

// Use our own ABI selector. Android Studio's injected ABI property marks APKs testOnly.
val runlocalAbis = providers.gradleProperty("runlocal.abis").orElse("arm64-v8a,x86_64")
    .get().split(',').map { it.trim() }.filter { it.isNotEmpty() }
require(runlocalAbis.isNotEmpty() && runlocalAbis.all { it in listOf("arm64-v8a", "x86_64") }) {
    "runlocal.abis must contain arm64-v8a and/or x86_64"
}

val distribution = providers.gradleProperty("runlocal.distribution").orElse("github").get()
require(distribution in listOf("github", "play")) { "runlocal.distribution must be 'github' or 'play'" }
// Release channel: stable keeps app.pocket.local; nightly builds the side-by-side experimental app.
val channel = providers.gradleProperty("runlocal.channel").orElse("stable").get()
require(channel in listOf("stable", "nightly")) { "runlocal.channel must be 'stable' or 'nightly'" }
val releaseRepository = providers.gradleProperty("runlocal.repository").orElse("07rjain/runlocal").get()
val reportEndpoint = providers.gradleProperty("runlocal.reportEndpoint").orElse("https://runlocal-android.vercel.app/api/report").get()
val selfUpdatesEnabled = distribution != "play"
// Nightly versions are dated (name 2026.12.19, code YYMMDDNN) so codes never regress; stable counts up.
val buildDate = LocalDate.now()
val defaultVersionName = if (channel == "nightly") "%04d.%02d.%02d".format(buildDate.year, buildDate.monthValue, buildDate.dayOfMonth) else "1.3.0"
val defaultVersionCode = if (channel == "nightly") "%02d%02d%02d01".format(buildDate.year % 100, buildDate.monthValue, buildDate.dayOfMonth).toInt() else 26
val appVersionName = providers.gradleProperty("runlocal.versionName").orElse(defaultVersionName).get()
val appVersionCode = providers.gradleProperty("runlocal.versionCode").orElse(defaultVersionCode.toString()).get().toInt()
require(appVersionCode in 1..2_147_483_646) { "runlocal.versionCode must be a positive 31-bit integer" }
require(releaseRepository.isEmpty() || Regex("[A-Za-z0-9][A-Za-z0-9-]{0,38}/[A-Za-z0-9][A-Za-z0-9._-]{0,99}").matches(releaseRepository))
require(reportEndpoint.isEmpty() || reportEndpoint.startsWith("https://")) { "runlocal.reportEndpoint must be empty or https://" }
val signingPath = providers.environmentVariable("RUNLOCAL_KEYSTORE").orNull
val sherpaOutput = layout.buildDirectory.dir("sherpa")
val blueOutput = layout.buildDirectory.dir("blue-phonemizer")

android {
    namespace = "app.pocket.local"
    compileSdk = 36
    buildToolsVersion = "36.0.0"
    defaultConfig {
        applicationId = "app.pocket.local"
        if (channel == "nightly") applicationIdSuffix = ".nightly"
        minSdk = 31
        targetSdk = 36
        versionCode = appVersionCode
        versionName = appVersionName
        ndk { abiFilters += runlocalAbis }
        manifestPlaceholders["appLabel"] = if (channel == "nightly") "RunLocal Nightly" else "RunLocal"
        manifestPlaceholders["appIcon"] = if (channel == "nightly") "@mipmap/ic_launcher_nightly" else "@mipmap/ic_launcher"
        manifestPlaceholders["appTheme"] = if (channel == "nightly") "@style/AppThemeNightly" else "@style/AppTheme"
        buildConfigField("String", "RELEASE_REPOSITORY", "\"$releaseRepository\"")
        buildConfigField("String", "REPORT_ENDPOINT", "\"$reportEndpoint\"")
        buildConfigField("boolean", "SELF_UPDATES_ENABLED", selfUpdatesEnabled.toString())
        buildConfigField("String", "RELEASE_CHANNEL", "\"$channel\"")
        buildConfigField("String", "RELEASE_BRANCH", "\"${if (channel == "nightly") "nightly" else "main"}\"")
        externalNativeBuild {
            cmake {
                arguments += listOf("-DANDROID_STL=c++_shared")
                targets += listOf("pocket_diffusion", "pocket_ocr", "pocket_ort", "pocket_woof")
            }
        }
    }
    // Build a standalone APK for the requested ABI set and retain the phone output filename.
    applicationVariants.all {
        val variantName = name
        outputs.all {
            (this as com.android.build.gradle.internal.api.BaseVariantOutputImpl).outputFileName =
                if (runlocalAbis.size == 1) "app-${runlocalAbis.single()}-$variantName.apk" else "app-$variantName.apk"
        }
    }
    ndkVersion = "28.2.13676358"
    externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt"); version = "3.22.1" } }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    buildFeatures { buildConfig = true }
    bundle {
        abi { enableSplit = true }
        density { enableSplit = true }
        language { enableSplit = true }
    }
    packaging {
        jniLibs.excludes += listOf("**/x86/**", "**/libsherpa-onnx-c-api.so", "**/libsherpa-onnx-cxx-api.so")
        resources.excludes += listOf(
            "DebugProbesKt.bin",
            "META-INF/*.version",
            "META-INF/*.kotlin_module",
            "META-INF/LICENSE*",
            "META-INF/NOTICE*",
            "META-INF/AL2.0",
            "META-INF/LGPL2.1"
        )
    }
    sourceSets["main"].java.srcDir("../third_party/android-adapters/sherpa/sherpa-onnx/kotlin-api")
    sourceSets["main"].jniLibs.srcDir(sherpaOutput.map { it.dir("jni") })
    sourceSets["main"].jniLibs.srcDir(blueOutput.map { it.dir("jni") })
    if (channel == "nightly") {
        // Nightly-only launcher resources use their own names; nothing here overrides stable resources.
        sourceSets["main"].res.srcDir("src/nightly/res")
    }
    if (distribution == "play") {
        // Play builds use the lean Play manifest (no self-install/boot permissions) and the no-op SelfUpdater stub.
        sourceSets["main"].manifest.srcFile("src/play/AndroidManifest.xml")
        sourceSets["main"].java.srcDir("src/play/java")
    } else {
        sourceSets["main"].java.srcDir("src/github/java")
        sourceSets["test"].java.srcDir("src/github/test/java")
    }
    signingConfigs {
        if (signingPath != null) create("distribution") {
            storeFile = file(signingPath)
            storePassword = providers.environmentVariable("RUNLOCAL_STORE_PASSWORD").orNull
            keyAlias = providers.environmentVariable("RUNLOCAL_KEY_ALIAS").orNull
            keyPassword = providers.environmentVariable("RUNLOCAL_KEY_PASSWORD").orNull
        }
    }
    buildTypes { release {
        isMinifyEnabled = true
        isShrinkResources = true
        ndk { debugSymbolLevel = "SYMBOL_TABLE" }
        proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        if (signingPath != null) signingConfig = signingConfigs.getByName("distribution")
    } }
    testOptions { unitTests.all { test ->
        providers.gradleProperty("nativeSmokeDir").orNull?.let { path ->
            test.jvmArgs("-Djava.library.path=$path")
            test.systemProperty("pocket.native.enabled", "true")
        }
        providers.gradleProperty("nativeSmokeModel").orNull?.let { test.systemProperty("pocket.test.model", it) }
        providers.gradleProperty("liveModelCheck").orNull?.let { test.systemProperty("runlocal.liveModels", it) }
    } }
}
val buildBluePhonemizer by tasks.registering {
    inputs.files(rootProject.fileTree("blue-phonemizer") { include("Cargo.*", "src/**") })
    inputs.file(rootProject.file("scripts/build-blue-phonemizer.sh"))
    inputs.file(rootProject.file("native-deps.lock"))
    inputs.property("abis", runlocalAbis)
    outputs.dir(blueOutput.map { it.dir("jni") })
    doLast {
        runlocalAbis.forEach { abi ->
            project.exec {
                commandLine("bash", rootProject.file("scripts/build-blue-phonemizer.sh"), rootProject.projectDir,
                    android.ndkDirectory, abi, blueOutput.get().asFile)
            }
        }
    }
}
val buildSherpa by tasks.registering {
    inputs.files(rootProject.file("scripts/build-sherpa.sh"), rootProject.file("native-deps.lock"))
    inputs.property("abis", runlocalAbis)
    outputs.dir(sherpaOutput.map { it.dir("jni") })
    doLast {
        runlocalAbis.forEach { abi ->
            project.exec {
                commandLine("bash", rootProject.file("scripts/build-sherpa.sh"), rootProject.projectDir,
                    android.ndkDirectory, abi, sherpaOutput.get().asFile)
            }
        }
    }
}
tasks.named("preBuild") { dependsOn(buildBluePhonemizer, buildSherpa) }
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

dependencies {
    implementation("androidx.core:core:1.17.0")
    implementation("com.google.ai.edge.litertlm:litertlm-android:0.19.1")
    implementation(project(":llama-runtime"))
    implementation(files("../third_party/android-adapters/tesseract.aar"))
    testImplementation("junit:junit:4.13.2")
}
