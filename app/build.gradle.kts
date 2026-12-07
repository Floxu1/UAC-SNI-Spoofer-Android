// UAC Direct integration additions.
// Copyright (c) 2026 Floxu1 (behroozuac) - UAC Direct contributions only.
// SPDX-License-Identifier: AGPL-3.0-only
// The license identifier and additional terms cover UAC Direct contributions only.
// Additional terms: core/direct/NOTICE.md (repository root; AGPL-3.0 sections 7(b), 7(c)).
// Pre-existing and third-party authorship, rights, and licenses are preserved.

import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val signingPropertiesFile = providers.gradleProperty("uacSigningProperties").orNull
    ?.let(::file)
    ?: providers.environmentVariable("UAC_SIGNING_PROPERTIES").orNull?.let(::file)
    ?: rootProject.file("signing.properties").let { if (it.isFile) it else rootProject.file("../signing.properties") }
val signingProperties = Properties().apply {
    if (signingPropertiesFile.isFile) {
        signingPropertiesFile.inputStream().use { load(it) }
    }
}
val releaseSigningAvailable = signingPropertiesFile.isFile &&
    signingProperties.getProperty("storeFile").orEmpty().isNotBlank()

val gpsMockTest = providers.gradleProperty("uacGpsMockTest").orNull == "true"
val openRungTest = providers.gradleProperty("uacOpenRungTest").orNull == "true"
val powDiagnosticLibs = providers.gradleProperty("uacPowDiagnosticLibs").orNull?.let { rootProject.file(it) }
if (powDiagnosticLibs != null) {
    check(!openRungTest && !gpsMockTest && powDiagnosticLibs.resolve("arm64-v8a/libaether.so").isFile)
    layout.buildDirectory.set(rootProject.layout.buildDirectory.dir("pow-masque-diagnostic/app"))
} else if (openRungTest) {
    layout.buildDirectory.set(rootProject.layout.buildDirectory.dir("openrung-test/app"))
} else if (gpsMockTest) {
    layout.buildDirectory.set(rootProject.layout.buildDirectory.dir("gps-mock-test/app"))
}

