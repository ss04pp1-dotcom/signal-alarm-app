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

    private var player: MediaPlayer? = null

    fun urlFor(surah: Int, ayah: Int): String =
        "https://everyayah.com/data/Alafasy_128kbps/" +
            surah.toString().padStart(3, '0') + ayah.toString().padStart(3, '0') + ".mp3"

    fun toggle(context: Context, surah: Int, ayah: Int) {
        val tag = "$surah:$ayah"
        if (playingTag == tag) {
            stop()
            return
        }
        stop()
        buffering = true
        playingTag = tag
        lastError = null
        val appContext = context.applicationContext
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
            mp.setOnCompletionListener { stop() }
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

    fun stop() {
        runCatching { player?.stop() }
        runCatching { player?.release() }
        player = null
        playingTag = null
        buffering = false
    }
}
