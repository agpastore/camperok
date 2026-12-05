package cc.pastore.camperok.core

import org.junit.Assert.*
import org.junit.Test

/** Suite di regressione dedicata a aggiornamento Android. */
class AndroidUpdateTest {
    private val sha="a".repeat(64);private val signer="b".repeat(64)
    private val valid=AndroidUpdate(1,"cc.pastore.camperok",23,"test",26,1234,sha,signer,
        "https://camperok.example.org/updates/android/apks/$sha.apk","Prova")
    /** Controlla l’esito osservato usando le aspettative definite dalla fixture per aggiornamento Android. */
    private fun check(update: AndroidUpdate) = update.validate("https://camperok.example.org","cc.pastore.camperok",22,33,setOf(signer))
    /** Controlla i dati prima di restituire o applicare il risultato per aggiornamento Android. */
    private fun rejected(update: AndroidUpdate) { try { check(update); fail("Invalid update accepted") } catch (_: IllegalArgumentException) {} }
    /** Verifica il controllo dei permessi e dell’identità associata all’operazione e la compatibilità con versioni, schemi o dati precedenti. */
    @Test fun sameSignerNewerVersionAndFixedOriginAreAccepted() { check(valid) }
    /** Verifica la consistenza tra lo stato e le scritture correlate in caso di guasto e il controllo dei permessi e dell’identità associata all’operazione. */
    @Test fun rejectsRollbackOtherPackageUnknownSchemaAndDifferentSigner() {
        rejected(valid.copy(versionCode=22));rejected(valid.copy(versionCode=21));rejected(valid.copy(packageName="other"))
        rejected(valid.copy(schemaVersion=2));rejected(valid.copy(signerSha256="c".repeat(64)))
    }
    /** Verifica il rifiuto di input errati o di operazioni fuori dalle condizioni ammesse e le risposte del trasporto e gli esiti prodotti per il chiamante. */
    @Test fun rejectsAlternateOriginsTraversalQueriesAndNonHttps() {
        for(url in listOf("http://camperok.example.org/updates/android/apks/$sha.apk", "https://evil.example/$sha.apk",
            valid.downloadUrl+"?redirect=evil",valid.downloadUrl+"#x",valid.downloadUrl.replace("/apks/","/apks/../"),
            valid.downloadUrl.replace("camperok.example.org","camperok.example.org.evil.example"))) rejected(valid.copy(downloadUrl=url))
    }
    /** Verifica il rifiuto di input errati o di operazioni fuori dalle condizioni ammesse e la compatibilità con versioni, schemi o dati precedenti. */
    @Test fun rejectsOversizedTruncatedMetadataAndIncompatibleAndroid() {
        rejected(valid.copy(sizeBytes=0));rejected(valid.copy(sizeBytes=AndroidUpdate.MAX_APK_BYTES+1))
        rejected(valid.copy(sha256="aa"));rejected(valid.copy(minSdk=34));rejected(valid.copy(releaseNotes="x".repeat(2001)))
    }
}
