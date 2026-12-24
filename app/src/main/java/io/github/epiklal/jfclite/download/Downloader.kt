package io.github.epiklal.jfclite.download

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import io.github.epiklal.jfclite.Graph
import io.github.epiklal.jfclite.R
import io.github.epiklal.jfclite.data.HttpException
import io.github.epiklal.jfclite.data.Track
import io.github.epiklal.jfclite.ui.MainActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Downloads über WorkManager: laufen weiter, wenn die App zu ist, und warten auf (WLAN-)Netz.
 * Ein einziger Job arbeitet die [DownloadQueue] ab, egal ob ein Titel oder die ganze Bibliothek.
 */
object Downloader {
    private const val WORK = "downloads"
    /** Bis 0.3.0 gab es einen Job pro Titel mit diesem Tag */
    private const val OLD_TAG = "download"

    fun enqueue(context: Context, tracks: List<Track>) {
        // APPEND: ein Lauf, der gerade zu Ende geht, sieht die neuen Titel vielleicht nicht mehr
        if (Graph.downloadQueue.add(tracks) > 0) start(context, ExistingWorkPolicy.APPEND_OR_REPLACE)
    }

    private fun start(context: Context, policy: ExistingWorkPolicy) {
        val network = if (Graph.settings.prefs.value.downloadOnWifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED
        val req = OneTimeWorkRequestBuilder<DownloadWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(network).setRequiresStorageNotLow(true).build())
            .setBackoffCriteria(BackoffPolicy.LINEAR, 1, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(WORK, policy, req)
    }

    /** Server ist erreichbar: nicht abwarten, bis die Pause nach einem Fehler vorbei ist. */
    suspend fun resume(context: Context) {
        if (Graph.downloadQueue.state.value.pending.isEmpty()) return
        if (!running(context).first()) start(context, ExistingWorkPolicy.REPLACE)
    }

    /** "Nur im WLAN" wurde umgestellt: gilt auch für das, was schon wartet. */
    fun restart(context: Context) {
        if (Graph.downloadQueue.state.value.pending.isNotEmpty()) start(context, ExistingWorkPolicy.REPLACE)
    }

    fun cancelAll(context: Context) {
        Graph.downloadQueue.clear()
        val wm = WorkManager.getInstance(context)
        wm.cancelUniqueWork(WORK)
        wm.cancelAllWorkByTag(OLD_TAG)
    }

    /** Lädt gerade wirklich (sonst: wartet auf Netz, Server oder Speicherplatz) */
    fun running(context: Context): Flow<Boolean> =
        WorkManager.getInstance(context).getWorkInfosForUniqueWorkFlow(WORK).map { infos ->
            infos.any { it.state == WorkInfo.State.RUNNING }
        }
}

class DownloadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    private val store = Graph.downloads
    private val queue = Graph.downloadQueue
    /** Fehler nacheinander, über beide Downloads hinweg */
    private val failures = AtomicInteger()

