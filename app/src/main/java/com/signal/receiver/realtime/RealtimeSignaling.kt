package com.signal.receiver.realtime

import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.tasks.await

/**
 * v1.7.0 REALTIME — Firestore signaling for WebRTC P2P sessions.
 *
 * WebRTC media itself flows DIRECTLY phone-to-phone (no server, no cost —
 * only the tiny SDP offer/answer + ICE candidates travel through one small
 * Firestore document, reusing the app's existing free-tier project).
 *
 * Session document (rt_sessions/{sessionId}):
 *   kind             check | audio | camera | screen
 *   offerSdp         kid's SDP offer (kid is always the publisher/offerer)
 *   answerSdp        owner's SDP answer
 *   kidCandidates[]  ICE candidates, trickled as they are gathered
 *   ownerCandidates[]  same, owner side
 *   status           pending -> live -> stop   (stop = either side ends it)
 *
 * The document carries no media and no personal data; it is tiny (a few KB)
 * and only lives for the duration of a session.
 */
data class RtSession(
    val kind: String = "",
    val offerSdp: String? = null,
    val answerSdp: String? = null,
    val kidCandidates: List<String> = emptyList(),
    val ownerCandidates: List<String> = emptyList(),
    val status: String = "pending",
)

object RealtimeSignaling {

    private const val COL = "rt_sessions"

    private fun doc(sessionId: String) =
        FirebaseFirestore.getInstance().collection(COL).document(sessionId)

    /** Owner creates the session doc BEFORE sending the wake signal. */
    suspend fun createSession(sessionId: String, kind: String): Result<Unit> = runCatching {
        doc(sessionId).set(
            mapOf(
                "kind" to kind,
                "status" to "pending",
                "createdAt" to FieldValue.serverTimestamp(),
            )
        ).await()
    }

    suspend fun publishOffer(sessionId: String, sdp: String): Result<Unit> = runCatching {
        doc(sessionId).update(mapOf("offerSdp" to sdp)).await()
    }

    suspend fun publishAnswer(sessionId: String, sdp: String): Result<Unit> = runCatching {
        doc(sessionId).update(mapOf("answerSdp" to sdp)).await()
    }

    suspend fun addKidCandidate(sessionId: String, candidate: String): Result<Unit> = runCatching {
        doc(sessionId).update("kidCandidates", FieldValue.arrayUnion(candidate)).await()
    }

    suspend fun addOwnerCandidate(sessionId: String, candidate: String): Result<Unit> = runCatching {
        doc(sessionId).update("ownerCandidates", FieldValue.arrayUnion(candidate)).await()
    }

    /** Best-effort status write used by BOTH sides (live / stop / failed). */
    suspend fun setStatus(sessionId: String, status: String): Result<Unit> = runCatching {
        doc(sessionId).update(mapOf("status" to status)).await()
    }

    /** Live session view. Emits the CURRENT doc immediately, then on change. */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun observe(sessionId: String): Flow<RtSession?> = callbackFlow {
        val listener = doc(sessionId).addSnapshotListener { snapshot, error ->
            if (error != null) {
                close(error)
                return@addSnapshotListener
            }
            if (snapshot != null && snapshot.exists()) {
                trySend(
                    RtSession(
                        kind = snapshot.getString("kind") ?: "",
                        offerSdp = snapshot.getString("offerSdp"),
                        answerSdp = snapshot.getString("answerSdp"),
                        kidCandidates = (snapshot.get("kidCandidates") as? List<*>)
                            ?.filterIsInstance<String>() ?: emptyList(),
                        ownerCandidates = (snapshot.get("ownerCandidates") as? List<*>)
                            ?.filterIsInstance<String>() ?: emptyList(),
                        status = snapshot.getString("status") ?: "pending",
                    )
                )
            }
        }
        awaitClose { listener.remove() }
    }
}
