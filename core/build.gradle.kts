plugins {
    `java-library`
    id("org.jetbrains.kotlin.jvm")
}

kotlin { compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

dependencies {
    api(project(":contract"))
    testImplementation("junit:junit:4.13.2")
}
