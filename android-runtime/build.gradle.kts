import com.google.devtools.ksp.gradle.KspExtension

plugins {
    id("com.android.library")
    id("com.google.devtools.ksp") apply false
}

val withLibraries = providers.gradleProperty("arqsMaven").isPresent
if (withLibraries) {
    apply(plugin = "com.google.devtools.ksp")
    extensions.configure<KspExtension> {
        arg("room.schemaLocation", layout.projectDirectory.dir("schemas").asFile.absolutePath)
    }
}

android {
    namespace = "us.voidpoint.arqs.chat.runtime"
    compileSdk = 36
    if (withLibraries) {
        sourceSets.getByName("test").kotlin.srcDir("src/roomToolingTest/kotlin")
        sourceSets.getByName("test").assets.srcDir("schemas")
    }
    defaultConfig {
        minSdk = 26
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    api(project(":core"))
    api(project(":files"))
    testImplementation("junit:junit:4.13.2")
    if (withLibraries) {
        implementation("us.voidpoint.arqs:arqs-kotlin:0.1.1")
        implementation("com.squareup.okhttp3:okhttp:4.12.0")
        implementation("us.voidpoint.arqs:arqs-e2ee-android:0.2.0-dev.2")
        implementation("tacr:tacr-kotlin:0.1.0-alpha.2")
        implementation("androidx.room:room-runtime:2.7.2")
        add("ksp", "androidx.room:room-compiler:2.7.2")
        add("kspTest", "androidx.room:room-compiler:2.7.2")
        testImplementation("org.robolectric:robolectric:4.16.1")
        androidTestImplementation("androidx.test:runner:1.6.2")
        androidTestImplementation("androidx.test.ext:junit:1.2.1")
        androidTestImplementation("junit:junit:4.13.2")
        modules {
            module("com.google.crypto.tink:tink") {
                replacedBy("com.google.crypto.tink:tink-android", "Android runtime uses Tink Android")
            }
        }
    }
}

if (withLibraries) {
    dependencyLocking { lockFile.set(file("libraries.lockfile")) }
}
