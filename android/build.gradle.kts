// Centralizza le versioni dei plugin Android, Compose, KSP e Room per tutti i moduli.
plugins {
    id("com.android.application") version "9.3.3" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.20" apply false
    id("com.google.devtools.ksp") version "2.3.10" apply false
    id("androidx.room") version "2.8.5" apply false
}
