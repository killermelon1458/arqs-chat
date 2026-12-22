plugins { id("com.android.library") }

android {
    namespace = "us.voidpoint.arqs.chat.runtime"
    compileSdk = 36
    defaultConfig { minSdk = 26 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    api(project(":core"))
    testImplementation("junit:junit:4.13.2")
    if (providers.gradleProperty("arqsMaven").isPresent) {
        implementation("us.voidpoint.arqs:arqs-kotlin:0.1.1")
        implementation("us.voidpoint.arqs:arqs-e2ee-android:0.2.0-dev.2")
        implementation("androidx.room:room-runtime:2.7.2")
        modules {
            module("com.google.crypto.tink:tink") {
                replacedBy("com.google.crypto.tink:tink-android", "Android runtime uses Tink Android")
            }
        }
    }
}

if (providers.gradleProperty("arqsMaven").isPresent) {
    dependencyLocking { lockFile.set(file("libraries.lockfile")) }
}
