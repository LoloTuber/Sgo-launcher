package com.example.sgodiary

import android.util.Base64
import android.util.Log
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.nio.charset.Charset
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

class SimpleCookieJar : CookieJar {
    private val cookieStore = mutableMapOf<String, List<Cookie>>()
    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) { cookieStore[url.host] = cookies }
    override fun loadForRequest(url: HttpUrl): List<Cookie> = cookieStore[url.host] ?: emptyList()
}

class AuthExpiredException : Exception("AUTH_EXPIRED")

/**
 * Транспорт для СГО. Все бизнес-методы (getGradesJson, getTermsJson, parseReportHtml
 * и т.д.) живут в отдельных файлах как extension-функции:
 *   SgoDiary.kt        — getQuickJson, getDiaryJson, getScheduleJson, getHomeworkForTomorrow
 *   SgoGrades.kt       — getGradesJson, getGradesJsonFallback
 *   SgoResults.kt      — getResultsJson
 *   SgoTerms.kt        — getTermsJson (с фильтром «только до текущего»)
 *   SgoReports.kt      — getStudentTotalHtml, parseReportHtml
 *   SgoWeights.kt      — fetchWeightEntries, takeMarkWeight, enrichGradesWithWeights
 *   SgoAssignments.kt  — getAssignmentJson
 *   SgoUtils.kt        — константы, round2, нормализация
 *
 * Здесь — только login, HTTP-обвязка, токен и кэш весов.
 */
class SgoClient {
    private val cookieJar = SimpleCookieJar()

    // Логирования HTTP здесь нет намеренно. Логгер OkHttp писал бы в logcat
    // тела ответов, заголовок Set-Cookie с сессионной cookie СГО и токен
    // доступа — то есть учётные данные школьного портала. Для отладки
    // запросов логгер можно временно вернуть локально, но в сборку,
    // которую получает пользователь, он попадать не должен.

    internal val client = OkHttpClient.Builder()
        .cookieJar(cookieJar)
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    internal val wsClient = OkHttpClient.Builder()
        .cookieJar(cookieJar)
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    internal val baseUrl = "https://sgo.volganet.ru/webapi/"

    internal var token: String? = null
    internal var tokenExpiresAt: Long = 0
    internal var studentId: String? = null
    internal var yearId: String? = null
    internal var studentName: String = ""
    internal var termName: String = ""
    internal var termStart: String = ""
    internal var termEnd: String = ""
    internal var currentTermId: String = ""
    internal var organizationName: String = ""

    // Каникулярные блоки (начало, конец) из дашборда — нужны, чтобы
    // восстановить границы прошлых учебных периодов.
    internal var vacationRanges: List<Pair<String, String>> = emptyList()

    // Кэш весов оценок: заполняется в SgoWeights.kt, читается оттуда же.
    internal val weightsCache = mutableMapOf<String, List<WeightEntry>>()

    // Кэш дневника по неделям (weekStart -> время и JSON).
    // Нужен, чтобы предзагруженные недели открывались мгновенно.
    internal val diaryCache = mutableMapOf<String, Pair<Long, String>>()

    // Кэш тяжёлых ответов (успеваемость, периоды) по ключу запроса.
    // Сборка успеваемости за термин — это десятки запросов к СГО,
    // поэтому повторный заход на вкладку не должен снова тянуть сеть.
    internal val jsonCache = mutableMapOf<String, Pair<Long, String>>()

    // Кэш подробностей заданий: по клику на оценку подробности открываются
    // сразу, без повторного запроса в СГО.
    internal val detailsCache = mutableMapOf<Int, Pair<Long, String>>()

    // Прикреплённые файлы заданий (id → список файлов). Нужны, чтобы
    // вложения учителя были видны прямо в списке дневника.
    internal val attachmentFiles = mutableMapOf<Int, JSONArray>()

