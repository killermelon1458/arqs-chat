plugins { id("com.android.application") }

android {
    namespace = "us.voidpoint.arqs.chat"
    compileSdk = 36
    defaultConfig {
        applicationId = "us.voidpoint.arqs.chat"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.0.0"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildTypes.getByName("debug") { signingConfig = null }
}

dependencies { implementation(project(":android-runtime")) }

if (providers.gradleProperty("arqsMaven").isPresent) {
    dependencyLocking { lockFile.set(file("libraries.lockfile")) }
}
