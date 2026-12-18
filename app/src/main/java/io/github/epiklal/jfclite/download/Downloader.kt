package io.github.epiklal.jfclite.download

import android.content.Context
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import io.github.epiklal.jfclite.Graph
import io.github.epiklal.jfclite.data.HttpException
import io.github.epiklal.jfclite.data.Track
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import okhttp3.Request
import java.io.IOException

/** Downloads über WorkManager: laufen weiter, wenn die App zu ist, und warten auf (WLAN-)Netz. */
object Downloader {
    private const val TAG = "download"

    fun enqueue(context: Context, tracks: List<Track>) {
        val wm = WorkManager.getInstance(context)
        val network = if (Graph.settings.prefs.value.downloadOnWifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED
        val constraints = Constraints.Builder().setRequiredNetworkType(network).setRequiresStorageNotLow(true).build()
        for (track in tracks) {
            if (Graph.downloads.isDownloaded(track.id)) continue
            val req = OneTimeWorkRequestBuilder<DownloadWorker>()
                .setConstraints(constraints)
                .setInputData(Data.Builder().putString("id", track.id).build())
                .addTag(TAG)
                .addTag("id:${track.id}")
                .build()
            wm.enqueueUniqueWork("dl-${track.id}", ExistingWorkPolicy.KEEP, req)
        }
    }

    fun cancelAll(context: Context) {
        WorkManager.getInstance(context).cancelAllWorkByTag(TAG)
    }

    /** IDs der Titel, die noch warten oder gerade laden */
    fun pending(context: Context): Flow<Set<String>> =
        WorkManager.getInstance(context).getWorkInfosByTagFlow(TAG).map { infos ->
            infos.filter { !it.state.isFinished }
                .mapNotNull { info -> info.tags.firstOrNull { it.startsWith("id:") }?.removePrefix("id:") }
                .toSet()
        }

    /** Fehlgeschlagene (nach allen Versuchen) */
    fun failed(context: Context): Flow<Int> =
        WorkManager.getInstance(context).getWorkInfosByTagFlow(TAG).map { infos ->
            infos.count { it.state == WorkInfo.State.FAILED }
        }

    fun pruneFinished(context: Context) {
        WorkManager.getInstance(context).pruneWork()
    }
}

class DownloadWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        val id = inputData.getString("id") ?: return Result.failure()
        val store = Graph.downloads
        if (store.isDownloaded(id)) return Result.success()
        // App-Prozess frisch gestartet (Download lief im Hintergrund weiter): erst Anmeldung und Bibliothek laden
        if (Graph.library.tracks.value.isEmpty()) runBlocking { Graph.library.start() }
        if (Graph.settings.login.value == null) return Result.failure()
        val track = Graph.library.find(id) ?: return Result.failure()
        return try {
            fetch(Graph.api.streamUrl(id), store.partFile(id))
            if (track.coverId.isNotEmpty() && !store.coverFile(track.coverId).exists()) {
                val tmp = java.io.File(store.coverFile(track.coverId).path + ".part")
                try {
                    fetch(Graph.api.coverUrl(track.coverId, 600), tmp)
                    tmp.renameTo(store.coverFile(track.coverId))
                } catch (e: IOException) {
                    // Kein Cover oder Abbruch dabei: das Lied ist trotzdem fertig, nicht deswegen neu laden
                    tmp.delete()
                    if (isStopped) throw e
                }
            }
            try {
                store.saveLyrics(id, Graph.api.lyrics(id))
            } catch (_: IOException) {
            }
            if (isStopped) {
                store.partFile(id).delete()
                return Result.failure()
            }
            store.finish(track)
            Result.success()
        } catch (e: HttpException) {
            store.partFile(id).delete()
            if (e.code == 404) Result.failure() else retryOrFail()
        } catch (e: IOException) {
            store.partFile(id).delete()
            retryOrFail()
        }
    }

    private fun retryOrFail() = if (runAttemptCount < 3) Result.retry() else Result.failure()

    private fun fetch(url: String, target: java.io.File) {
        val req = Request.Builder().url(url).build()
        Graph.http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw HttpException(resp.code, "HTTP ${resp.code}")
            val body = resp.body ?: throw IOException("empty body")
            target.outputStream().use { out ->
                body.byteStream().use { input ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        if (isStopped) throw IOException("cancelled")
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                    }
                }
            }
        }
    }
}
