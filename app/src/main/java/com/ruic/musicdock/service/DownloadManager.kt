package com.ruic.musicdock.service

import android.content.Context
import android.net.Uri
import com.ruic.musicdock.core.AudioTarget
import com.ruic.musicdock.core.Config
import com.ruic.musicdock.core.Http
import com.ruic.musicdock.core.Logs
import com.ruic.musicdock.core.Quality
import com.ruic.musicdock.core.TextUtils
import com.ruic.musicdock.core.Track
import com.ruic.musicdock.data.LibraryDb
import com.ruic.musicdock.sources.Sources
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job as CoroutineJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * 下载队列：解析直链 → 流式下载 → 打标/歌词 → 写入曲库。
 *
 * 对应上游：musicdock/download.py
 *
 * **必须原样保留的四条业务规则**（都是上游踩坑攒下来的）：
 * 1. 试听片段检测：实际时长 < 标称 60% 且 < 标称-15s → 丢弃
 * 2. 码率异常检测：size*8/duration < 48kbps → 判定为错误文件
 * 3. 文件头嗅探：URL 后缀不可信，靠 magic bytes 认容器
 * 4. 先写临时文件、校验通过才落盘，半截文件永不进曲库
 *
 * 与上游的差异：落盘从「重命名到 ~/Music」改为「写入 MediaStore」，
 * 因此最后一步是 insert → 拷贝 → 解除 pending，而不是 os.replace。
 */
