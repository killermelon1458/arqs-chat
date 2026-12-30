plugins {
    id("org.jetbrains.kotlin.jvm") version "2.2.10" apply false
    id("com.android.library") version "9.1.1" apply false
    id("com.android.application") version "9.1.1" apply false
    id("com.google.devtools.ksp") version "2.3.15" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.2.10" apply false
}

subprojects {
    dependencyLocking { lockAllConfigurations() }
}

// Development signing for debug and test APKs, from a directory outside every checkout.
// Without it, Android's default debug signing applies, so offline checks still work.
val devSigning = file(
    providers.gradleProperty("chatSigningDir").orNull
        ?: "${System.getProperty("user.home")}/.config/arqs-chat/signing",
)

subprojects {
    listOf("com.android.application", "com.android.library").forEach { plugin ->
        plugins.withId(plugin) {
            val keystore = devSigning.resolve("dev.p12")
            if (!keystore.isFile) return@withId
            val secret = devSigning.resolve("password").readLines().first()
            (extensions.getByName("android") as com.android.build.api.dsl.CommonExtension)
                .signingConfigs.getByName("debug").apply {
                    storeFile = keystore
                    storeType = "PKCS12"
                    storePassword = secret
                    keyAlias = "arqs-chat-dev"
                    keyPassword = secret
                }
        }
    }
}

// The release key belongs to the owner and is never made or kept by a build. `chatReleaseDir` holds
// `release.p12` and, in `password`, its password.
val releaseSigning = file(
    providers.gradleProperty("chatReleaseDir").orNull
        ?: "${System.getProperty("user.home")}/.config/arqs-chat/release",
)

subprojects {
    plugins.withId("com.android.application") {
        val keystore = releaseSigning.resolve("release.p12")
        if (!keystore.isFile) return@withId
        val secret = releaseSigning.resolve("password").readLines().first()
        (extensions.getByName("android") as com.android.build.api.dsl.ApplicationExtension)
            .signingConfigs.create("release").apply {
                storeFile = keystore
                storeType = "PKCS12"
                storePassword = secret
                keyAlias = "arqs-chat"
                keyPassword = secret
            }
    }
}
