package com.example.sgodiary

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.roundToInt

// ---------- Константы ----------
/** Сколько живёт кэш дневника по неделям (мс). */
internal const val DIARY_CACHE_TTL = 10 * 60 * 1000L

/** Сколько живёт кэш тяжёлых ответов — успеваемость, периоды (мс). */
internal const val DATA_CACHE_TTL = 10 * 60 * 1000L

/** Сколько живёт кэш подробностей заданий (мс). */
internal const val DETAILS_CACHE_TTL = 30 * 60 * 1000L

/** Пауза между принудительными перечитываниями одной недели дневника (мс). */
internal const val FORCE_DIARY_COOLDOWN = 60 * 1000L

/** Сколько живёт кэш границ учебных периодов (мс). */
internal const val TERM_PERIODS_CACHE_TTL = 30 * 60 * 1000L

/** Максимальный размер картинки главного экрана (байт). */
internal const val HOME_IMAGE_MAX_BYTES = 12 * 1024 * 1024

/** Версия приложения: показывается в служебном режиме. */
internal const val APP_VERSION = "1.4.1"
internal const val APP_BUILD = "2026-11-25"

internal val WEEKDAYS = arrayOf(
    "воскресенье", "понедельник", "вторник", "среда",
    "четверг", "пятница", "суббота"
)

internal val MONTHS = arrayOf(
    "января", "февраля", "марта", "апреля", "мая", "июня",
    "июля", "августа", "сентября", "октября", "ноября", "декабря"
)

internal val MONTHS_MAP = mapOf(
    "январь" to 1, "февраль" to 2, "март" to 3, "апрель" to 4, "май" to 5, "июнь" to 6,
    "июль" to 7, "август" to 8, "сентябрь" to 9, "октябрь" to 10, "ноябрь" to 11, "декабрь" to 12
)

internal val ATTENDANCE_CODES = mapOf(
    "Н" to "не был",
    "НП" to "пропуск по неуважительной причине",
    "УП" to "пропуск по уважительной причине",
    "Б" to "пропустил по болезни",
    "ОТ" to "отсутствовал",
    "ОП" to "опоздал",
    "ОСВ" to "освобождён от посещения"
)

internal val NOT_ABSENCE_CODES = setOf("ОСВ", "ОП")

// «Точка»/прочерк — долг (невыставленная оценка). В расчётах среднего
// учитывается как «2» с весом задания — так же, как в веб-интерфейсе.
internal const val DOT_MARK = "."
internal const val DASH_MARK = "-"
internal const val DEBT_MARK_VALUE = 2.0

// ---------- Data-классы весов ----------
internal data class MarkWeight(val weight: Int, val id: Int, val type: String)
internal data class WeightEntry(
    val subject: String,
    val date: String,
    val value: String,
    val info: MarkWeight
)

// ---------- Утилиты ----------
internal fun round2(value: Double): Double = (value * 100.0).roundToInt() / 100.0

internal fun normalizeSubjectName(name: String): String =
    name.lowercase(Locale.getDefault())
        .replace('ё', 'е')
        .replace(Regex("\\s+"), " ")
        .trim()

/** "5", "5.0", "5,0" -> "5" — единый вид для сопоставления. */
internal fun normalizeMarkValue(value: String): String {
    val normalized = value.trim().replace(',', '.')
    val number = normalized.toDoubleOrNull() ?: return normalized
    return if (number % 1.0 == 0.0) number.toInt().toString() else normalized
}

/**
 * Числовое значение отметки для расчётов.
 * Долг («.»/«-») считается как «2», пустое или нечисловое — null.
 */
internal fun markNumber(value: String?): Double? {
    val text = (value ?: "").trim()
    if (text.isEmpty()) return null
    if (text == DOT_MARK || text == DASH_MARK) return DEBT_MARK_VALUE
    val number = text.replace(',', '.').toDoubleOrNull() ?: return null
    return if (number > 0) number else null
}

internal fun weightKey(subject: String, date: String, value: String) = "$subject|$date|$value"

// ---------- Ссылки в заданиях ----------

private val ANCHOR_RE = Regex(
    "<a\\s[^>]*href\\s*=\\s*[\"']?([^\"'\\s>]+)[\"']?[^>]*>(.*?)</a>",
    setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
)
private val URL_RE = Regex("https?://[^\\s<>\"']+", RegexOption.IGNORE_CASE)
private val TAG_RE = Regex("<[^>]+>")

/** Убирает HTML-теги и лишние пробелы — так же, как в ПК-версии. */
internal fun plainText(value: String?): String {
    var text = (value ?: "").replace(Regex("<\\s*br\\s*/?\\s*>", RegexOption.IGNORE_CASE), "\n")
    text = text.replace(Regex("</\\s*(p|div|li)\\s*>", RegexOption.IGNORE_CASE), "\n")
    text = TAG_RE.replace(text, "")
    text = text.replace("&nbsp;", " ").replace("&amp;", "&")
        .replace("&quot;", "\"").replace("&lt;", "<").replace("&gt;", ">")
        .replace("&#39;", "'")
    return text.trim()
}

/**
 * Находит ссылки в задании: и в HTML-описании учителя, и в самом тексте.
 * Возвращает JSON-массив объектов {url, title}.
 */
internal fun extractLinks(vararg texts: String?): JSONArray {
    val result = JSONArray()
    val seen = LinkedHashSet<String>()
    for (raw in texts) {
        if (raw.isNullOrEmpty()) continue
        ANCHOR_RE.findAll(raw).forEach { match ->
            addLink(result, seen, match.groupValues[1], plainText(match.groupValues[2]))
        }
        URL_RE.findAll(plainText(raw)).forEach { match ->
            val url = match.value.trimEnd('.', ',', ';', ':', '!', '?', ')', '»')
            addLink(result, seen, url, "")
        }
    }
    return result
}

private fun addLink(result: JSONArray, seen: MutableSet<String>, url: String, title: String) {
    val clean = url.trim()
    if (clean.isEmpty()) return
    val lower = clean.lowercase(Locale.getDefault())
    if (!lower.startsWith("http://") && !lower.startsWith("https://")) return
    if (!seen.add(clean)) return
    result.put(JSONObject().apply {
        put("url", clean)
        put("title", title.ifEmpty { clean })
    })
}

/**
 * Заголовок Content-Disposition для скачивания файла.
 *
 * Кириллическое имя нельзя класть в filename без кодирования — часть браузеров
 * его ломает. Поэтому рядом кладём латинский запасной вариант, а настоящее имя
 * передаём по RFC 5987 в UTF-8.
 */
internal fun contentDisposition(name: String?): String {
    val raw = (name ?: "").trim()
    if (raw.isEmpty()) return "attachment; filename=\"file\""
    val dot = raw.lastIndexOf('.')
    val ext = if (dot > 0 && dot < raw.length - 1) raw.substring(dot) else ""
    val safeExt = ext.filter { it.isLetterOrDigit() }.take(10)
    val fallback = "file$safeExt"
    val encoded = try {
        java.net.URLEncoder.encode(raw, "UTF-8").replace("+", "%20")
    } catch (e: Exception) {
        ""
    }
    return if (encoded.isEmpty()) "attachment; filename=\"$fallback\""
    else "attachment; filename=\"$fallback\"; filename*=UTF-8''$encoded"
}