    // Реестр найденных файлов заданий (id → файлы и контекст).
    // Живёт отдельно от кэша подробностей: кэш протухает через полчаса,
    // а найденные вложения учителя должны оставаться в списке до следующей
    // перепроверки. Заодно сюда попадают обновления: список заменяется целиком.
    internal val filesRegistry = mutableMapOf<Int, JSONObject>()

    // Время последнего принудительного перечитывания недели дневника:
    // нужно, чтобы «След. неделя» не превращалась в частые запросы.
    internal val diaryForcedAt = mutableMapOf<String, Long>()

    // Кэш границ учебных периодов: id → (начало, конец).
    internal val termPeriodsCache =
        mutableMapOf<String, Pair<Long, Map<String, Pair<String, String>>>>()

    fun isLoggedIn() = token != null

    fun reset() {
        token = null
        tokenExpiresAt = 0
        synchronized(weightsCache) { weightsCache.clear() }
        synchronized(diaryCache) { diaryCache.clear() }
        synchronized(jsonCache) { jsonCache.clear() }
        synchronized(detailsCache) { detailsCache.clear() }
        synchronized(diaryForcedAt) { diaryForcedAt.clear() }
        synchronized(termPeriodsCache) { termPeriodsCache.clear() }
        // Найденные файлы не трогаем: обычное обновление не должно
        // стирать список вкладки «Файлы». Выход из аккаунта чистит его отдельно.
    }

    /** Очищает найденные файлы — например, при выходе из аккаунта. */
    fun clearFiles() {
        synchronized(attachmentFiles) { attachmentFiles.clear() }
        synchronized(filesRegistry) { filesRegistry.clear() }
    }

    fun isTokenExpired(): Boolean {
        if (token == null) return true
        return tokenExpiresAt > 0 && System.currentTimeMillis() / 1000 >= tokenExpiresAt - 60
    }

    private fun parseTokenExpiry(jwt: String): Long {
        return try {
            val payload = jwt.split(".").getOrNull(1) ?: return 0
            val bytes = Base64.decode(payload, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
            JSONObject(String(bytes, Charsets.UTF_8)).optLong("exp", 0)
        } catch (e: Exception) {
            0
        }
    }

    internal fun getBuilder(url: String): Request.Builder {
        return Request.Builder()
            .url(url)
            .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64)")
            .header("Referer", "https://sgo.volganet.ru/")
            .header("Accept", "application/json, text/plain, */*")
    }

