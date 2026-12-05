// Configura l’app, la cartografia, la versione Android e le dipendenze della dashboard.
import java.util.Properties
import java.net.URI

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
    id("androidx.room")
}

// Legge la configurazione della build da un file locale escluso da Git.
val localConfig = Properties().apply {
    val file = rootProject.file("secrets.properties")
    if (file.isFile) file.inputStream().use { load(it) }
}
// Dà precedenza alla chiave di ambiente e usa poi il valore del file locale.
val mapsApiKey = providers.environmentVariable("CAMPEROK_MAPS_API_KEY")
    .orElse(localConfig.getProperty("MAPS_API_KEY", "")).get().trim()

// Ogni distribuzione sceglie in compilazione l’origine HTTPS del proprio catalogo OTA.
val otaBaseUrl = providers.environmentVariable("CAMPEROK_OTA_BASE_URL")
    .orElse(localConfig.getProperty("OTA_BASE_URL", "")).get().trim().trimEnd('/')
if (otaBaseUrl.isNotEmpty()) {
    val origin = URI(otaBaseUrl)
    require(origin.scheme == "https" && origin.host != null && origin.userInfo == null &&
        origin.path.isEmpty() && origin.query == null && origin.fragment == null) {
        "CAMPEROK_OTA_BASE_URL deve indicare un’origine HTTPS senza percorso o credenziali"
    }
}

// Associa l’APK al sorgente della versione compilata.
val sourceUrl = providers.environmentVariable("CAMPEROK_SOURCE_URL")
    .orElse(localConfig.getProperty("SOURCE_URL", "")).get().trim()
if (sourceUrl.isNotEmpty()) {
    val url = URI(sourceUrl)
    require(url.scheme in setOf("http", "https") && url.host != null && url.userInfo == null) {
        "CAMPEROK_SOURCE_URL deve essere un URL HTTP(S) assoluto senza credenziali"
    }
}

/** Copia negli asset dell’APK i file legali distribuiti con il sorgente. */
abstract class CopyLegalAssets : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val licenseFile: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val copyrightFile: RegularFileProperty

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    /** Mantiene il testo degli asset identico ai file nella radice del progetto. */
    @TaskAction
    fun copyFiles() {
        val legal = outputDirectory.dir("legal").get().asFile
        licenseFile.get().asFile.copyTo(legal.resolve("LICENSE"), overwrite = true)
        copyrightFile.get().asFile.copyTo(legal.resolve("COPYRIGHT"), overwrite = true)
    }
}

androidComponents.onVariants { variant ->
    val copyLegalAssets = tasks.register<CopyLegalAssets>("copy${variant.name.replaceFirstChar { it.uppercaseChar() }}LegalAssets") {
        val repositoryRoot = rootProject.projectDir.parentFile
        licenseFile.set(repositoryRoot.resolve("LICENSE"))
        copyrightFile.set(repositoryRoot.resolve("COPYRIGHT"))
    }
    variant.sources.assets?.addGeneratedSourceDirectory(copyLegalAssets, CopyLegalAssets::outputDirectory)
}

// Definisce identità dell’app, livelli SDK, build e generazione del codice Room.
android {
    namespace = "cc.pastore.camperok"
    compileSdk = 37
    defaultConfig {
        applicationId = "cc.pastore.camperok"
        minSdk = 26
        targetSdk = 36
        versionCode = providers.gradleProperty("camperokVersionCode").orElse("34").get().toInt()
        versionName = providers.gradleProperty("camperokVersionName").orElse("0.16.1-prototype").get()
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        manifestPlaceholders["MAPS_API_KEY"] = mapsApiKey.ifEmpty { "NOT_CONFIGURED" }
        buildConfigField("boolean", "MAPS_CONFIGURED", mapsApiKey.isNotEmpty().toString())
        buildConfigField("String", "OTA_BASE_URL", "\"$otaBaseUrl\"")
        buildConfigField("String", "SOURCE_URL", "\"$sourceUrl\"")
    }
    buildTypes {
        release { isMinifyEnabled = false }
    }
    buildFeatures { compose = true; buildConfig = true }
    sourceSets.getByName("androidTest").assets.srcDir(file("build/ota-test-assets"))
    packaging { resources.excludes += setOf("META-INF/INDEX.LIST", "META-INF/io.netty.versions.properties") }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
room { schemaDirectory("$projectDir/schemas") }

// Raccoglie le librerie per Compose, Room, MQTT, mappe e test.
dependencies {
    implementation("com.hivemq:hivemq-mqtt-client:1.4.1")
    implementation(platform("com.hivemq:hivemq-mqtt-client-websocket:1.4.1"))
    implementation(platform("androidx.compose:compose-bom:2026.08.00"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.10.0")
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.room:room-runtime:2.8.5")
    implementation("androidx.room:room-ktx:2.8.5")
    ksp("androidx.room:room-compiler:2.8.5")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("com.google.android.gms:play-services-maps:20.1.0")
    // Maps brings an old Fragment dependency; Activity Result requires a current version.
    implementation("androidx.fragment:fragment:1.9.1")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
}
