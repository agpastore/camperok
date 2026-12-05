// Configura il modulo di supporto alla migrazione fra package Android.
plugins { id("com.android.application") }

android {
    namespace = "cc.pastore.camperok.migration"
    compileSdk = 37
    defaultConfig {
        applicationId = "cc.pastore.camperok.migration"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "1"
    }
    flavorDimensions += "target"
    productFlavors {
        create("legacy") {
            dimension = "target"
            applicationIdSuffix = ".legacy"
            manifestPlaceholders["targetPackage"] = "it.camperok.app.debug"
        }
        create("current") {
            dimension = "target"
            applicationIdSuffix = ".current"
            manifestPlaceholders["targetPackage"] = "cc.pastore.camperok"
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
androidComponents { beforeVariants(selector().withBuildType("release")) { it.enable = false } }
