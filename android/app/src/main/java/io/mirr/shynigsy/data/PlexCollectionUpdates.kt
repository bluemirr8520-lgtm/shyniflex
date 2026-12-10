package io.mirr.shynigsy.data

import android.content.Context
import android.widget.Toast
import io.mirr.shynigsy.player.PlaybackCompletionSignals
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/** Optional metadata work never delays position saving, navigation, or the next episode. */
internal object PlexCollectionUpdates {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val limit = Semaphore(1)
    private val generation = AtomicLong()
    private val pending = HashSet<String>()
    private val completed = LinkedHashSet<String>()

    fun invalidateAccount() { generation.incrementAndGet() }

    fun enqueue(context: Context, server: String, token: String, deviceId: String, item: MediaItem,
        choiceRevision: Long, playedPartId: Int? = null, playbackSession: String? = null) {
        if (item.id <= 0 || item.libraryId <= 0) return
        val app = context.applicationContext
        val account = PlaybackCompletionSignals.scope(server, token) ?: return
        val epoch = generation.get()
        val settings = WatchedCollectionStore(app).read()
        val key = listOf(account, item.libraryId, item.id, choiceRevision, playedPartId, playbackSession,
            settings.defaultName, settings.specialName).joinToString("\u0000")
        synchronized(pending) {
            if (key in pending || (playbackSession != null && key in completed) || pending.size >= 32) return
            pending.add(key)
        }
        scope.launch {
            val sessions = SessionStore(app)
            val ownership = PlexCollectionOwnership(app)
            fun isCurrent(): Boolean {
                if (generation.get() != epoch || !collectionChoiceIsCurrent(account, item, choiceRevision)) return false
                val saved = sessions.loadLast() ?: return false
                return saved.server == server && saved.token == token && ownership.read(server, token) != false
            }
            suspend fun reportFailure() {
                if (!isCurrent()) return
                withContext(Dispatchers.Main) {
                    if (generation.get() == epoch && collectionChoiceIsCurrent(account, item, choiceRevision))
                        Toast.makeText(app, "보았음은 저장됐지만 컬렉션을 변경하지 못했습니다. 나중에 보았음을 다시 선택해 주세요.", Toast.LENGTH_LONG).show()
                }
            }
            try {
                withTimeout(30_000) {
                    limit.withPermit {
                        if (!isCurrent()) return@withPermit
                        // Metadata PUT changes tags only. Keep it off the global playback-write
                        // lock; the backend rechecks account and whole-series choices immediately
                        // before sending it. An already-sent PUT cannot revoke a later watch choice.
                        val changedTag = PlexClient(server, token, deviceId).updateCompletedCollection(item.id, item.libraryId, settings,
                            playedPartId = playedPartId, isCurrent = ::isCurrent)
                        if (changedTag != null && isCurrent() && playbackSession != null) synchronized(pending) {
                            completed.add(key)
                            while (completed.size > 128) completed.remove(completed.first())
                        }
                    }
                }
            } catch (_: TimeoutCancellationException) {
                reportFailure()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                reportFailure()
            } finally {
                synchronized(pending) { pending.remove(key) }
            }
        }
    }
}
