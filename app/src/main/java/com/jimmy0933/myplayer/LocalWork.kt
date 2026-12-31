package com.jimmy0933.myplayer

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/** A copy or move on the phone that is running now, as the progress bar shows it. */
data class LocalWork(val kind: String, val done: Int = 0, val total: Int = 0, val name: String = "",
                     val bytes: Long = 0, val allBytes: Long = 0) {
    /** -1 = unknown, the bar then just moves. */
    val fraction: Float get() = if (allBytes <= 0) -1f else (bytes.toFloat() / allBytes).coerceIn(0f, 1f)

    fun text(stopping: Boolean, waiting: String = ""): String = when {
        stopping -> "正在停止$kind…"
        waiting.isNotEmpty() -> "$kind $waiting"
        total == 0 -> "$kind 準備中…"
        else -> "$kind ${minOf(done + 1, total)}/$total" +
            (if (fraction >= 0f) " · ${(fraction * 100).toInt()}%" else "") + " · $name"
    }

    companion object {
        /** The message after [done] of [total] files, [failed] of them with an error. */
        fun summary(kind: String, total: Int, done: Int, failed: Int): String =
            (if (done < total) "已停止$kind" else "${kind}完成") + "：成功 ${done - failed} 個，失敗 $failed 個" +
                if (done < total) "，其餘 ${total - done} 個沒有$kind" else ""
    }
}

/**
 * [asFiles]: exactly into [target], any folder of the phone (needs all-files access);
 * else through the media library, which allows only its own folders.
 */
internal data class LocalJob(val kind: String, val items: List<LocalMedia>, val target: String, val asFiles: Boolean) {
    val move: Boolean get() = kind == "移動"

    fun toJson(): JSONObject = JSONObject().put("kind", kind).put("target", target).put("files", asFiles)
        .put("items", JSONArray(items.map { CloudRestoreWorker.encode(it) }))

    companion object {
        fun of(json: JSONObject): LocalJob {
            val items = json.getJSONArray("items")
            return LocalJob(json.getString("kind"),
                (0 until items.length()).mapNotNull { CloudRestoreWorker.decode(items.getString(it)) },
                json.getString("target"), json.getBoolean("files"))
        }
    }
}

/** Copies single files so that a stop at any moment leaves no broken file behind. */
internal object FileCopy {
    /**
     * What is being written: [part] gets the name [goal] once it is complete. For a renamed
     * file [part] is empty; for one in the media library [goal] is its address.
     */
    data class Current(val index: Int, val part: String, val goal: String, val size: Long)

    /**
     * Copies [source] into [dir] as [name], or "name (1)" if that is taken. [note] keeps what
     * [settle] needs after a crash. Null when [onBytes] said to stop; nothing is left then.
     */
    fun copy(source: File, dir: File, name: String, index: Int, note: (Current) -> Unit,
             onBytes: (Int) -> Boolean): File? {
        val size = source.length()
        val part = File(dir, ".myplayer-copy-$index.part")
        try {
            note(Current(index, part.path, MediaOperations.freeName(dir, name).path, size))
            var copied = 0L
            FileOutputStream(part).use { output ->
                source.inputStream().use { input ->
                    val buffer = ByteArray(1024 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        copied += read
                        if (!onBytes(read)) { part.delete(); return null }
                    }
                }
                // Really stored, before a move deletes the original.
                output.fd.sync()
            }
            if (copied != source.length() || part.length() != copied) throw IOException("複製後大小不符")
            part.setLastModified(source.lastModified())
            // The name may have been taken during a long copy.
            val goal = MediaOperations.freeName(dir, name)
            note(Current(index, part.path, goal.path, copied))
            if (!part.renameTo(goal)) throw IOException("無法完成檔案")
            return goal
        } catch (e: Exception) {
            part.delete()
            throw e
        }
    }

    /** After a crash: the finished file of [current], or null; an unfinished one is deleted. */
    fun settle(current: Current): File? {
        if (current.part.isNotEmpty() && File(current.part).exists()) {
            File(current.part).delete()
            return null
        }
        return File(current.goal).takeIf { it.isFile && it.length() == current.size }
    }
}

/** The current copy or move on the phone; saved in files, so it goes on after Android closed the app. */
internal object LocalWorkRun {
    data class Result(val message: String, val errors: List<String>)

    /** Not null from the start of a job until its result. */
    var work by mutableStateOf<LocalWork?>(null)
    var stopping by mutableStateOf(false)
    /** Why it is not going on right now, empty while it is. */
    var waiting by mutableStateOf("")
    var result by mutableStateOf<Result?>(null)

