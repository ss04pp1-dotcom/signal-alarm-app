package com.signal.receiver.ui.kid.islamic

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue

/**
 * In-screen navigation for the Islamic Life UI.
 *
 * DELIBERATELY does NOT touch the app's real NavHost: the decoy keeps
 * its whole world inside [com.signal.receiver.ui.kid.KidHomeScreen],
 * so the hidden app's navigation (STATUS screen behind the red FAB,
 * onboarding, etc.) is structurally untouched. Five root tabs mirror
 * the bottom bar; feature cards and in-content buttons push detail
 * screens onto a simple back stack handled by BackHandler.
 */
sealed interface KidDetail {
    data object QuranList : KidDetail
    data class QuranSurah(val surahNumber: Int) : KidDetail
    data object Namaz : KidDetail
    data object HadithList : KidDetail
    data object Dhikr : KidDetail
    data object HijriCalendar : KidDetail
    data object Qibla : KidDetail
    data object DuaList : KidDetail
    data object SearchAll : KidDetail
    data object More : KidDetail
}

class KidNavController(initialTab: Int = 0) {
    var selectedTab by mutableStateOf(initialTab)
        private set
    val detailStack = mutableStateListOf<KidDetail>()

    /**
     * v1.23.33 (audit M-31): process-death / rotation survival. The whole
     * controller used to sit in a bare remember{} — rotating the phone or a
     * low-memory process kill while reading a surah threw the holder back
     * to the home tab and emptied the back stack. The Saver restores the
     * tab + the detail stack (every detail is an object or carries only a
     * surah number, so a name-based encoding is exact).
     */
    companion object {
        fun fromName(name: String, arg: Int?): KidDetail? = when (name) {
            "QuranList" -> KidDetail.QuranList
            "QuranSurah" -> arg?.let { KidDetail.QuranSurah(it) }
            "Namaz" -> KidDetail.Namaz
            "HadithList" -> KidDetail.HadithList
            "Dhikr" -> KidDetail.Dhikr
            "HijriCalendar" -> KidDetail.HijriCalendar
            "Qibla" -> KidDetail.Qibla
            "DuaList" -> KidDetail.DuaList
            "SearchAll" -> KidDetail.SearchAll
            "More" -> KidDetail.More
            else -> null
        }

        val Saver: Saver<KidNavController, *> = listSaver(
            save = { c ->
                listOf<Any>(c.selectedTab) + c.detailStack.map { d ->
                    if (d is KidDetail.QuranSurah) listOf("QuranSurah", d.surahNumber)
                    else listOf(d.javaClass.simpleName, -1)
                }
            },
            restore = { saved ->
                KidNavController((saved[0] as Int).coerceIn(0, 4)).apply {
                    selectTab((saved[0] as Int).coerceIn(0, 4))
                    saved.drop(1).forEach { entry ->
                        @Suppress("UNCHECKED_CAST")
                        val pair = entry as? List<Any> ?: return@forEach
                        val name = pair.getOrNull(0) as? String ?: return@forEach
                        val arg = (pair.getOrNull(1) as? Int)?.takeIf { it >= 0 }
                        fromName(name, arg)?.let { detailStack.add(it) }
                    }
                }
            },
        )
    }

    val currentDetail: KidDetail? get() = detailStack.lastOrNull()

    fun selectTab(index: Int) {
        detailStack.clear()
        selectedTab = index
    }

    fun push(detail: KidDetail) {
        detailStack.add(detail)
    }

    fun pop() {
        if (detailStack.isNotEmpty()) detailStack.removeAt(detailStack.lastIndex)
    }

    /** Open a Quran surah straight from search/tabs (clears intermediate). */
    fun openSurah(surahNumber: Int) {
        detailStack.clear()
        detailStack.add(KidDetail.QuranSurah(surahNumber))
    }
}

// Round 2 fix (kidui#1): this helper still used a bare remember{} — the
// exact M-31 regression the Saver above exists to fix (tab + detail back
// stack thrown away on rotation / process death). It has no callers today,
// but any future caller would silently reintroduce the bug; saveable now,
// byte-identical to what KidHomeScreen already does.
@Composable
fun rememberKidNavController(): KidNavController =
    rememberSaveable(saver = KidNavController.Saver) { KidNavController() }

/** Stops the shared audio player when the composable using it goes away. */
@Composable
fun DisposableQuranAudio() {
    DisposableEffect(Unit) {
        onDispose { QuranAudioPlayer.stop() }
    }
}