    override suspend fun doWork(): Result {
        val login = Graph.settings.login.value ?: return Result.failure()
        // App-Prozess frisch gestartet (Download lief im Hintergrund weiter)
        if (Graph.api.token == null) Graph.api.use(login)

        // Noch von 0.3.0 geplant: in die neue Warteschlange übernehmen
        inputData.getString("id")?.let { id ->
            if (Graph.library.tracks.value.isEmpty()) Graph.library.start()
            Graph.library.find(id)?.let { Downloader.enqueue(applicationContext, listOf(it)) }
            return Result.success()
        }

        try {
            val finished = coroutineScope {
                val progress = launch { showProgress() }
                // Höchstens zwei gleichzeitig: der Server soll nebenbei noch streamen können
                val results = List(2) { async(Dispatchers.IO) { work() } }.awaitAll()
                progress.cancel()
                results.all { it }
            }
            return if (finished) Result.success() else Result.retry()
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                store.flush()
                queue.save()
            }
        }
    }

    /** false = Server weg oder zu viele Fehler, später weitermachen */
    private suspend fun work(): Boolean {
        while (failures.get() < MAX_FAILURES) {
            currentCoroutineContext().ensureActive()
            val track = queue.next() ?: return true
            try {
                download(track)
                failures.set(0)
                queue.done(track.id)
            } catch (e: IOException) {
                if (track.id !in queue) continue // abgebrochen
                if (e is HttpException) {
                    failures.incrementAndGet()
                    queue.fail(track.id, forGood = e.code == 404)
                } else if (serverReachable()) {
                    failures.incrementAndGet()
                    queue.fail(track.id)
                    delay(2_000)
                } else {
                    return false
                }
            } finally {
                queue.release(track.id)
                store.partFile(track.id).delete()
            }
        }
        return false
    }

    private fun serverReachable() = try {
        Graph.api.serverInfo()
        true
    } catch (_: Exception) {
        false
    }

    private suspend fun download(track: Track) {
        val id = track.id
        if (store.isDownloaded(id)) return
        // Datei schon da, nur der Index wurde vor dem Beenden nicht mehr geschrieben
        if (!store.audioFile(id).exists()) {
            if (store.freeBytes() < MIN_FREE_BYTES) throw IOException("storage almost full")
            fetch(id, Graph.api.streamUrl(id), store.partFile(id))
            val cover = store.coverFile(track.coverId)
            if (track.coverId.isNotEmpty() && !cover.exists()) {
                // eigener Name je Titel: zwei Titel eines Albums laden dasselbe Cover evtl. gleichzeitig
                val tmp = File(cover.path + ".$id.part")
                try {
                    fetch(id, Graph.api.coverUrl(track.coverId, 600), tmp)
                    tmp.renameTo(cover)
                } catch (_: IOException) {
                    // Kein Cover: das Lied ist trotzdem fertig, nicht deswegen neu laden
                } finally {
                    tmp.delete()
                }
            }
            try {
                store.saveLyrics(id, Graph.api.lyrics(id))
            } catch (_: IOException) {
            }
        }
        currentCoroutineContext().ensureActive()
        if (id !in queue) throw IOException("cancelled")
        store.finish(track)
    }

    private suspend fun fetch(id: String, url: String, target: File) {
        val context = currentCoroutineContext()
        Graph.http.newCall(Request.Builder().url(url).build()).execute().use { resp ->
            if (!resp.isSuccessful) throw HttpException(resp.code, "HTTP ${resp.code}")
            val body = resp.body ?: throw IOException("empty body")
            // Anmeldeseite eines WLANs oder Proxys: nicht als Lied speichern
            if (body.contentType()?.subtype == "html") throw IOException("web page instead of a file")
            target.outputStream().use { out ->
                body.byteStream().use { input ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        context.ensureActive()
                        if (id !in queue) throw IOException("cancelled")
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                    }
                }
            }
        }
    }

    /**
     * Größere Downloads laufen als Vordergrunddienst mit Benachrichtigung: normale Jobs beendet
     * Android nach zehn Minuten und startet sie im Hintergrund nur ab und zu neu.
     */
    private suspend fun showProgress() {
        while (queue.state.value.pending.size < FOREGROUND_FROM) delay(1_000)
        while (true) {
            try {
                setForeground(foregroundInfo(queue.state.value))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return // im Hintergrund nicht erlaubt (ab Android 12): dann als normaler Job
            }
            delay(2_000)
        }
    }

    private fun foregroundInfo(state: DownloadQueue.State): ForegroundInfo {
        val ctx = applicationContext
        ctx.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, ctx.getString(R.string.downloads), NotificationManager.IMPORTANCE_LOW),
        )
        val open = PendingIntent.getActivity(
            ctx, 0, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE,
        )
        val finished = state.total - state.pending.size
        val notification = NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(ctx.getString(R.string.downloading, finished, state.total))
            .setProgress(state.total, finished, false)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }

    private companion object {
        const val CHANNEL = "downloads"
        const val NOTIFICATION_ID = 4711
        const val FOREGROUND_FROM = 20
        const val MAX_FAILURES = 5
        const val MIN_FREE_BYTES = 200_000_000L
    }
}
