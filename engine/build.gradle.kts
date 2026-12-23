import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins { alias(libs.plugins.kotlin.jvm) }

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
kotlin { compilerOptions { jvmTarget = JvmTarget.JVM_17 } }

dependencies {
    testImplementation(libs.junit)
    testImplementation(libs.lwjgl)
    testImplementation(libs.lwjgl.egl)
    testImplementation(libs.lwjgl.opengles)
    testRuntimeOnly(variantOf(libs.lwjgl) { classifier("natives-linux") })
    testRuntimeOnly(variantOf(libs.lwjgl.opengles) { classifier("natives-linux") })
}

tasks.test {
    // The tests run the shipping shaders on a headless software GLES driver (Mesa).
    environment("EGL_PLATFORM", "surfaceless")
    environment("LIBGL_ALWAYS_SOFTWARE", "1")
    // Optional real clips, see tools/make-clips.sh. Without them the clip test is skipped.
    providers.gradleProperty("clipsDir").orNull?.let {
        systemProperty("clipsDir", it)
        inputs.dir(it)
    }
    testLogging { showStandardStreams = true }
}