android {
    namespace = "com.uacspoofer.mobile"
    compileSdk = 35
    buildToolsVersion = "35.0.0"
    ndkVersion = "26.3.11579264"

    defaultConfig {
        applicationId = "com.uacspoofer.mobile"
        minSdk = 24
        targetSdk = 35
        versionCode = 598
        versionName = "2.1.5"

        buildConfigField("boolean", "OPENRUNG_TEST", openRungTest.toString())
        buildConfigField("boolean", "TV_MODE", "false")
        buildConfigField("boolean", "GPS_MOCK_TEST", "false")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        if (powDiagnosticLibs != null) {
            externalNativeBuild.cmake.arguments += "-DUAC_JNI_LIBS=${powDiagnosticLibs.invariantSeparatorsPath}"
        }
    }

    signingConfigs {
        if (releaseSigningAvailable) {
            create("release") {
                // AGP 8.7 has no lineage field. This pre-signs with the original key.
                // signReleaseWithRotation re-signs with that key plus the new key:
                // API 24-32 keep the original certificate, API 33+ use the new one.
                storeFile = signingPropertiesFile.parentFile.resolve(signingProperties.getProperty("storeFile"))
                storePassword = signingProperties.getProperty("storePassword")
                keyAlias = signingProperties.getProperty("keyAlias")
                keyPassword = signingProperties.getProperty("keyPassword")
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
                enableV4Signing = false
            }
        }
    }

    buildTypes {
        debug {
            if (gpsMockTest) {
                buildConfigField("boolean", "GPS_MOCK_TEST", "true")
            }
            if (releaseSigningAvailable) {
                signingConfig = signingConfigs.getByName("release")
            }
            ndk {
                abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")
            }
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.findByName("release")
            ndk {
                abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
        // Release optimization with isolated render fixtures; never shipped as release.
        create("benchmark") {
            initWith(getByName("release"))
            matchingFallbacks += listOf("release")
        }
        create("tv") {
            initWith(getByName("debug"))
            buildConfigField("boolean", "TV_MODE", "true")
            ndk {
                abiFilters.clear()
                abiFilters += "armeabi-v7a"
            }
            matchingFallbacks += listOf("debug")
        }
    }

    sourceSets.getByName("debug").java.srcDir("src/renderBenchmark/java")
    if (powDiagnosticLibs != null) {
        buildTypes.configureEach {
            ndk.abiFilters.clear()
            ndk.abiFilters += "arm64-v8a"
        }
        sourceSets.getByName("main").jniLibs.setSrcDirs(listOf(powDiagnosticLibs))
        sourceSets.getByName("release") {
            java.srcDir("src/powDiagnostic/java")
            manifest.srcFile("src/powDiagnostic/AndroidManifest.xml")
        }
    }
    if (gpsMockTest) {
        sourceSets.getByName("debug").manifest.srcFile("src/gpsMockTest/AndroidManifest.xml")
    }
    sourceSets.getByName("benchmark") {
        java.srcDirs("src/renderBenchmark/java", "src/release/java")
        manifest.srcFile("src/debug/AndroidManifest.xml")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    splits {
        abi {
            isEnable = powDiagnosticLibs == null
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86_64", "x86")
            isUniversalApk = powDiagnosticLibs == null
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            excludes += "META-INF/versions/**/OSGI-INF/MANIFEST.MF"
        }
    }
}

android.applicationVariants.configureEach {
    val version = versionName
    outputs.configureEach {
        val apkOutput = this as com.android.build.gradle.internal.api.ApkVariantOutputImpl
        val abi = apkOutput.getFilter("ABI") ?: "universal"
        if (gpsMockTest && buildType.name == "debug") {
            apkOutput.outputFileName = "UAC-${version}-gps-mock-test-${abi}.apk"
        } else if (buildType.name == "release") {
            apkOutput.outputFileName = "UAC-${version}-${abi}.apk"
        }
    }
}

tasks.register("signReleaseWithRotation") {
    val apkDir = layout.buildDirectory.dir(if (gpsMockTest) "outputs/apk/debug" else "outputs/apk/release")
    val apksignerJar = android.sdkDirectory.resolve("build-tools/${android.buildToolsVersion}/lib/apksigner.jar")
    val lineage = rootProject.file("signing/rotation-lineage")
    val newSigningFile = rootProject.file("signing/new-signing.properties")
    doLast {
        check(lineage.isFile) { "Missing ${lineage.absolutePath}. Create it with apksigner rotate." }
        check(newSigningFile.isFile) { "Missing ${newSigningFile.absolutePath}" }
        val rotated = Properties().apply { newSigningFile.inputStream().use { load(it) } }
        val oldStore = signingPropertiesFile.parentFile.resolve(signingProperties.getProperty("storeFile"))
        val newStore = newSigningFile.parentFile.resolve(rotated.getProperty("storeFile"))
        val version = checkNotNull(android.defaultConfig.versionName)
        val apks = apkDir.get().asFile.listFiles { file ->
            file.isFile && file.name.startsWith("UAC-$version-") && file.extension.equals("apk", ignoreCase = true)
        }.orEmpty()
        check(apks.isNotEmpty()) { "No release APKs to rotate in ${apkDir.get().asFile}" }
        apks.forEach { apk ->
            project.exec {
                environment("UAC_OLD_KS_PASS", signingProperties.getProperty("storePassword"))
                environment("UAC_OLD_KEY_PASS", signingProperties.getProperty("keyPassword"))
                environment("UAC_NEW_KS_PASS", rotated.getProperty("storePassword"))
                environment("UAC_NEW_KEY_PASS", rotated.getProperty("keyPassword"))
                commandLine(
                    "java", "-jar", apksignerJar.absolutePath, "sign",
                    "--ks", oldStore.absolutePath,
                    "--ks-key-alias", signingProperties.getProperty("keyAlias"),
                    "--ks-pass", "env:UAC_OLD_KS_PASS",
                    "--key-pass", "env:UAC_OLD_KEY_PASS",
                    "--next-signer",
                    "--ks", newStore.absolutePath,
                    "--ks-key-alias", rotated.getProperty("keyAlias"),
                    "--ks-pass", "env:UAC_NEW_KS_PASS",
                    "--key-pass", "env:UAC_NEW_KEY_PASS",
                    "--lineage", lineage.absolutePath,
                    apk.absolutePath,
                )
            }
            apk.parentFile.resolve("${apk.name}.idsig").delete()
        }
    }
}

tasks.matching { it.name == if (gpsMockTest) "packageDebug" else "packageRelease" }.configureEach {
    finalizedBy("signReleaseWithRotation")
}

val syncReleaseReadmes = tasks.register("syncReleaseReadmes") {
    group = "documentation"
    description = "Synchronize the release headings and APK names in both READMEs."
    doLast {
        val version = checkNotNull(android.defaultConfig.versionName)
        val versionLabel = "[0-9]+(?:\\.[0-9]+)+(?:[-+][A-Za-z0-9.+-]+)?"
        val apkName = Regex("UAC-$versionLabel-(arm64-v8a|armeabi-v7a|x86_64|x86|universal)\\.apk")
        listOf(
            Triple("README.md", "تغییرات نسخه", "تغییرات-نسخه"),
            Triple("README.en.md", "What's new in", "whats-new-in"),
        ).forEach { (name, title, anchor) ->
            val readme = rootProject.file(name)
            val original = readme.readText()
            val heading = Regex("(?m)^## ${Regex.escape(title)} $versionLabel$")
            val contentsLink = Regex("(?m)^- \\[${Regex.escape(title)} $versionLabel\\]\\(#$anchor-[^)]*\\)$")
            val versionAnchor = version.lowercase().replace(Regex("[^a-z0-9-]"), "")
            val updated = original
                .replace(heading) { "## $title $version" }
                .replace(contentsLink) { "- [$title $version](#$anchor-$versionAnchor)" }
                .replace(apkName) { "UAC-$version-${it.groupValues[1]}.apk" }
            if (updated != original) readme.writeText(updated)
        }
    }
}

tasks.matching { it.name == "assembleRelease" }.configureEach {
    dependsOn(syncReleaseReadmes)
    doLast {
        val dir = layout.buildDirectory.dir("outputs/apk/release").get().asFile
        val version = checkNotNull(android.defaultConfig.versionName)
        dir.resolve("UAC-$version-universal.apk").copyTo(dir.resolve("app-release.apk"), overwrite = true)
        dir.resolve("WHICH-APK.txt").writeText(
            """
            UAC SNI Spoofer $version
            Ù‡Ù…Ù‡ Ø§ÛŒÙ† ÙØ§ÛŒÙ„â€ŒÙ‡Ø§ Ø­Ø¯Ø§Ù‚Ù„ Ø§Ù†Ø¯Ø±ÙˆÛŒØ¯ Û· (Android 7.0) Ù…ÛŒâ€ŒØ®ÙˆØ§Ù‡Ù†Ø¯.
            All of these APKs require Android 7.0 or newer.

            UAC-$version-arm64-v8a.apk
              Ú¯ÙˆØ´ÛŒâ€ŒÙ‡Ø§ÛŒ Û¶Û´ Ø¨ÛŒØªÛŒ â€” ØªÙ‚Ø±ÛŒØ¨Ø§Ù‹ Ù‡Ù…Ù‡ Ú¯ÙˆØ´ÛŒâ€ŒÙ‡Ø§ÛŒ Û²Û°Û±Û· Ø¨Ù‡ Ø¨Ø¹Ø¯. Ø³Ø¨Ú©â€ŒØªØ± Ø§Ø³Øª. Ù¾ÛŒØ´Ù†Ù‡Ø§Ø¯ Ø§ØµÙ„ÛŒ.
              64-bit phones (most devices from 2017 on). Smaller. Recommended.

            UAC-$version-armeabi-v7a.apk
              Ú¯ÙˆØ´ÛŒâ€ŒÙ‡Ø§ÛŒ Û³Û² Ø¨ÛŒØªÛŒ Ù‚Ø¯ÛŒÙ…ÛŒ.
              32-bit phones only.

            UAC-$version-universal.apk
              Ø±ÙˆÛŒ Ù‡Ù…Ù‡ Ù…Ø¹Ù…Ø§Ø±ÛŒâ€ŒÙ‡Ø§ Ù†ØµØ¨ Ù…ÛŒâ€ŒØ´ÙˆØ¯. Ø­Ø¬Ù… Ø¨ÛŒØ´ØªØ±.
              Works on every CPU. Largest file.
              app-release.apk Ù‡Ù…ÛŒÙ† ÙØ§ÛŒÙ„ Ø§Ø³Øª.

            UAC-$version-x86_64.apk
            UAC-$version-x86.apk
              Ø§Ù…ÙˆÙ„Ø§ØªÙˆØ± / Ø´Ø¨ÛŒÙ‡â€ŒØ³Ø§Ø². Ø¨Ø±Ø§ÛŒ Ú¯ÙˆØ´ÛŒ ÙˆØ§Ù‚Ø¹ÛŒ Ù†ÛŒØ³Øª.
              Emulators only, not real phones.

            Ù†Ø³Ø®Ù‡ universal Ø±Ø§ Ù…ÛŒâ€ŒØªÙˆØ§Ù† Ø¨Ø§ arm64 Ø±ÙˆÛŒ Ù‡Ù…Ø§Ù† Ú¯ÙˆØ´ÛŒ Û¶Û´ Ø¨ÛŒØªÛŒ Ø¢Ù¾Ø¯ÛŒØª Ú©Ø±Ø¯
            (Ù‡Ù…Ø§Ù† Ø§Ù…Ø¶Ø§ Ùˆ versionCode Ø¨Ø§Ù„Ø§ØªØ± ÛŒØ§ Ù…Ø³Ø§ÙˆÛŒ).
            """.trimIndent() + "\n",
            Charsets.UTF_8,
        )
    }
}

tasks.register("copyTvApkNextToDebug") {
    dependsOn("assembleTv")
    doLast {
        copy {
            from(layout.buildDirectory.dir("outputs/apk/tv")) {
                include("*.apk")
                rename { "app-tv-armeabi-v7a.apk" }
            }
            into(layout.buildDirectory.dir("outputs/apk/debug"))
        }
    }
}

val generatedPowAars = layout.buildDirectory.dir("generated/pow-aars")

val isolatePsiphonAar = tasks.register<Exec>("isolatePsiphonAar") {
    val out = generatedPowAars.map { it.file("psiphontunnel-isolated.aar") }
    inputs.file(file("libs/psiphontunnel-2.0.44.aar"))
    inputs.file(rootProject.file("scripts/isolate_psiphon_aar.py"))
    outputs.file(out)
    commandLine("python", rootProject.file("scripts/isolate_psiphon_aar.py").absolutePath)
    environment("POW_PSIPHON_SRC", file("libs/psiphontunnel-2.0.44.aar").absolutePath)
    environment("POW_PSIPHON_DST", out.get().asFile.absolutePath)
}

val patchV2raySeqAar = tasks.register<Exec>("patchV2raySeqAar") {
    val out = generatedPowAars.map { it.file("libv2ray-seqpatched.aar") }
    inputs.file(file("libs/libv2ray-native-tun.aar"))
    inputs.file(rootProject.file("scripts/patch_v2ray_seq.py"))
    outputs.file(out)
    commandLine("python", rootProject.file("scripts/patch_v2ray_seq.py").absolutePath)
    environment("POW_V2RAY_SRC", file("libs/libv2ray-native-tun.aar").absolutePath)
    environment("POW_V2RAY_DST", out.get().asFile.absolutePath)
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")

    implementation(isolatePsiphonAar.map { it.outputs.files })
    implementation(patchV2raySeqAar.map { it.outputs.files })
    implementation("com.facebook.fresco:fresco:3.6.0")
    implementation("com.facebook.fresco:animated-webp:3.6.0")
    implementation("com.facebook.fresco:webpsupport:3.6.0")

    implementation(composeBom)
    androidTestImplementation(composeBom)

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.10.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.bouncycastle:bcpkix-jdk18on:1.78.1")
    implementation("com.google.zxing:core:3.5.3")

    debugImplementation("androidx.compose.ui:ui-tooling")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}

val nativeCoreAbis = listOf("arm64-v8a", "armeabi-v7a", "x86_64")
val coreLibraries = mapOf("Pow" to "libaether.so", "Direct" to "libDirect.so")
val nativeNoticeAssets = layout.buildDirectory.dir("generated/nativeCoreNotices/assets")
val copyNativeCoreNotices = tasks.register<Sync>("copyNativeCoreNotices") {
    from(rootProject.file("THIRD_PARTY_NOTICES.md"))
    from(rootProject.file("core/direct/LICENSE")) { rename { "AGPL-3.0.txt" } }
    from(rootProject.file("core/aether/TRADEMARK.md")) { rename { "AETHER-TRADEMARK.md" } }
    into(nativeNoticeAssets.map { it.dir("licenses") })
}
android.sourceSets.getByName("main").assets.srcDir(nativeNoticeAssets)
tasks.named("preBuild").configure { dependsOn(copyNativeCoreNotices) }

for ((core, library) in coreLibraries) {
    for (abi in nativeCoreAbis) {
        val output = file("src/main/jniLibs/$abi/$library")
        if (output.isFile) continue
        val suffix = abi.split('-').joinToString("") { it.replaceFirstChar(Char::uppercase) }
        val task = tasks.register<Exec>("buildUac${core}Core$suffix") {
            group = "build"
            description = "Build the UAC $core native core for $abi"
            val windows = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
            val script = rootProject.file(if (windows) "core/build-android.ps1" else "core/build-android.sh")
            val command = if (windows) {
                listOf("powershell.exe", "-ExecutionPolicy", "Bypass", "-File", script.absolutePath)
            } else {
                listOf("bash", script.absolutePath)
            }
            commandLine(command + listOf("-Abi", abi, "-Core", core))
            environment("ANDROID_HOME", android.sdkDirectory.absolutePath)
            inputs.dir(rootProject.file("core/aether/src"))
            inputs.files(rootProject.file("core/aether/Cargo.toml"), rootProject.file("core/aether/Cargo.lock"), script)
            if (core == "Direct") {
                inputs.dir(rootProject.file("core/direct/src"))
                inputs.files(rootProject.file("core/direct/Cargo.toml"), rootProject.file("core/direct/Cargo.lock"))
            }
            outputs.file(output)
        }
        tasks.named("preBuild").configure { dependsOn(task) }
    }
}

tasks.matching { it.name == "preReleaseBuild" }.configureEach {
    doLast {
        for ((core, library) in coreLibraries) {
            for (abi in nativeCoreAbis) {
                val binary = file("src/main/jniLibs/$abi/$library")
                val contents = if (binary.isFile) binary.readText(Charsets.ISO_8859_1) else ""
                val correctCore = if (core == "Direct") {
                    contents.contains("direct_start") && contents.contains("Direct IP sweep ") && !contents.contains("aether_start_json")
                } else {
                    contents.contains("aether_start_json") && !contents.contains("Direct IP sweep ")
                }
                check(correctCore) {
                    "Rebuild $library for $abi with core/build-android.ps1 -Abi $abi -Core $core."
                }
            }
        }
    }
}