    private fun jobFile(context: Context) = File(context.filesDir, "local_work.json")
    private fun logFile(context: Context) = File(context.filesDir, "local_work.log")
    private fun currentFile(context: Context) = File(context.filesDir, "local_work.current")
    private fun resultFile(context: Context) = File(context.filesDir, "local_work_result.json")

    private fun write(file: File, json: JSONObject) {
        val part = File(file.path + ".tmp")
        part.writeText(json.toString())
        if (!part.renameTo(file)) throw IOException("無法儲存工作")
    }

    /** Blocking, like all of the following. */
    @Synchronized
    fun save(context: Context, job: LocalJob) {
        logFile(context).delete()
        currentFile(context).delete()
        resultFile(context).delete()
        write(jobFile(context), job.toJson())
    }

    @Synchronized
    fun job(context: Context): LocalJob? = jobFile(context).takeIf { it.isFile }?.let { file ->
        runCatching { LocalJob.of(JSONObject(file.readText())) }
            .onFailure { AppLog.e("LocalWork", "無法讀取未完成的工作", it); file.delete() }.getOrNull()
    }

    /** Finished files by their place in the job, with the error if there was one. */
    @Synchronized
    fun steps(context: Context): Map<Int, String?> {
        val file = logFile(context)
        if (!file.isFile) return emptyMap()
        return file.readLines().mapNotNull { line ->
            runCatching {
                val json = JSONObject(line)
                json.getInt("i") to json.optString("e").ifEmpty { null }
            }.getOrNull()
        }.toMap()
    }

    /**
     * Paths of all finished files that Android has to look at again. Kept in the log, because
     * those from before Android closed the app would otherwise never show up in the gallery.
     */
    @Synchronized
    fun changed(context: Context): List<String> = logFile(context).takeIf { it.isFile }?.let { parseChanged(it.readLines()) }.orEmpty()

    fun parseChanged(lines: List<String>): List<String> = lines.flatMap { line ->
        runCatching {
            val paths = JSONObject(line).optJSONArray("c")
            (0 until (paths?.length() ?: 0)).map { paths!!.getString(it) }
        }.getOrDefault(emptyList())
    }.distinct()

    /** [changed]: paths that were made or removed for this file. */
    fun entry(index: Int, error: String?, changed: List<String>): String =
        JSONObject().put("i", index).put("e", error.orEmpty()).put("c", JSONArray(changed)).toString()

    @Synchronized
    fun add(context: Context, index: Int, error: String?, changed: List<String> = emptyList()) {
        // The line break comes first: it also closes an entry that was cut off.
        logFile(context).appendText("\n" + entry(index, error, changed))
        currentFile(context).delete()
    }

    @Synchronized
    fun note(context: Context, current: FileCopy.Current) = write(currentFile(context), JSONObject()
        .put("i", current.index).put("part", current.part).put("goal", current.goal).put("size", current.size))

    @Synchronized
    fun current(context: Context): FileCopy.Current? = currentFile(context).takeIf { it.isFile }?.let { file ->
        runCatching {
            val json = JSONObject(file.readText())
            FileCopy.Current(json.getInt("i"), json.getString("part"), json.getString("goal"), json.getLong("size"))
        }.getOrNull()
    }

    @Synchronized
    fun forgetCurrent(context: Context) { currentFile(context).delete() }

    /** Ends [job] with what is done so far. */
    @Synchronized
    fun finish(context: Context, job: LocalJob): Result {
        val steps = steps(context)
        val errors = steps.toSortedMap().values.filterNotNull()
        val end = Result(LocalWork.summary(job.kind, job.items.size, steps.size, errors.size), errors)
        write(resultFile(context), JSONObject().put("message", end.message).put("errors", JSONArray(end.errors)))
        jobFile(context).delete()
        logFile(context).delete()
        currentFile(context).delete()
        result = end
        work = null
        waiting = ""
        stopping = false
        AppLog.i("LocalWork", "結束：${steps.size} / ${job.items.size}，${errors.size} 個錯誤")
        return end
    }

    /** A result the user has not seen because Android closed the app. */
    @Synchronized
    fun savedResult(context: Context): Result? = resultFile(context).takeIf { it.isFile }?.let { file ->
        runCatching {
            val json = JSONObject(file.readText())
            val errors = json.getJSONArray("errors")
            Result(json.getString("message"), (0 until errors.length()).map { errors.getString(it) })
        }.getOrNull()
    }

    @Synchronized
    fun seen(context: Context) {
        resultFile(context).delete()
        result = null
    }
}
