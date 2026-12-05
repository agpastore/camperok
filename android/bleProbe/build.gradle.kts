// Configura il modulo Android indipendente per la diagnostica BLE.
plugins { id("com.android.application") }
android {
    namespace = "cc.pastore.camperok.bleprobe"
    compileSdk = 37
    defaultConfig {
        applicationId = "cc.pastore.camperok.bleprobe"
        minSdk = 31
        targetSdk = 36
        versionCode = 1
        versionName = "1"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
androidComponents { beforeVariants(selector().withBuildType("release")) { it.enable = false } }
