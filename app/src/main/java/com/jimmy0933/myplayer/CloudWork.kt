package com.jimmy0933.myplayer

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** A move, copy or delete inside Google Drive that is running now, as the progress bar shows it. */
data class CloudWork(val kind: String, val done: Int = 0, val total: Int = 0, val name: String = "") {
    /** The file being worked on counts as "n/total"; [done] ones are finished. */
    fun text(stopping: Boolean, waiting: String = ""): String = when {
        stopping -> "正在停止雲端$kind，等目前這個完成…"
        waiting.isNotEmpty() -> "雲端$kind $waiting"
        total == 0 -> "雲端$kind 準備中…"
        else -> "雲端$kind ${minOf(done + 1, total)}/$total" + if (name.isEmpty()) "" else " · $name"
    }

    /** -1 = unknown, the bar then just moves. */
    val fraction: Float get() = if (total <= 1) -1f else (done.toFloat() / total).coerceIn(0f, 1f)

    companion object {
        /**
         * Runs in a row that got nowhere, after one more: [progress] = it finished a file,
         * [stopped] = Android or a lost network ended it, which says nothing about the files.
         */
        fun fruitless(before: Int, progress: Boolean, stopped: Boolean): Int =
            if (progress) 0 else if (stopped) before else before + 1

        /** The message after [done] of [total] files, [failed] of them with an error. */
        fun summary(kind: String, total: Int, done: Int, failed: Int): String {
            val left = total - done
            return (if (left > 0) "已停止雲端$kind" else "雲端${kind}完成") +
                "：成功 ${done - failed} 個，失敗 $failed 個" +
                if (left > 0) "，其餘 $left 個沒有$kind" else ""
        }
    }
}

/**
 * Held by a backup and by a job that moves, renames or deletes a folder. A backup remembers
 * the folders it uploads to: one moved or deleted meanwhile would take the new files along.
 */
internal object CloudTree {
    val lock = kotlinx.coroutines.sync.Mutex()
    /** A folder job waits: the backup lets it go first after the current file. */
    @Volatile var folderWaiting = false
}

/**
 * How a whole folder went in one account: [done] files, messages of files that failed for
 * good, and of those worth another try ([later]) because the network or Google had trouble.
 */
internal class FolderOutcome(val done: Int, val errors: List<String>, val later: List<String>)

/**
 * What the user asked for. Either [items] go to folder [target], or (not for 刪除) the
 * whole folder [source] becomes [target]. For 刪除, [source] is the folder to remove too.
 */
internal data class CloudJob(
    val kind: String, val items: List<LocalMedia> = emptyList(), val source: String = "",
    val target: String = "", /** Names already in [target]. */ val taken: Set<String> = emptySet()
) {
    val wholeFolder: Boolean get() = source.isNotEmpty() && kind != "刪除"
    /** An existing folder changes its place or goes away ([CloudTree]). */
    val changesFolder: Boolean get() = source.isNotEmpty() && kind != "複製"

    /** The accounts it needs; a folder can be spread over all of them. */
    fun accounts(context: Context): List<String> {
        val all = CloudDrive.accounts(context)
        return if (source.isNotEmpty()) (items.mapNotNull { it.cloudAccount } + all).distinct()
            else items.mapNotNull { it.cloudAccount ?: all.firstOrNull() }.distinct()
    }

    fun toJson(): JSONObject = JSONObject().put("kind", kind).put("source", source).put("target", target)
        .put("taken", JSONArray(taken.toList()))
        .put("items", JSONArray(items.map { CloudRestoreWorker.encode(it) }))

    companion object {
        fun of(json: JSONObject): CloudJob {
            fun list(key: String) = json.getJSONArray(key).let { a -> (0 until a.length()).map { a.getString(it) } }
            return CloudJob(json.getString("kind"), list("items").mapNotNull { CloudRestoreWorker.decode(it) },
                json.getString("source"), json.getString("target"), list("taken").toSet())
        }
    }
}

/** How a job ended, for the message in the app. [movedFrom] → [movedTo]: the folder has a new path. */
internal data class CloudWorkResult(val message: String, val errors: List<String> = emptyList(),
                                    val movedFrom: String = "", val movedTo: String = "")

