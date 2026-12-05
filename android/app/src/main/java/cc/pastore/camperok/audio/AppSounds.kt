package cc.pastore.camperok.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.SoundPool
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import cc.pastore.camperok.R
import cc.pastore.camperok.core.FeedbackSound

/** Riproduce i segnali brevi dell’app mediante SoundPool e accoda quelli richiesti prima che i campioni siano pronti.
 * La riproduzione rispetta i volumi di sistema e sveglia e le impostazioni audio di Android. */
class AppSounds(context: Context) {
    private val main = Handler(Looper.getMainLooper())
    /** Collega l’identificativo del campione al relativo SoundPool e ricorda se il caricamento è concluso. */
    private data class Sample(val pool: SoundPool, val id: Int, var ready: Boolean = false)
    private val samples = mutableMapOf<FeedbackSound, Sample>()
    private val pending = ArrayDeque<Pair<FeedbackSound, Long>>()

    /** Carica separatamente i feedback dei controlli e il segnale di batteria bassa, che usa il canale sveglia. */
    init {
        load(context, AudioAttributes.USAGE_ASSISTANCE_SONIFICATION, mapOf(
            FeedbackSound.CLICK to R.raw.click,
            FeedbackSound.ARMED to R.raw.armed,
            FeedbackSound.DISARMED to R.raw.disarmed))
        load(context, AudioAttributes.USAGE_ALARM, mapOf(FeedbackSound.LOW_BATTERY to R.raw.low_battery))
    }

    /** Carica un campione nel pool e associa il suo identificativo all’effetto sonoro. */
    private fun load(context: Context, usage: Int, resources: Map<FeedbackSound, Int>) {
        runCatching {
            val pool = SoundPool.Builder().setMaxStreams(3).setAudioAttributes(AudioAttributes.Builder()
                .setUsage(usage).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()).build()
            pool.setOnLoadCompleteListener { loadedPool, id, status ->
                main.post {
                    samples.values.firstOrNull { it.pool === loadedPool && it.id == id }?.ready = status == 0
                    drain()
                }
            }
            resources.forEach { (sound, resource) -> samples[sound] = Sample(pool, pool.load(context, resource, 1)) }
        }
    }

    /** Riproduce l’effetto disponibile oppure lo conserva nella coda finché il caricamento è completato. */
    fun play(sound: FeedbackSound) {
        main.post {
            if (sound == FeedbackSound.CLICK) playReady(sound)
            else {
                // Preserve order during asynchronous loading, without replaying old effects later.
                if (pending.size >= 8) pending.removeFirst()
                pending.addLast(sound to SystemClock.elapsedRealtime())
                drain()
            }
        }
    }

    /** Riproduce gli effetti in attesa che ora dispongono di un campione caricato. */
    private fun drain() {
        while (pending.isNotEmpty()) {
            val (sound, at) = pending.first()
            if (SystemClock.elapsedRealtime() - at > 2_000 || samples[sound] == null) pending.removeFirst()
            else if (samples[sound]?.ready == true) { pending.removeFirst(); playReady(sound) }
            else break
        }
    }

    /** Invia al pool il campione già caricato con il volume previsto. */
    private fun playReady(sound: FeedbackSound) {
        val sample = samples[sound]?.takeIf { it.ready } ?: return
        val volume = if (sound == FeedbackSound.CLICK) .45f else .85f
        runCatching { sample.pool.play(sample.id, volume, volume, if (sound == FeedbackSound.CLICK) 0 else 1, 0, 1f) }
    }
}
