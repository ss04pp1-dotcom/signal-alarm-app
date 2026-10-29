package com.signal.receiver.ui.kid.islamic

import android.content.Context
import android.media.MediaPlayer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * Single shared ayah-audio player for the Quran screen.
 *
 * Streams Mishary Alafasy's recitation from the public everyayah.com
 * CDN (https://everyayah.com/data/Alafasy_128kbps/SSSAAA.mp3 — surah
 * and ayah as 3-digit numbers). Fully network-optional: no internet or
 * a failed fetch only shows a short Bengali notice, nothing crashes,
 * and [stop] always releases the player so the Quran screen can be
 * left freely. Prepared asynchronously (prepareAsync) so the UI thread
 * is never blocked.
 *
 * v1.22.29 adds whole-surah playback: [toggleSurah] queues every ayah
 * number of the surah and auto-advances on each completion until the
 * end, exposing the position as compose state so the UI can show
 * progress and keep the current-ayah highlight moving.
 */
object QuranAudioPlayer {

    /** Tag of the ayah currently playing ("surah:ayah"), null when idle. */
    var playingTag by mutableStateOf<String?>(null)
        private set

    /** True while the player is preparing/buffering. */
    var buffering by mutableStateOf(false)
        private set

    /** Last user-visible error message (Bengali), shown as a toast. */
    var lastError by mutableStateOf<String?>(null)
        private set

    /** Surah number while a WHOLE-SURAH session runs, null otherwise. */
    var continuousSurah by mutableStateOf<Int?>(null)
        private set

    /** 0-based position inside the whole-surah queue currently playing. */
    var continuousIndex by mutableStateOf(0)
        private set

    /** Total ayahs in the running whole-surah queue. */
    var continuousTotal by mutableStateOf(0)
        private set

    private var player: MediaPlayer? = null
    private var queue: List<Int> = emptyList()

    fun urlFor(surah: Int, ayah: Int): String =
        "https://everyayah.com/data/Alafasy_128kbps/" +
            surah.toString().padStart(3, '0') + ayah.toString().padStart(3, '0') + ".mp3"

    /** Play one ayah solo (tap on an ayah card); tap again to stop it. */
    fun toggle(context: Context, surah: Int, ayah: Int) {
        val tag = "$surah:$ayah"
        if (playingTag == tag) {
            // Same ayah tapped again: stop it — whether it plays solo or
            // it is the current head of a whole-surah queue (the card's
            // "থামাতে চাপ দিন" hint stays honest in both cases).
            stop()
            return
        }
        // A solo play always ends any running whole-surah queue first.
        queue = emptyList()
        continuousSurah = null
        continuousIndex = 0
        continuousTotal = 0
        prepare(surah, ayah)
    }

    /**
     * Play (or stop) the WHOLE surah: ayahs play one after another,
     * auto-advancing until the last one finishes. [ayahNumbers] is the
     * surah's actual ayah-number list (handles Ayatul Kursi = 2:255).
     */
    fun toggleSurah(context: Context, surah: Int, ayahNumbers: List<Int>) {
        if (continuousSurah == surah) {
            stop()
            return
        }
        if (ayahNumbers.isEmpty()) return
        queue = ayahNumbers
        continuousSurah = surah
        continuousIndex = 0
        continuousTotal = ayahNumbers.size
        prepare(surah, ayahNumbers.first())
    }

    /** Stop playback if it belongs to a different surah than [surah]. */
    fun stopIfOtherSurah(surah: Int) {
        val tag = playingTag ?: return
        val playingSurah = tag.substringBefore(':').toIntOrNull() ?: return
        if (playingSurah != surah) stop()
    }

    private fun prepare(surah: Int, ayah: Int) {
        stopPlayer()
        buffering = true
        playingTag = "$surah:$ayah"
        lastError = null
        runCatching {
            val mp = MediaPlayer()
            player = mp
            mp.setAudioAttributes(
                android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            mp.setDataSource(urlFor(surah, ayah))
            mp.setOnPreparedListener {
                buffering = false
                runCatching { it.start() }
            }
            mp.setOnCompletionListener {
                if (continuousSurah != null && queue.isNotEmpty()) {
                    val next = continuousIndex + 1
                    if (next < queue.size) {
                        continuousIndex = next
                        prepare(surah, queue[next])
                    } else {
                        stop()
                    }
                } else {
                    stop()
                }
            }
            mp.setOnErrorListener { _, _, _ ->
                fail("অডিও চালানো যায়নি — ইন্টারনেট সংযোগ দেখে আবার চেষ্টা করুন")
                true
            }
            mp.prepareAsync()
        }.onFailure {
            fail("অডিও চালানো যায়নি — ইন্টারনেট সংযোগ দেখে আবার চেষ্টা করুন")
        }
    }

    private fun fail(msg: String) {
        lastError = msg
        stop()
    }

    /** Consume [lastError] once the UI has shown it. */
    fun clearError() {
        lastError = null
    }

    private fun stopPlayer() {
        runCatching { player?.stop() }
        runCatching { player?.release() }
        player = null
    }

    fun stop() {
        stopPlayer()
        playingTag = null
        buffering = false
        continuousSurah = null
        continuousIndex = 0
        continuousTotal = 0
        queue = emptyList()
    }
}
