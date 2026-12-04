package com.example.sgodiary

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/**
 * Файлы заданий: список, фоновое сканирование и сохранение на диск.
 *
 * Список собирается из кэша подробностей: в самом дневнике «Сетевой город»
 * вложений не отдаёт, они лежат в student/diary/assigns/{id}. Поэтому файлы
 * появляются после предзагрузки подробностей, а кнопка «Сканировать»
 * догружает недостающие подробности в фоне.
 */

/** Состояние фонового сканирования. */
internal object FilesScan {
    @Volatile var running = false
    @Volatile var done = 0
    @Volatile var total = 0
    @Volatile var error = ""
}

/** Сколько заданий догружать за один запуск сканирования. */
internal const val FILES_SCAN_LIMIT = 400

/** Пауза между запросами к СГО — чтобы не долбить сервер. */
internal const val FILES_SCAN_PAUSE_MS = 150L

/**
 * Все найденные файлы заданий с контекстом: дата, предмет, задание.
 */
internal fun SgoClient.knownFiles(): JSONArray {
    val out = JSONArray()
    val now = System.currentTimeMillis()
    val entries = synchronized(detailsCache) {
        detailsCache.filterValues { now - it.first < DETAILS_CACHE_TTL }
    }

    val items = mutableListOf<JSONObject>()
    for ((id, entry) in entries) {
        try {
            val details = JSONObject(entry.second)
            val files = details.optJSONArray("files") ?: continue
            for (i in 0 until files.length()) {
                val file = files.getJSONObject(i)
                val url = file.optString("url")
                if (url.isEmpty()) continue
                items.add(JSONObject().apply {
                    put("id", id)
                    put("name", file.optString("name").ifEmpty { "Файл" })
                    put("url", url)
                    put("subject", details.optString("subject"))
                    put("date", details.optString("date"))
                    put("topic", details.optString("topic"))
                })
            }
        } catch (e: Exception) {
            Log.w("SGO_FILES", "Не удалось прочитать подробности $id: ${e.message}")
        }
    }

    // Свежие сверху: так нужные файлы всегда под рукой.
    items.sortWith(compareByDescending<JSONObject> { it.optString("date") }
        .thenByDescending { it.optString("subject") })
    for (item in items) out.put(item)
    return out
}

/**
 * Задания из загруженных недель, у которых ещё нет подробностей.
 * Их подробности и надо догрузить, чтобы найти вложения.
 */
