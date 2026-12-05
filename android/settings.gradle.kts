// Definisce i repository autorizzati per risolvere i plugin del progetto.
pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
// Applica gli stessi repository di dipendenza a tutti i moduli.
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories { google(); mavenCentral() }
}
// Imposta il nome stabile usato da Gradle per il progetto.
rootProject.name = "CamperOk"
// Include il modulo dell’applicazione principale.
include(":app")

// Include lo strumento debug separato per trasferire l’archivio fra package Android.
include(":packageMigration")

// Include lo strumento di diagnosi BLE, distribuito separatamente dalla dashboard.
include(":bleProbe")
