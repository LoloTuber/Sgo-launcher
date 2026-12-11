package com.example.sgodiary

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

/**
 * Подробности задания (оценки или домашнего задания).
 *
 * Ответ кэшируется на 30 минут: клик по оценке не должен каждый раз
 * ходить в СГО. Заранее загруженные подробности лежат в том же кэше.
 */
internal fun SgoClient.getAssignmentJson(id: Int, force: Boolean = false): String {
    // force=True — перечитываем задание у СГО: учитель мог изменить
    // описание или добавить вложение.
    if (!force) {
        val cached = synchronized(detailsCache) {
            val entry = detailsCache[id]
            if (entry != null && System.currentTimeMillis() - entry.first < DETAILS_CACHE_TTL) entry else null
        }
        if (cached != null) {
            rememberAttachmentFiles(id, cached.second)
            return cached.second
        }
    }

    val json = fetchAssignmentJson(id)
    synchronized(detailsCache) { detailsCache[id] = Pair(System.currentTimeMillis(), json) }
    rememberAttachmentFiles(id, json)
    return json
}

/**
 * Запоминает прикреплённые файлы задания.
 *
 * Они нужны, чтобы вложения учителя были видны прямо в списке дневника.
 * Реестр живёт отдельно от кэша подробностей: кэш протухает, а найденные
 * вложения должны оставаться в списке до следующей перепроверки.
 */
private fun SgoClient.rememberAttachmentFiles(id: Int, json: String) {
    try {
        val obj = JSONObject(json)
        val files = obj.optJSONArray("files") ?: JSONArray()
        synchronized(attachmentFiles) { attachmentFiles[id] = files }
        // Список заменяем целиком: удалённые учителем вложения исчезают,
        // новые появляются.
        val context = JSONObject().apply {
            put("files", files)
            put("subject", obj.optString("subject"))
            put("topic", obj.optString("topic"))
            put("date", obj.optString("date"))
        }
        synchronized(filesRegistry) { filesRegistry[id] = context }
    } catch (e: Exception) {
        Log.w("SGO_DETAILS", "Не удалось запомнить файлы задания $id: ${e.message}")
    }
}

/**
 * Загружает подробности заданий.
 *
 * Загрузка идёт в текущем потоке: клиенту нужен готовый кэш — по нему
 * в списке дневника появляются прикреплённые учителем файлы.
 * Неделя — около 30 заданий, это занимает несколько секунд.
 */
internal fun SgoClient.preloadAssignments(ids: List<Int>) {
    val wanted = ids.filter { it > 0 }.distinct()
    if (wanted.isEmpty()) return
    for (id in wanted) {
        try {
            getAssignmentJson(id)
        } catch (e: Exception) {
            Log.w("SGO_DETAILS", "Не удалось загрузить подробности $id: ${e.message}")
        }
    }
}

private fun SgoClient.fetchAssignmentJson(id: Int): String {
    val info = get("student/diary/assigns/$id", mapOf("studentId" to studentId!!))
    val res = JSONObject().apply { put("ok", true); put("id", id) }

    // Пустое значение приходит как JSON null, а иногда — строкой «null».
    // Такой текст показывать нельзя, иначе в интерфейсе висит «null».
    fun cleanText(value: String?): String {
        val text = (value ?: "").trim()
        return if (text.isEmpty() || text.equals("null", true) || text.equals("none", true)) "" else text
    }

    val teachers = JSONArray()
    info.optJSONArray("teachers")?.let { tArr ->
        for (i in 0 until tArr.length()) {
            val name = cleanText(tArr.getJSONObject(i).optString("name"))
            if (name.isNotEmpty()) teachers.put(name)
        }
    }
    res.put("teachers", teachers)

    // Комментарий учителя. В СГО он может лежать в разных полях.
    val details = JSONArray()
    val detailTexts = ArrayList<String>()
    for (key in listOf("description", "problemName", "activityName", "comment")) {
        if (!info.has(key) || info.isNull(key)) continue
        // Учитель пишет описание HTML — убираем теги, ссылки собираем отдельно.
        val text = plainText(cleanText(info.optString(key)))
        if (text.isNotEmpty() && !detailTexts.contains(text)) detailTexts.add(text)
    }
    for (text in detailTexts) details.put(text)
    res.put("details", details)

    // Прикреплённые файлы: имя и адрес для открытия.
    val files = JSONArray()
    info.optJSONArray("attachments")?.let { fArr ->
        for (i in 0 until fArr.length()) {
            val obj = fArr.getJSONObject(i)
            val name = cleanText(obj.optString("originalFileName").ifEmpty { obj.optString("name") })
            var guid = cleanText(obj.optString("attachmentGuid").ifEmpty { obj.optString("guid") })
            // Идентификатор файла — длинный GUID; короткие значения не годятся.
            if (guid.length < 20) guid = ""
            if (name.isEmpty() && guid.isEmpty()) continue
            files.put(JSONObject().apply {
                put("name", name.ifEmpty { "Файл" })
                put("url", if (guid.isEmpty()) "" else "/api/attachment/$guid")
            })
        }
    }
    res.put("files", files)

    // Ссылки из задания и из описания учителя.
    res.put("links", extractLinks(
        info.optString("assignmentName"),
        info.optString("description"),
        info.optString("problemName"),
        info.optString("activityName"),
    ))

    // Предмет из группы («9г/Алгебра»).
    val subject = cleanText(info.optJSONObject("subjectGroup")?.optString("name"))
    res.put("subject", subject)

    // Тема задания.
    res.put("topic", cleanText(info.optString("assignmentName")))

    // Дата урока: СГО отдаёт «2026-11-12T00:00:00».
    val rawDate = info.optString("date")
    res.put("date", if (rawDate.length >= 10) rawDate.substring(0, 10) else "")

    // Вес задания (x10, x20, x30).
    res.put("weight", info.optInt("weight", 0))

    // Средний балл класса по этому заданию.
    val average = info.optDouble("averageMark", Double.NaN)
    res.put("averageMark", if (average.isNaN()) JSONObject.NULL else average)

    // Оценки класса: сколько человек получило каждую отметку.
    val markStats = JSONArray()
    info.optJSONArray("markStats")?.let { statsArr ->
        for (i in 0 until statsArr.length()) {
            val stat = statsArr.optJSONObject(i) ?: continue
            if (!stat.has("mark") || !stat.has("count")) continue
            markStats.put(JSONObject().apply {
                put("mark", stat.optString("mark"))
                put("count", stat.optInt("count", 0))
                put("percentage", stat.optInt("percentage", 0))
            })
        }
    }
    res.put("markStats", markStats)

    return res.toString()
}