    private fun toHex(bytes: ByteArray): String {
        val hexChars = "0123456789abcdef"
        val result = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val i = b.toInt() and 0xff
            result.append(hexChars[i ushr 4]).append(hexChars[i and 0x0f])
        }
        return result.toString()
    }

    @Synchronized
    fun login(loginStr: String, passStr: String, schoolId: String = "1244"): Boolean {
        try {
            client.newCall(getBuilder(baseUrl + "logindata").build()).execute().close()
            val metaReq = getBuilder(baseUrl + "auth/getdata")
                .post("".toRequestBody("text/plain".toMediaType())).build()
            val metaRes = client.newCall(metaReq).execute()
            val metaBody = metaRes.body?.string() ?: "{}"
            val metaJson = JSONObject(metaBody)
            val salt = metaJson.optString("salt")
            Log.i("SGO_LOGIN", "getdata: http=${metaRes.code}")
            if (salt.isEmpty()) return false

            val md5 = MessageDigest.getInstance("MD5")
            val pw2 = toHex(md5.digest(passStr.toByteArray(Charset.forName("windows-1251"))))
            val finalPw2 = toHex(md5.digest((salt + pw2).toByteArray(Charsets.UTF_8)))
            val pw = finalPw2.substring(0, passStr.length)

            val formBuilder = FormBody.Builder()
                .add("loginType", "1").add("scid", schoolId)
                .add("un", loginStr).add("pw", pw).add("pw2", finalPw2)

            val keys = metaJson.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                if (key != "salt") formBuilder.add(key, metaJson.optString(key))
            }

            Log.i("SGO_LOGIN", "Форма входа отправлена")
            val loginRes = client.newCall(getBuilder(baseUrl + "login").post(formBuilder.build()).build()).execute()
            val loginBody = loginRes.body?.string() ?: ""
            Log.i("SGO_LOGIN", "Ответ от СГО: http=${loginRes.code}")

            val loginJson = JSONObject(loginBody)
            val at = loginJson.optString("at")
            if (at.isEmpty()) return false
            token = at
            val jwt = loginJson.optString("accessToken")
            tokenExpiresAt = if (jwt.isNotEmpty()) parseTokenExpiry(jwt) else 0
            Log.i("SGO_LOGIN", "Токен получен, истекает через ${tokenExpiresAt - System.currentTimeMillis() / 1000} c")

            val initData = get("student/diary/init")
            val students = initData.optJSONArray("students") ?: JSONArray()
            if (students.length() == 0) return false

            val currentIdx = initData.optInt("currentStudentId", 0)
            val student = students.getJSONObject(if (currentIdx < students.length()) currentIdx else 0)
            studentId = student.optString("studentId")
            studentName = student.optString("nickName", student.optString("fullName", "Ученик"))

            val yearData = get("years/current", mapOf("studentId" to studentId!!))
            yearId = yearData.optString("id")

            val contextObj = get("context")
            organizationName = contextObj.optString("organizationName")

            val dash = get("student-diary/dashboard", mapOf("studentId" to studentId!!, "version" to "2"))
            termName = dash.optString("termName")
            termStart = dash.optString("termStartDate")
            termEnd = dash.optString("termEndDate")
            currentTermId = dash.optString("termId")

            // Каникулы — по ним восстанавливаются границы прошлых периодов.
            val vacations = dash.optJSONArray("vacations") ?: JSONArray()
            val ranges = mutableListOf<Pair<String, String>>()
            for (i in 0 until vacations.length()) {
                val item = vacations.optJSONObject(i) ?: continue
                val from = item.optString("startDate")
                val to = item.optString("endDate")
                if (from.isNotEmpty() && to.isNotEmpty()) ranges.add(from to to)
            }
            vacationRanges = ranges

            return true
        } catch (e: Exception) {
            Log.e("SGO", "Ошибка login", e)
            return false
        }
    }

    internal fun get(path: String, params: Map<String, String>? = null): JSONObject {
        val urlBuilder = (baseUrl + path).toHttpUrlOrNull()?.newBuilder()
        if (params != null && urlBuilder != null) {
            for ((k, v) in params) urlBuilder.addQueryParameter(k, v)
        }
        val req = getBuilder(urlBuilder!!.build().toString()).header("at", token ?: "").build()
        val res = client.newCall(req).execute()
        if (res.code == 401 || res.code == 403) {
            res.close()
            token = null
            tokenExpiresAt = 0
            Log.i("SGO_LOGIN", "Сессия истекла (HTTP ${res.code}) для $path")
            throw AuthExpiredException()
        }
        return try { JSONObject(res.body?.string() ?: "{}") } catch (e: Exception) { JSONObject() }
    }

    /**
     * Скачивает файл, прикреплённый к заданию.
     * Возвращает байты и тип содержимого — приложение отдаёт их браузеру.
     */
    internal fun downloadAttachment(guid: String): Pair<ByteArray, String> {
        val url = (baseUrl + "attachments/$guid").toHttpUrlOrNull()
            ?: throw IllegalArgumentException("Некорректный адрес файла")
        val req = getBuilder(url.toString()).header("at", token ?: "").build()
        val res = client.newCall(req).execute()
        if (res.code == 401 || res.code == 403) {
            res.close()
            token = null
            tokenExpiresAt = 0
            throw AuthExpiredException()
        }
        if (!res.isSuccessful) {
            val code = res.code
            res.close()
            throw IllegalStateException("СГО вернул HTTP $code")
        }
        val bytes = res.body?.bytes() ?: ByteArray(0)
        val type = res.header("Content-Type") ?: "application/octet-stream"
        return bytes to type
    }
}