plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val runNumber = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()

android {
    namespace = "de.justin.jarvis"
    compileSdk = 34

    defaultConfig {
        applicationId = "de.justin.jarvis"
        minSdk = 29
        targetSdk = 34
        versionCode = runNumber
        versionName = "1.0.$runNumber"
        // Für den Emulator-Test (x86_64) alle Prozessoren einpacken, sonst nur Handys (arm64).
        if (!project.hasProperty("allAbis")) ndk { abiFilters += listOf("arm64-v8a") }
    }

    signingConfigs {
        create("shared") {
            storeFile = file("jarvis.keystore")
            storePassword = "jarvis123"
            keyAlias = "jarvis"
            keyPassword = "jarvis123"
        }
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("shared")
        }
        getByName("debug") {
            signingConfig = signingConfigs.getByName("shared")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    buildFeatures { buildConfig = true }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("com.alphacephei:vosk-android:0.3.47@aar")
    implementation("net.java.dev.jna:jna:5.13.0@aar")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}

// Schriften für die Holo-Oberfläche beim Bauen laden (nicht erst auf dem Handy aus dem Internet).
// Klappt der Download nicht, nimmt die App einfach die Standardschrift.
val fetchFonts by tasks.registering {
    val dir = file("src/main/assets/ui/fonts")
    outputs.dir(dir)
    doLast {
        dir.mkdirs()
        listOf("orbitron" to listOf("500", "700"), "rajdhani" to listOf("500", "600", "700")).forEach { (f, weights) ->
            weights.forEach { w ->
                val out = File(dir, "$f-latin-$w-normal.woff2")
                if (!out.exists()) try {
                    uri("https://cdn.jsdelivr.net/npm/@fontsource/$f@5.0.8/files/$f-latin-$w-normal.woff2").toURL()
                        .openStream().use { input -> out.outputStream().use { output -> input.copyTo(output) } }
                } catch (e: Exception) {
                    logger.warn("Schrift $f $w nicht geladen: ${e.message}")
                }
            }
        }
    }
}
tasks.named("preBuild") { dependsOn(fetchFonts) }