/** One file of a job that is finished: its new name, or why it failed. */
internal data class CloudStep(val name: String, val error: String?)

/** The current job; saved in files, so it goes on after Android closed the app. */
internal object CloudWorkRun {
    /** Not null from the start of a job until its result. */
    var work by mutableStateOf<CloudWork?>(null)
    var stopping by mutableStateOf(false)
    /** Why it is not going on right now, empty while it is. */
    var waiting by mutableStateOf("")
    var needsAuth by mutableStateOf(false)
    var result by mutableStateOf<CloudWorkResult?>(null)

    private fun jobFile(context: Context) = File(context.filesDir, "cloud_work.json")
    private fun logFile(context: Context) = File(context.filesDir, "cloud_work.log")
    private fun triesFile(context: Context) = File(context.filesDir, "cloud_work.tries")
    private fun resultFile(context: Context) = File(context.filesDir, "cloud_work_result.json")

    private fun write(file: File, json: JSONObject) {
        val part = File(file.path + ".tmp")
        part.writeText(json.toString())
        if (!part.renameTo(file)) throw java.io.IOException("無法儲存工作")
    }

    /** Blocking, like all of the following. */
    @Synchronized
    fun save(context: Context, job: CloudJob) {
        logFile(context).delete()
        triesFile(context).delete()
        resultFile(context).delete()
        write(jobFile(context), job.toJson())
    }

    @Synchronized
    fun job(context: Context): CloudJob? = jobFile(context).takeIf { it.isFile }?.let { file ->
        runCatching { CloudJob.of(JSONObject(file.readText())) }
            .onFailure { AppLog.e("CloudWork", "無法讀取未完成的工作", it); file.delete() }.getOrNull()
    }

    /** True if an earlier run already began this job; marks it as begun. */
    @Synchronized
    fun begun(context: Context): Boolean {
        val file = logFile(context)
        return file.exists().also { if (!it) file.createNewFile() }
    }

    /** See [CloudWork.fruitless]. */
    @Synchronized
    fun tries(context: Context): Int =
        runCatching { triesFile(context).readText().trim().toInt() }.getOrDefault(0)

    @Synchronized
    fun setTries(context: Context, value: Int) {
        runCatching { triesFile(context).writeText(value.toString()) }
    }

    /** Finished files by their place in the job. An entry cut off by a crash is left out. */
    @Synchronized
    fun steps(context: Context): Map<Int, CloudStep> {
        val file = logFile(context)
        if (!file.isFile) return emptyMap()
        return file.readLines().mapNotNull { line ->
            runCatching {
                val json = JSONObject(line)
                json.getInt("i") to CloudStep(json.getString("n"), json.optString("e").ifEmpty { null })
            }.getOrNull()
        }.toMap()
    }

    @Synchronized
    fun add(context: Context, index: Int, step: CloudStep) {
        // The line break comes first: it also closes an entry that was cut off.
        logFile(context).appendText("\n" + JSONObject().put("i", index).put("n", step.name)
            .put("e", step.error.orEmpty()))
    }

    @Synchronized
    fun finish(context: Context, end: CloudWorkResult) {
        write(resultFile(context), JSONObject().put("message", end.message)
            .put("errors", JSONArray(end.errors)).put("from", end.movedFrom).put("to", end.movedTo))
        jobFile(context).delete()
        logFile(context).delete()
        triesFile(context).delete()
        result = end
        work = null
        waiting = ""
        needsAuth = false
        stopping = false
        AppLog.i("CloudWork", "結束：${end.errors.size} 個錯誤")
    }

    /** A result the user has not seen because Android closed the app. */
    @Synchronized
    fun savedResult(context: Context): CloudWorkResult? = resultFile(context).takeIf { it.isFile }?.let { file ->
        runCatching {
            val json = JSONObject(file.readText())
            val errors = json.getJSONArray("errors")
            CloudWorkResult(json.getString("message"), (0 until errors.length()).map { errors.getString(it) },
                json.getString("from"), json.getString("to"))
        }.getOrNull()
    }

    @Synchronized
    fun seen(context: Context) {
        result = null
        resultFile(context).delete()
        CloudWorkWorker.clearFinished(context)
    }
}