class DownloadManager(
    private val context: Context,
    private val library: LibraryDb,
    private val lyrics: LyricsService,
) {

    enum class Status(val text: String) {
        QUEUED("排队中"),
        RESOLVING("解析地址"),
        DOWNLOADING("下载中"),
        TAGGING("写入标签"),
        DONE("已完成"),
        FAILED("失败"),
        CANCELED("已取消"),
    }

    class Job(val track: Track, val qualityPref: String) {
        val id: String = UUID.randomUUID().toString().replace("-", "").take(12)

        @Volatile var status: Status = Status.QUEUED
        @Volatile var bytesDone: Long = 0L
        @Volatile var bytesTotal: Long = 0L
        @Volatile var speed: Double = 0.0
        @Volatile var quality: String = ""
        @Volatile var ext: String = ""
        @Volatile var path: String = ""
        @Volatile var provider: String = ""
        @Volatile var note: String = ""
        @Volatile var error: String = ""
        @Volatile var startedAt: Long = 0L
        @Volatile var finishedAt: Long = 0L
        @Volatile var cancelRequested: Boolean = false

        val createdAt: Long = System.currentTimeMillis()

        val active: Boolean get() = status in DownloadManager.ACTIVE_STATES

        fun toMap(): Map<String, Any?> = linkedMapOf(
            "id" to id,
            "track" to track.toMap(),
            "quality_pref" to qualityPref,
            "status" to status.name.lowercase(),
            "status_text" to status.text,
            "percent" to if (bytesTotal > 0) {
                minOf(100.0, bytesDone * 100.0 / bytesTotal)
            } else {
                0.0
            },
            "bytes_done" to bytesDone,
            "bytes_total" to bytesTotal,
            "speed" to speed,
            "quality" to quality,
            "quality_label" to if (quality.isNotEmpty()) Quality.label(quality) else "",
            "ext" to ext,
            "path" to path,
            "provider" to provider,
            "note" to note,
            "error" to error,
            "created_at" to createdAt,
            "finished_at" to finishedAt,
        )
    }

    private val jobs = ConcurrentHashMap<String, Job>()

    private val queue = Channel<Job>(Channel.UNLIMITED)

    private val _events = MutableSharedFlow<Map<String, Any?>>(
        replay = 0,
        extraBufferCapacity = 512,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** 进度事件流，由本地 HTTP 服务的 SSE 端点订阅 */
    val events: SharedFlow<Map<String, Any?>> = _events.asSharedFlow()

    private val workers = mutableListOf<CoroutineJob>()

    @Volatile
    private var concurrency: Int = Config.DEFAULT_CONCURRENCY

    fun start(scope: CoroutineScope, requestedConcurrency: Int = Config.DEFAULT_CONCURRENCY) {
        if (workers.isNotEmpty()) return
        concurrency = requestedConcurrency.coerceIn(1, 4)
        repeat(concurrency) {
            workers.add(scope.launch(Dispatchers.IO) { workerLoop() })
        }
        Logs.i("下载队列已启动，并发 $concurrency")
    }

    fun stop() {
        workers.forEach { it.cancel() }
        workers.clear()
    }

    fun enqueue(tracks: List<Track>, qualityPref: String = "lossless"): List<Map<String, Any?>> {
        val pref = if (qualityPref in setOf("lossless", "best", "standard")) {
            qualityPref
        } else {
            "lossless"
        }

        val created = mutableListOf<Job>()
        for (track in tracks) {
            val existing = jobs.values.firstOrNull { it.track.uid == track.uid && it.active }
            if (existing != null) {
                created.add(existing)
                continue
            }
            val job = Job(track, pref)
            jobs[job.id] = job
            queue.trySend(job)
            created.add(job)
            emit(linkedMapOf("type" to "job", "job" to job.toMap()))
        }
        return created.map { it.toMap() }
    }

    fun cancel(jobId: String): Boolean {
        val job = jobs[jobId] ?: return false
        if (!job.active) return false
        job.cancelRequested = true
        if (job.status == Status.QUEUED) {
            job.status = Status.CANCELED
            job.finishedAt = System.currentTimeMillis()
            emit(linkedMapOf("type" to "job", "job" to job.toMap()))
        }
        return true
    }

    fun snapshot(): Map<String, Any?> {
        val sorted = jobs.values.sortedByDescending { it.createdAt }
        return linkedMapOf(
            "active" to sorted.filter { it.active }.map { it.toMap() },
            "recent" to sorted.filter { !it.active }.take(30).map { it.toMap() },
            "concurrency" to concurrency,
        )
    }

    fun find(jobId: String): Job? = jobs[jobId]

    private fun emit(event: Map<String, Any?>) {
        _events.tryEmit(event)
    }

    private suspend fun workerLoop() {
        for (job in queue) {
            try {
                if (job.cancelRequested) {
                    markCanceled(job)
                    continue
                }
                process(job)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                // 兜底，保证 worker 不退出
                fail(job, "内部错误：${t::class.simpleName}")
            }
        }
    }

    private suspend fun process(job: Job) {
        job.status = Status.RESOLVING
        job.startedAt = System.currentTimeMillis()
        emit(linkedMapOf("type" to "job", "job" to job.toMap()))

        val source = try {
            Sources.get(job.track.source)
        } catch (e: Exception) {
            fail(job, e.message ?: "未知音源")
            return
        }

        val preferLossless = job.qualityPref != "standard"
        val target: AudioTarget? = try {
            withTimeoutOrNull(35_000L) {
                source.resolve(job.track, preferLossless)
            }
        } catch (e: Exception) {
            fail(job, e.message ?: "没有取到可下载地址")
            return
        }

        if (target == null) {
            fail(job, "解析下载地址超时，请稍后重试")
            return
        }
        if (job.cancelRequested) {
            markCanceled(job)
            return
        }
        if (job.qualityPref == "lossless" && !target.isLossless) {
            job.note = "该曲目无损不可用，已取最高音质 ${Quality.label(target.quality)}"
        }

        job.quality = target.quality
        job.ext = target.ext
        job.provider = target.provider
        job.bytesTotal = target.size
        job.status = Status.DOWNLOADING
        emit(linkedMapOf("type" to "job", "job" to job.toMap()))

        Config.ensureDirs()
        val filename = TextUtils.trackFilename(job.track.artists, job.track.title, target.ext)
        val finalName = TextUtils.uniqueFile(Config.tempDownloadDir, filename).name
        // 保留真实扩展名，jaudiotagger 靠后缀选择解析器
        val partFile = File(
            Config.tempDownloadDir,
            "${finalName.substringBeforeLast('.')}.part.${finalName.substringAfterLast('.')}",
        )

        val size: Long
        try {
            size = streamToFile(job, target, partFile)
        } catch (e: DownloadCanceled) {
            discard(partFile)
            markCanceled(job)
            return
        } catch (e: Exception) {
            discard(partFile)
            if (job.cancelRequested) {
                markCanceled(job)
            } else {
                fail(job, e.message ?: "下载失败")
            }
            return
        }

        if (job.cancelRequested) {
            discard(partFile)
            markCanceled(job)
            return
        }

        // 服务器实际返回的容器可能与 URL 后缀不一致（例如 URL 是 .mp3 实际是 FLAC）。
        // jaudiotagger 靠后缀选解析器，所以打标签前必须把临时文件改成真实扩展名。
        var workingFile = partFile
        if (job.ext.isNotEmpty() && job.ext != target.ext) {
            val base = partFile.name.substringBefore(".part.")
            val renamed = File(partFile.parentFile, "$base.part.${job.ext}")
            if (partFile.renameTo(renamed)) {
                workingFile = renamed
            }
        }

        // 有些站点会返回 10~30 秒试听片段，不能当完整歌曲收进曲库
        val actualDuration = Tagging.readDuration(workingFile)
        if (job.track.duration >= 30 && actualDuration > 0.0) {
            val shortLimit = minOf(job.track.duration * 0.6, job.track.duration - 15.0)
            if (actualDuration < shortLimit) {
                discard(workingFile)
                fail(
                    job,
                    "只拿到 ${actualDuration.toInt()} 秒试听片段（完整 ${job.track.duration} 秒），已丢弃",
                )
                return
            }
            if (size * 8.0 / actualDuration < 48_000.0) {
                discard(workingFile)
                fail(job, "音频码率异常，疑似试听片段或错误文件，已丢弃")
                return
            }
        }

        job.status = Status.TAGGING
        job.bytesDone = size
        job.bytesTotal = size
        emit(linkedMapOf("type" to "job", "job" to job.toMap()))

        val (cover, _) = CoverService.resolveCover(job.track)
        val lyricPayload = try {
            withTimeoutOrNull(15_000L) { lyrics.get(job.track) }
        } catch (e: Exception) {
            null
        }
        val lrc = lyricPayload?.get("lrc")?.toString() ?: ""

        Tagging.embedMetadata(workingFile, job.track, lrc, cover)

        // 落盘：临时文件 → MediaStore
        val published = publishToMediaStore(workingFile, job.ext)
        // 无论成功失败，临时文件都该清掉（成功时已拷进 MediaStore）
        discard(workingFile)
        if (published == null) {
            fail(job, "写入系统音乐库失败（可能是存储空间不足或没有权限）")
            return
        }

        val (contentUri, displayName) = published
        saveSidecar(displayName, cover, lrc)

        val item = library.add(
            uid = job.track.uid,
            source = job.track.source,
            sourceId = job.track.sourceId,
            title = job.track.title,
            artists = job.track.artists,
            album = job.track.album,
            quality = job.quality,
            ext = job.ext,
            contentUri = contentUri.toString(),
            displayName = displayName,
            size = size,
            // 用真实文件时长：搜索结果的 duration 在部分音源上是 0，
            // 存 0 会让曲库列表显示空白，也会让进度条算不出总长。
            duration = if (actualDuration > 0.0) {
                actualDuration.toInt()
            } else {
                job.track.duration
            },
            coverUrl = job.track.coverUrl,
            provider = target.provider,
            hasLyrics = lrc.isNotBlank(),
        )

        job.path = contentUri.toString()
        job.status = Status.DONE
        job.finishedAt = System.currentTimeMillis()
        job.speed = 0.0
        emit(linkedMapOf("type" to "job", "job" to job.toMap()))
        if (item != null) emit(linkedMapOf("type" to "library", "item" to item))
    }

    /** 判断拿到的是不是错误页。 */
    private fun suspiciousPayload(contentType: String, head: ByteArray): Boolean {
        // Jamendo 这类站点会用 text/html 声明真正的音频文件，所以先看文件头：
        // 只要能认出音频容器就放行，认不出才结合 Content-Type 判错。
        if (Http.sniffExt(head).isNotEmpty()) return false
        if (contentType.startsWith("text/html") || contentType.startsWith("application/json")) {
            return true
        }
        val text = String(head, Charsets.ISO_8859_1).trimStart()
        return text.startsWith("<") || text.startsWith("{") || text.startsWith("[")
    }

    private suspend fun streamToFile(job: Job, target: AudioTarget, partFile: File): Long =
        withContext(Dispatchers.IO) {
            val request = Request.Builder()
                .url(target.url)
                .apply {
                    Http.DEFAULT_HEADERS.forEach { (k, v) -> header(k, v) }
                    target.headers.forEach { (k, v) -> header(k, v) }
                    header("Accept", "*/*")
                }
                .get()
                .build()

            val client = Http.client.newBuilder()
                .readTimeout(60, TimeUnit.SECONDS)
                .callTimeout(0, TimeUnit.MILLISECONDS)
                .connectTimeout(15, TimeUnit.SECONDS)
                .build()

            client.newCall(request).execute().use { response ->
                if (response.code >= 400) {
                    throw IOException("音频地址返回 HTTP ${response.code}")
                }

                val contentType = (response.header("Content-Type") ?: "").lowercase()
                val total = response.header("Content-Length")?.toLongOrNull() ?: target.size
                job.bytesTotal = total

                val body = response.body ?: throw IOException("响应体为空")
                var written = 0L
                var head = ByteArray(0)
                var lastEmit = 0L
                val speedWindow = ArrayDeque<Pair<Long, Long>>()

                partFile.outputStream().use { output ->
                    body.byteStream().use { input ->
                        val buffer = ByteArray(Config.DOWNLOAD_CHUNK)
                        while (true) {
                            if (job.cancelRequested) throw DownloadCanceled()
                            val read = input.read(buffer)
                            if (read <= 0) break

                            if (head.size < 64) {
                                val take = minOf(read, 64 - head.size)
                                head += buffer.copyOfRange(0, take)
                                if (head.size >= 16) {
                                    val detected = Http.sniffExt(head)
                                    if (detected.isNotEmpty() && target.ext == "mp3") {
                                        // 服务器实际返回的容器与 URL 后缀不一致时，以真实格式为准
                                        job.ext = detected
                                    }
                                    if (detected.isEmpty() &&
                                        suspiciousPayload(contentType, head)
                                    ) {
                                        throw IOException("下载到的内容不是音频（解析地址已失效）")
                                    }
                                }
                            }

                            output.write(buffer, 0, read)
                            written += read
                            job.bytesDone = written

                            val now = System.nanoTime()
                            speedWindow.addLast(now to written)
                            while (speedWindow.size >= 2 &&
                                now - speedWindow.first().first > 2_000_000_000L
                            ) {
                                speedWindow.removeFirst()
                            }
                            if (speedWindow.size >= 2) {
                                val elapsedNs = speedWindow.last().first - speedWindow.first().first
                                if (elapsedNs > 200_000_000L) {
                                    val delta = speedWindow.last().second - speedWindow.first().second
                                    job.speed = delta.toDouble() / (elapsedNs / 1_000_000_000.0)
                                }
                            }

                            if (now - lastEmit >= 350_000_000L) {
                                lastEmit = now
                                emit(linkedMapOf("type" to "job", "job" to job.toMap()))
                            }
                        }
                    }
                }

                if (written < 32L * 1024L) {
                    throw IOException("文件太小，可能只拿到了试听片段或错误页")
                }
                written
            }
        }

    /** 把打完标签的临时文件写进系统音乐库。 */
    private suspend fun publishToMediaStore(localFile: File, ext: String): Pair<Uri, String>? =
        withContext(Dispatchers.IO) {
            val mime = mimeFor(ext)
            val uri = MediaStoreHelper.insertAudio(context, localFile.name, mime) ?: return@withContext null

            val written = try {
                MediaStoreHelper.openOutput(context, uri)?.use { output ->
                    localFile.inputStream().use { input ->
                        input.copyTo(output, Config.DOWNLOAD_CHUNK)
                    }
                    true
                } ?: false
            } catch (e: Exception) {
                Logs.e("写入 MediaStore 失败：${e.message}", e)
                false
            }

            if (!written) {
                MediaStoreHelper.delete(context, uri)
                return@withContext null
            }

            MediaStoreHelper.finishPending(context, uri)
            val actualName = MediaStoreHelper.displayNameOf(context, uri).ifEmpty { localFile.name }
            uri to actualName
        }

    /** 封面和 .lrc 作为独立文件一并落盘（对应上游的 save_cover / save_lrc）。 */
    private suspend fun saveSidecar(
        displayName: String,
        cover: ByteArray,
        lrc: String,
    ) = withContext(Dispatchers.IO) {
        val stem = displayName.substringBeforeLast('.', displayName)

        if (cover.isNotEmpty()) {
            val coverExt = CoverService.coverExtension(cover)
            if (coverExt.isNotEmpty()) {
                val name = "$stem.$coverExt"
                val uri = MediaStoreHelper.insertImage(context, name) ?: return@withContext
                try {
                    MediaStoreHelper.openOutput(context, uri)?.use { it.write(cover) }
                    MediaStoreHelper.finishPending(context, uri)
                } catch (e: Exception) {
                    MediaStoreHelper.delete(context, uri)
                }
            }
        }

        if (lrc.isNotBlank()) {
            val name = "$stem.lrc"
            val uri = MediaStoreHelper.insertDocument(context, name) ?: return@withContext
            try {
                MediaStoreHelper.openOutput(context, uri)?.use { it.write(lrc.toByteArray(Charsets.UTF_8)) }
                MediaStoreHelper.finishPending(context, uri)
            } catch (e: Exception) {
                MediaStoreHelper.delete(context, uri)
            }
        }
    }

    private fun mimeFor(ext: String): String = when (ext.lowercase()) {
        "flac" -> "audio/flac"
        "mp3" -> "audio/mpeg"
        "m4a" -> "audio/mp4"
        "aac" -> "audio/aac"
        "ogg" -> "audio/ogg"
        "wav" -> "audio/wav"
        "wma" -> "audio/x-ms-wma"
        "aiff" -> "audio/aiff"
        else -> "audio/mpeg"
    }

    private fun discard(file: File) {
        runCatching { if (file.exists()) file.delete() }
    }

    private fun fail(job: Job, message: String) {
        job.status = Status.FAILED
        job.error = message
        job.finishedAt = System.currentTimeMillis()
        job.speed = 0.0
        emit(linkedMapOf("type" to "job", "job" to job.toMap()))
    }

    private fun markCanceled(job: Job) {
        job.status = Status.CANCELED
        job.finishedAt = System.currentTimeMillis()
        job.speed = 0.0
        emit(linkedMapOf("type" to "job", "job" to job.toMap()))
    }

    private class DownloadCanceled : IOException("用户取消下载")

    companion object {
        /** 处于「进行中」的状态集合 */
        val ACTIVE_STATES: Set<Status> = setOf(
            Status.QUEUED,
            Status.RESOLVING,
            Status.DOWNLOADING,
            Status.TAGGING,
        )
    }
}
