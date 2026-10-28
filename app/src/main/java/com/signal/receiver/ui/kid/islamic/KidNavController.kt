package com.signal.receiver.ui.kid.islamic

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember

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

class KidNavController {
    var selectedTab by mutableStateOf(0)
        private set
    val detailStack = mutableStateListOf<KidDetail>()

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

@Composable
fun rememberKidNavController(): KidNavController = remember { KidNavController() }

/** Stops the shared audio player when the composable using it goes away. */
@Composable
fun DisposableQuranAudio() {
    DisposableEffect(Unit) {
        onDispose { QuranAudioPlayer.stop() }
    }
}
