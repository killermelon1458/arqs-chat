plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Shown in Settings. "-dirty" marks a build from uncommitted changes.
val commit = runCatching {
    providers.exec {
        commandLine("git", "describe", "--always", "--dirty", "--abbrev=7", "--exclude=*")
        isIgnoreExitValue = true
    }.standardOutput.asText.get().trim()
}.getOrDefault("").ifEmpty { "unknown" }

val voice = providers.gradleProperty("voice").isPresent
if (voice) androidComponents.onVariants { it.sources.manifests.addStaticManifestFile("src/voice/AndroidManifest.xml") }
val svg = providers.gradleProperty("svg").isPresent
if (svg) androidComponents.onVariants { it.sources.manifests.addStaticManifestFile("src/svg/AndroidManifest.xml") }

/** The license and the notices of the repository, for About. */
abstract class LegalTexts : DefaultTask() {
    @get:InputFiles abstract val texts: ConfigurableFileCollection
    @get:OutputDirectory abstract val folder: DirectoryProperty
    @TaskAction fun copy() = texts.forEach { it.copyTo(folder.get().file(it.name).asFile, overwrite = true) }
}
androidComponents.onVariants { variant ->
    val legal = tasks.register<LegalTexts>("legalTexts" + variant.name.replaceFirstChar(Char::uppercase)) {
        texts.from(rootProject.file("LICENSE"), rootProject.file("THIRD-PARTY-NOTICES.txt"))
    }
    variant.sources.assets?.addGeneratedSourceDirectory(legal, LegalTexts::folder)
}

android {
    namespace = "us.voidpoint.arqs.chat"
    compileSdk = 36
    defaultConfig {
        applicationId = "us.voidpoint.arqs.chat"
        minSdk = 26
        targetSdk = 36
        // Raise both for every APK given out; see AGENTS.md and CHANGELOG.md.
        versionCode = 61
        versionName = "0.43.0"
        buildConfigField("String", "COMMIT", "\"$commit\"")
        // Group chats are off unless -Pgroups is given, until their security review passes.
        buildConfigField("boolean", "GROUPS", providers.gradleProperty("groups").isPresent.toString())
        // Reactions are off unless -Preactions is given.
        buildConfigField("boolean", "REACTIONS", providers.gradleProperty("reactions").isPresent.toString())
        // Files in groups are off unless -PgroupFiles is given, and need -Pgroups.
        buildConfigField(
            "boolean", "GROUP_FILES",
            (providers.gradleProperty("groups").isPresent && providers.gradleProperty("groupFiles").isPresent).toString(),
        )
        // Voice messages are off unless -Pvoice is given; only then the app asks for the microphone.
        buildConfigField("boolean", "VOICE", voice.toString())
        // SVG drawings are ordinary files unless -Psvg is given.
        buildConfigField("boolean", "SVG", svg.toString())
        // Very large pictures are ordinary files unless -PlargePictures is given.
        buildConfigField("boolean", "LARGE_PICTURES", providers.gradleProperty("largePictures").isPresent.toString())
        // Read by scripts/release-check.py, which says what an APK contains.
        manifestPlaceholders["features"] = listOf("groups", "reactions", "voice", "groupFiles", "svg", "largePictures")
            .filter { providers.gradleProperty(it).isPresent }.joinToString(" ").ifEmpty { "none" }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    // The device tests can also run against the release build, which has to be signed with the same key.
    testBuildType = providers.gradleProperty("deviceTests").getOrElse("debug")
    buildTypes {
        // Test builds are an app of their own, so that they can never touch the release app or its data.
        // -Plab makes a second one beside it, for device tests; never given out.
        debug {
            val lab = providers.gradleProperty("lab").isPresent
            applicationIdSuffix = if (lab) ".lab" else ".debug"
            manifestPlaceholders["icon"] = "@mipmap/ic_debug"
            manifestPlaceholders["appLabel"] = if (lab) "ARQS Chat Lab" else "ARQS Chat Test"
        }
        // Unsigned; the owner signs it, see docs/implementation/RELEASING.md. Only tests use a throwaway key.
        release {
            isDebuggable = false
            // Neither this app nor the encryption library has been tested with code shrinking.
            isMinifyEnabled = false
            isShrinkResources = false
            signingConfig = signingConfigs.findByName("release")
            // The owner chose ic_forest over ic_plum; this is the one place to change it.
            manifestPlaceholders["icon"] = "@mipmap/ic_forest"
            manifestPlaceholders["appLabel"] = "ARQS Chat"
        }
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    // Drawings that the tests on the computer and on a device share.
    for (tests in listOf("test", "androidTest")) sourceSets.getByName(tests).kotlin.directories.add("src/svgSamples/kotlin")
    testOptions { unitTests.isIncludeAndroidResources = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(project(":android-runtime"))
    implementation(project(":contract"))
    implementation(project(":files"))

    implementation(platform("androidx.compose:compose-bom:2025.09.01"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.11.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.4")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    // Plays videos from the app's own files; the core player only, with our own controls.
    implementation("androidx.media3:media3-exoplayer:1.10.1")
    // Every emoji this phone can draw, offline.
    implementation("androidx.emoji2:emoji2-emojipicker:1.6.0")
    implementation("androidx.emoji2:emoji2:1.6.0")
    // Draws SVG files on Android's own canvas, in a process without any access; see svg/SvgService.kt.
    implementation("com.caverock:androidsvg-aar:1.4")
    // QR display and scanning (ZXing only, no Google Play services).
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")

    // The scripted fake engine exists for tests only.
    testImplementation(testFixtures(project(":contract")))
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.16.1")
    testImplementation(platform("androidx.compose:compose-bom:2025.09.01"))
    testImplementation("androidx.compose.ui:ui-test-junit4")
    testImplementation("androidx.test.ext:junit:1.3.0")
    testImplementation("androidx.test:runner:1.7.0")
    testImplementation("androidx.test.espresso:espresso-core:3.7.0")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")

    androidTestImplementation(platform("androidx.compose:compose-bom:2025.09.01"))
    androidTestImplementation(testFixtures(project(":contract")))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.7.0")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}

if (providers.gradleProperty("arqsMaven").isPresent) {
    dependencyLocking { lockFile.set(file("libraries.lockfile")) }
}
