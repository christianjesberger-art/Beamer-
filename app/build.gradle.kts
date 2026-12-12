plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "de.gespraechsnotizai.beamermapping"
    compileSdk = 35
    defaultConfig {
        applicationId = "de.gespraechsnotizai.beamermapping"
        minSdk = 26
        targetSdk = 32
        versionCode = 1
        versionName = "1.0"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}
val copyMappingHtml by tasks.registering(Copy::class) {
    from(rootProject.file("index.html"))
    into(layout.projectDirectory.dir("src/main/assets"))
    rename { "index.html" }
}
tasks.named("preBuild").configure { dependsOn(copyMappingHtml) }