internal fun SgoClient.pendingAssignmentIds(): List<Int> {
    val ids = LinkedHashSet<Int>()
    val weeks = synchronized(diaryCache) { diaryCache.values.map { it.second } }
    for (weekJson in weeks) {
        try {
            val days = JSONObject(weekJson).optJSONArray("days") ?: continue
            for (i in 0 until days.length()) {
                val lessons = days.getJSONObject(i).optJSONArray("lessons") ?: continue
                for (j in 0 until lessons.length()) {
                    val lesson = lessons.getJSONObject(j)
                    for (key in listOf("tasks", "marks")) {
                        val arr = lesson.optJSONArray(key) ?: continue
                        for (k in 0 until arr.length()) {
                            val id = arr.getJSONObject(k).optInt("id")
                            if (id > 0) ids.add(id)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.w("SGO_FILES", "Не удалось разобрать неделю дневника: ${e.message}")
        }
    }
    val cached = synchronized(detailsCache) { detailsCache.keys.toSet() }
    return ids.filterNot { it in cached }
}

/**
 * Запускает фоновое сканирование подробностей заданий.
 * True — если сканирование уже шло и нового не запустили.
 */
internal fun SgoClient.startFilesScan(relogin: (() -> Boolean)? = null): Boolean {
    val pending: List<Int>
    synchronized(FilesScan) {
        if (FilesScan.running) return false
        pending = pendingAssignmentIds().take(FILES_SCAN_LIMIT)
        val hasWeeks = synchronized(diaryCache) { diaryCache.isNotEmpty() }
        if (pending.isEmpty() && hasWeeks) {
            // Все задания загруженных недель уже проверены.
            FilesScan.running = false
            FilesScan.done = 0
            FilesScan.total = 0
            FilesScan.error = ""
            return false
        }
        FilesScan.running = true
        FilesScan.done = 0
        FilesScan.total = pending.size
        FilesScan.error = ""
    }

    Thread {
        var ids = pending
        try {
            if (ids.isEmpty()) {
                // Дневник ещё не загружен — подгружаем недели вокруг сегодняшней,
                // иначе проверять нечего.
                try {
                    preloadDiaryWeeksForScan(2)
                } catch (e: AuthExpiredException) {
                    if (relogin != null && relogin()) {
                        preloadDiaryWeeksForScan(2)
                    } else {
                        FilesScan.error = e.message ?: "Сессия истекла"
                    }
                }
                ids = pendingAssignmentIds().take(FILES_SCAN_LIMIT)
                FilesScan.total = ids.size
            }

            for (id in ids) {
                try {
                    getAssignmentJson(id)
                } catch (e: AuthExpiredException) {
                    // Сессия истекла — перевходим и пробуем ещё раз.
                    if (relogin != null && relogin()) {
                        try {
                            getAssignmentJson(id)
                        } catch (e2: Exception) {
                            FilesScan.error = e2.message ?: ""
                        }
                    } else {
                        FilesScan.error = e.message ?: "Сессия истекла"
                    }
                } catch (e: Exception) {
                    FilesScan.error = e.message ?: ""
                }
                FilesScan.done++
                try {
                    Thread.sleep(FILES_SCAN_PAUSE_MS)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
        } finally {
            FilesScan.running = false
        }
    }.apply {
        isDaemon = true
        name = "sgo-files-scan"
        start()
    }
    return true
}

/**
 * Загружает недели дневника вокруг сегодняшней — нужно, когда дневник ещё
 * не открывали, а сканировать нечего.
 */
private fun SgoClient.preloadDiaryWeeksForScan(weeks: Int) {
    val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
    val cal = Calendar.getInstance().apply {
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }
    // Пн=1 -> 0, вс=7 -> 6.
    val offset = (cal.get(Calendar.DAY_OF_WEEK) + 5) % 7
    cal.add(Calendar.DAY_OF_YEAR, -offset)

    for (i in -weeks..weeks) {
        val target = Calendar.getInstance().apply {
            time = cal.time
            add(Calendar.DAY_OF_YEAR, 7 * i)
        }
        val weekStart = sdf.format(target.time)
        try {
            getDiaryJson(weekStart)
        } catch (e: Exception) {
            Log.w("SGO_FILES", "Не удалось загрузить неделю $weekStart: ${e.message}")
        }
    }
}

/** Имя файла без путей и запрещённых символов. */
internal fun safeFileName(name: String): String {
    var raw = name.trim().ifEmpty { "file" }
    raw = raw.replace("\\", "_").replace("/", "_")
    raw = raw.replace(Regex("[\\x00-\\x1f<>:\"\\|?*]"), "_")
    raw = raw.trim('.', ' ')
    return raw.take(120).ifEmpty { "file" }
}

/** Не перетираем одноимённые файлы: «ДЗ.pdf» → «ДЗ (2).pdf». */
private fun uniqueFile(dir: File, name: String): File {
    val dot = name.lastIndexOf('.')
    val stem = if (dot > 0) name.substring(0, dot) else name
    val ext = if (dot > 0) name.substring(dot + 1) else ""
    var candidate = File(dir, name)
    var counter = 2
    while (candidate.exists()) {
        val next = if (ext.isEmpty()) "$stem ($counter)" else "$stem ($counter).$ext"
        candidate = File(dir, next)
        counter++
    }
    return candidate
}

/** Тип файла по расширению — для «Загрузок». */
private fun mimeOf(name: String): String {
    val ext = name.substringAfterLast('.', "").lowercase()
    return when (ext) {
        "pdf" -> "application/pdf"
        "doc" -> "application/msword"
        "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        "xls" -> "application/vnd.ms-excel"
        "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "txt" -> "text/plain"
        "zip" -> "application/zip"
        else -> "application/octet-stream"
    }
}

/**
 * Сохраняет файл в «Загрузки» телефона.
 *
 * Android 10 и новее — общая папка «Загрузки» (MediaStore, без разрешений).
 * Старше — папка приложения внутри «Загрузок»: разрешения тоже не нужны.
 *
 * Возвращает пару: путь (для показа) и папку.
 */
internal fun saveAttachmentToDownloads(
    context: Context,
    bytes: ByteArray,
    name: String
): Pair<String, String> {
    val safeName = safeFileName(name)

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, safeName)
            put(MediaStore.Downloads.MIME_TYPE, mimeOf(safeName))
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Дневник")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Не удалось создать файл в «Загрузках»")
        try {
            resolver.openOutputStream(uri)?.use { it.write(bytes) }
                ?: throw IllegalStateException("Не удалось записать файл")
        } catch (e: Exception) {
            try {
                resolver.delete(uri, null, null)
            } catch (ignored: Exception) {
                Log.w("SGO_FILES", "Не удалось убрать недописанный файл: ${ignored.message}")
            }
            throw e
        }
        values.clear()
        values.put(MediaStore.Downloads.IS_PENDING, 0)
        resolver.update(uri, values, null, null)
        return "Загрузки/Дневник/$safeName" to "Загрузки/Дневник"
    }

    // Android 9 и старше: своя папка внутри «Загрузок» приложения.
    val base = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
        ?: File(context.filesDir, "downloads")
    val dir = File(base, "Дневник")
    if (!dir.exists()) dir.mkdirs()
    val target = uniqueFile(dir, safeName)
    FileOutputStream(target).use { it.write(bytes) }
    return target.absolutePath to target.absolutePath
}

/**
 * Открывает файл в системном браузере.
 *
 * Приложение отдаёт вложение как файл (Content-Disposition), поэтому браузер
 * показывает его или сразу кладёт в «Загрузки» — как удобно пользователю.
 */
internal fun openAttachmentInBrowser(context: Context, guid: String, name: String): Boolean {
    return try {
        val url = "http://127.0.0.1:8080/api/attachment/$guid?name=" + Uri.encode(name)
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        true
    } catch (e: Exception) {
        Log.w("SGO_FILES", "Не удалось открыть файл: ${e.message}")
        false
    }
}
