package com.example.sgodiary

import android.content.Context
import android.util.Base64
import android.util.Log
import fi.iki.elonen.NanoHTTPD
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class SgoServer(private val context: Context) : NanoHTTPD(8080) {
    private val client = SgoClient()
    private val prefs = context.getSharedPreferences("SgoDiaryPrefs", Context.MODE_PRIVATE)
    private val autoLoginDone = CountDownLatch(1)

    init {
        val savedLogin = prefs.getString("login", null)
        val savedPass = prefs.getString("pass", null)
        val savedSchool = prefs.getString("school", "1244")

        if (savedLogin != null && savedPass != null) {
            Thread {
                try {
                    Log.i("SGO_SERVER", "Автовход в СГО...")
                    client.login(savedLogin, savedPass, savedSchool!!)
                } finally {
                    autoLoginDone.countDown()
                }
            }.start()
        } else {
            autoLoginDone.countDown()
        }
    }

    private fun relogin(): Boolean {
        val savedLogin = prefs.getString("login", null) ?: return false
        val savedPass = prefs.getString("pass", null) ?: return false
        val savedSchool = prefs.getString("school", "1244") ?: "1244"
        val ok = client.login(savedLogin, savedPass, savedSchool)
        Log.i("SGO_SERVER", "Повторный вход: $ok")
        return ok
    }

    @Synchronized
    private fun checkAuth(): Boolean {
        if (!client.isLoggedIn()) {
            try {
                autoLoginDone.await(25, TimeUnit.SECONDS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        if (!client.isLoggedIn() || client.isTokenExpired()) {
            relogin()
        }
        return client.isLoggedIn() && !client.isTokenExpired()
    }

    private inline fun <T> retryOnAuth(block: () -> T): T {
        return try {
            block()
        } catch (e: AuthExpiredException) {
            Log.i("SGO_SERVER", "Сессия истекла во время запроса, повторный вход")
            if (!relogin()) throw e
            block()
        }
    }

    // --- Картинка главного экрана ---
    private fun homeImageFile(): File = File(context.filesDir, "home_image.bin")

    private fun homeImageMimeFile(): File = File(context.filesDir, "home_image.mime")

    private fun homeImageMime(): String = try {
        homeImageMimeFile().readText().trim().ifEmpty { "image/jpeg" }
    } catch (e: Exception) {
        "image/jpeg"
    }

    private fun homeImageInfo(): JSONObject {
        val file = homeImageFile()
        if (!file.exists()) {
            return JSONObject().put("has", false).put("mime", "").put("updated", "").put("size", 0)
        }
        val updated = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.getDefault())
            .format(Date(file.lastModified()))
        return JSONObject().put("has", true).put("mime", homeImageMime())
            .put("updated", updated).put("size", file.length())
    }

    /** Тело POST-запроса строкой (пустая строка, если тела нет). */
    private fun readPostBody(session: IHTTPSession): String {
        return try {
            val contentLength = session.headers["content-length"]?.toIntOrNull() ?: 0
            if (contentLength <= 0) return ""
            val buffer = ByteArray(contentLength)
            var readTotal = 0
            while (readTotal < contentLength) {
                val n = session.inputStream.read(buffer, readTotal, contentLength - readTotal)
                if (n <= 0) break
                readTotal += n
            }
            String(buffer, 0, readTotal, Charsets.UTF_8)
        } catch (e: Exception) {
            ""
        }
    }

    /** Тело POST-запроса как JSON (пустой объект, если разобрать не удалось). */
    private fun readPostJson(session: IHTTPSession): JSONObject {
        val body = readPostBody(session)
        if (body.isBlank()) return JSONObject()
        return try {
            JSONObject(body)
        } catch (e: Exception) {
            JSONObject()
        }
    }

    override fun serve(session: IHTTPSession): Response {
        val uri = session.uri
        val method = session.method

        // Log.i (не Log.d) — чтобы запросы были видны в стандартном фильтре logcat.
        Log.i("SGO_SERVER", "Запрос: $method $uri params=${session.parameters}")

        if (uri.startsWith("/api/")) {
            if (uri == "/api/refresh" && method == Method.POST) {
                client.reset()
                relogin()
                // Перепроверяем текущую неделю в фоне: учитель мог изменить
                // описание или добавить вложение. Найденные файлы при этом
                // не стираются, а полную перепроверку всех недель делает
                // кнопка «Обновить» во вкладке «Файлы».
                client.startFilesScan(refresh = true, weekOnly = true) { relogin() }
                return newFixedLengthResponse(Response.Status.OK, "application/json", "{\"ok\":true}")
            }

            if (uri == "/api/check_auth") {
                val school = prefs.getString("school", "") ?: ""
                return newFixedLengthResponse(Response.Status.OK, "application/json",
                    "{\"ok\":true, \"authenticated\":${checkAuth()}, \"school\":\"$school\"}")
            }

            if (uri == "/api/logout" && method == Method.POST) {
                prefs.edit().remove("login").remove("pass").remove("school").commit()
                client.reset()
                // Найденные файлы — тоже данные учётной записи: удаляем.
                client.clearFiles()
                Log.i("SGO_SERVER", "Пользователь вышел из аккаунта")
                return newFixedLengthResponse(Response.Status.OK, "application/json", "{\"ok\":true}")
            }

            if (uri == "/api/login" && method == Method.POST) {
                try {
                    val contentLength = session.headers["content-length"]?.toIntOrNull() ?: 0
                    val buffer = ByteArray(contentLength)
                    var readTotal = 0
                    while (readTotal < contentLength) {
                        val n = session.inputStream.read(buffer, readTotal, contentLength - readTotal)
                        if (n <= 0) break
                        readTotal += n
                    }
                    val postData = String(buffer, 0, readTotal, Charsets.UTF_8)

                    val json = JSONObject(postData)
                    val loginStr = json.getString("login")
                    val passStr = json.getString("pass")
                    val schoolStr = json.optString("school", "1244")

                    val success = client.login(loginStr, passStr, schoolStr)

                    if (success) {
                        prefs.edit()
                            .putString("login", loginStr)
                            .putString("pass", passStr)
                            .putString("school", schoolStr)
                            .apply()
                        return newFixedLengthResponse(Response.Status.OK, "application/json", "{\"ok\":true}")
                    } else {
                        val fail = JSONObject().apply {
                            put("ok", false)
                            put("error", "Неверный логин или пароль")
                            put("login", loginStr)
                            put("passLen", passStr.length)
                        }
                        return newFixedLengthResponse(Response.Status.UNAUTHORIZED, "application/json", fail.toString())
                    }
                } catch (e: Exception) {
                    return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "application/json",
                        "{\"ok\":false, \"error\":\"Ошибка сервера: ${e.message}\"}")
                }
            }

            // --- Картинка главного экрана: файл в папке приложения ---
            if (uri == "/api/home-image/info") {
                val info = homeImageInfo()
                info.put("ok", true)
                return newFixedLengthResponse(Response.Status.OK, "application/json", info.toString())
            }
            if (uri == "/api/home-image") {
                when (method) {
                    Method.GET -> {
                        val file = homeImageFile()
                        if (!file.exists()) {
                            return newFixedLengthResponse(Response.Status.NOT_FOUND, "application/json",
                                "{\"ok\":false, \"error\":\"Картинка не найдена\"}")
                        }
                        val bytes = file.readBytes()
                        return newFixedLengthResponse(
                            Response.Status.OK, homeImageMime(),
                            ByteArrayInputStream(bytes), bytes.size.toLong())
                    }
                    Method.POST -> {
                        try {
                            val contentLength = session.headers["content-length"]?.toIntOrNull() ?: 0
                            if (contentLength <= 0 || contentLength > HOME_IMAGE_MAX_BYTES * 2) {
                                return newFixedLengthResponse(Response.Status.BAD_REQUEST, "application/json",
                                    "{\"ok\":false, \"error\":\"Файл слишком большой\"}")
                            }
                            val buffer = ByteArray(contentLength)
                            var readTotal = 0
                            while (readTotal < contentLength) {
                                val n = session.inputStream.read(buffer, readTotal, contentLength - readTotal)
                                if (n <= 0) break
                                readTotal += n
                            }
                            val json = JSONObject(String(buffer, 0, readTotal, Charsets.UTF_8))
                            val dataUrl = json.optString("data", "")
                            val match = Regex("^data:(image/[a-zA-Z0-9.+-]+);base64,(.+)$",
                                RegexOption.DOT_MATCHES_ALL).find(dataUrl)
                            if (match == null) {
                                return newFixedLengthResponse(Response.Status.BAD_REQUEST, "application/json",
                                    "{\"ok\":false, \"error\":\"Не удалось распознать изображение\"}")
                            }
                            val mime = match.groupValues[1].lowercase()
                            val bytes = Base64.decode(
                                match.groupValues[2].replace(Regex("\\s+"), ""), Base64.DEFAULT)
                            if (bytes.isEmpty() || bytes.size > HOME_IMAGE_MAX_BYTES) {
                                return newFixedLengthResponse(Response.Status.BAD_REQUEST, "application/json",
                                    "{\"ok\":false, \"error\":\"Файл слишком большой\"}")
                            }
                            homeImageFile().writeBytes(bytes)
                            homeImageMimeFile().writeText(mime)
                            val info = homeImageInfo()
                            info.put("ok", true)
                            return newFixedLengthResponse(Response.Status.OK, "application/json", info.toString())
                        } catch (e: Exception) {
                            Log.w("SGO_SERVER", "Не удалось сохранить картинку", e)
                            return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "application/json",
                                JSONObject().put("ok", false)
                                    .put("error", e.message ?: "Ошибка сохранения").toString())
                        }
                    }
                    Method.DELETE -> {
                        try {
                            homeImageFile().delete()
                            homeImageMimeFile().delete()
                        } catch (e: Exception) {
                            Log.w("SGO_SERVER", "Не удалось удалить картинку", e)
                        }
                        val info = homeImageInfo()
                        info.put("ok", true)
                        return newFixedLengthResponse(Response.Status.OK, "application/json", info.toString())
                    }
                    else -> Unit
                }
            }

            if (!checkAuth()) {
                return newFixedLengthResponse(Response.Status.UNAUTHORIZED, "application/json",
                    "{\"ok\":false, \"error\":\"Не авторизован\"}")
            }

            val query = session.parameters
            val weekStart = query["week"]?.firstOrNull()
            val termId = query["term"]?.firstOrNull()
            val mode = query["mode"]?.firstOrNull() ?: "current"
            // refresh=1 — читать неделю заново, а не отдавать предзагруженную копию.
            val refreshRaw = query["refresh"]?.firstOrNull()?.lowercase()
            val forceDiary = refreshRaw == "1" || refreshRaw == "true" || refreshRaw == "yes"

            // Сведения о сборке — для служебного режима в настройках.
            if (uri == "/api/about") {
                val about = JSONObject().apply {
                    put("ok", true)
                    put("version", APP_VERSION)
                    put("build", APP_BUILD)
                    put("platform", "android")
                    put("dataDir", context.applicationInfo.dataDir)
                    put("school", prefs.getString("school", "") ?: "")
                }
                return newFixedLengthResponse(Response.Status.OK, "application/json", about.toString())
            }

            // --- Файлы заданий: список, сканирование, открытие и сохранение ---
            if (uri == "/api/files") {
                val files = client.knownFiles()
                val payload = JSONObject().apply {
                    put("ok", true)
                    put("files", files)
                    put("count", files.length())
                    put("pending", client.pendingAssignmentIds().size)
                    put("scan", JSONObject().apply {
                        put("running", FilesScan.running)
                        put("done", FilesScan.done)
                        put("total", FilesScan.total)
                        put("found", files.length())
                        put("mode", FilesScan.mode)
                        put("error", FilesScan.error)
                    })
                }
                return newFixedLengthResponse(Response.Status.OK, "application/json", payload.toString())
            }

            if (uri == "/api/files/scan" && method == Method.POST) {
                // Фоновое сканирование: отвечаем сразу, результат смотрим в /api/files.
                val started = client.startFilesScan { relogin() }
                val payload = JSONObject().apply {
                    put("ok", true)
                    put("started", started)
                    put("scan", JSONObject().apply {
                        put("running", FilesScan.running)
                        put("done", FilesScan.done)
                        put("total", FilesScan.total)
                        put("found", client.knownFiles().length())
                        put("mode", FilesScan.mode)
                        put("error", FilesScan.error)
                    })
                }
                return newFixedLengthResponse(Response.Status.OK, "application/json", payload.toString())
            }

            if (uri == "/api/files/refresh" && method == Method.POST) {
                // Перепроверка заданий: ловим новые вложения и правки учителя.
                val started = client.startFilesScan(refresh = true) { relogin() }
                val payload = JSONObject().apply {
                    put("ok", true)
                    put("started", started)
                    put("scan", JSONObject().apply {
                        put("running", FilesScan.running)
                        put("done", FilesScan.done)
                        put("total", FilesScan.total)
                        put("found", client.knownFiles().length())
                        put("mode", FilesScan.mode)
                        put("error", FilesScan.error)
                    })
                }
                return newFixedLengthResponse(Response.Status.OK, "application/json", payload.toString())
            }

            if (uri == "/api/files/open" && method == Method.POST) {
                val json = readPostJson(session)
                val guid = json.optString("guid", "")
                val name = json.optString("name", "file")
                if (guid.length < 20) {
                    return newFixedLengthResponse(Response.Status.BAD_REQUEST, "application/json",
                        "{\"ok\":false, \"error\":\"Некорректный идентификатор файла\"}")
                }
                val ok = openAttachmentInBrowser(context, guid, name)
                return newFixedLengthResponse(Response.Status.OK, "application/json",
                    JSONObject().put("ok", ok).toString())
            }

            if (uri == "/api/files/open-folder" && method == Method.POST) {
                // На Android папку «Загрузки» открывает сам файловый менеджер.
                val payload = JSONObject().apply {
                    put("ok", false)
                    put("folder", "Загрузки/Дневник")
                    put("error", "На Android папку открывает файловый менеджер")
                }
                return newFixedLengthResponse(Response.Status.OK, "application/json", payload.toString())
            }

            // Сохранение файла на диск: /api/attachment/{guid}/save
            if (uri.startsWith("/api/attachment/") && uri.endsWith("/save")) {
                val guid = uri.removePrefix("/api/attachment/").removeSuffix("/save")
                if (guid.length < 20) {
                    return newFixedLengthResponse(Response.Status.NOT_FOUND, "application/json",
                        "{\"ok\":false, \"error\":\"Некорректный идентификатор файла\"}")
                }
                val json = readPostJson(session)
                val name = json.optString("name", "").ifEmpty {
                    query["name"]?.firstOrNull() ?: "file"
                }
                return try {
                    val (bytes, contentType) = retryOnAuth { client.downloadAttachment(guid) }
                    val (path, folder) = saveAttachmentToDownloads(context, bytes, name)
                    val payload = JSONObject().apply {
                        put("ok", true)
                        put("name", safeFileName(name))
                        put("path", path)
                        put("folder", folder)
                        put("size", bytes.size)
                        put("contentType", contentType)
                    }
                    newFixedLengthResponse(Response.Status.OK, "application/json", payload.toString())
                } catch (e: Exception) {
                    Log.w("SGO_SERVER", "Не удалось сохранить файл: ${e.message}", e)
                    newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "application/json",
                        JSONObject().put("ok", false)
                            .put("error", e.message ?: "Не удалось сохранить файл").toString())
                }
            }

            // Файл, прикреплённый к заданию: отдаём браузеру как есть.
            if (uri.startsWith("/api/attachment/")) {
                val guid = uri.substringAfterLast("/")
                if (guid.length < 20) {
                    return newFixedLengthResponse(
                        Response.Status.NOT_FOUND, "application/json", "{\"ok\":false}"
                    )
                }
                return try {
                    val (bytes, contentType) = retryOnAuth { client.downloadAttachment(guid) }
                    val name = query["name"]?.firstOrNull() ?: ""
                    val response = newFixedLengthResponse(
                        Response.Status.OK, contentType,
                        ByteArrayInputStream(bytes), bytes.size.toLong()
                    )
                    // Имя файла — в UTF-8, латинский запасной вариант рядом.
                    response.addHeader("Content-Disposition", contentDisposition(name))
                    response
                } catch (e: Exception) {
                    Log.w("SGO_SERVER", "Не удалось получить файл: ${e.message}", e)
                    newFixedLengthResponse(
                        Response.Status.INTERNAL_ERROR,
                        "application/json",
                        JSONObject().put("ok", false).put("error", e.message ?: "Ошибка").toString()
                    )
                }
            }

            val payload: String? = try {
                retryOnAuth {
                    when {
                        uri.startsWith("/api/quick") -> client.getQuickJson()
                        uri.startsWith("/api/diary/preload") -> {
                            // Предзагрузка соседних недель: отвечаем сразу,
                            // сами данные клиент кладёт в кэш в фоне.
                            val weeks = query["weeks"]?.firstOrNull()?.toIntOrNull() ?: 2
                            client.preloadDiary(weeks.coerceIn(1, 4))
                            JSONObject().put("ok", true).put("started", true).toString()
                        }
                        uri.startsWith("/api/diary") -> client.getDiaryJson(weekStart, forceDiary)
                        uri.startsWith("/api/schedule") -> client.getScheduleJson(weekStart)
                        uri.startsWith("/api/results") -> client.getResultsJson(termId, mode)
                        uri.startsWith("/api/grades") -> client.getGradesJson(termId)
                        uri.startsWith("/api/terms") -> client.getTermsJson()
                        uri.startsWith("/api/assignment/preload") -> {
                            // Заранее грузим подробности заданий — отвечаем сразу.
                            val ids = query["ids"]?.firstOrNull()
                                ?.split(",")
                                ?.mapNotNull { it.trim().toIntOrNull() }
                                ?: emptyList()
                            client.preloadAssignments(ids)
                            JSONObject().put("ok", true)
                                .put("started", ids.isNotEmpty())
                                .put("count", ids.size)
                                .toString()
                        }
                        uri.startsWith("/api/assignment/") -> {
                            val id = uri.substringAfterLast("/").toIntOrNull() ?: 0
                            // refresh=1 — перечитать задание у СГО: учитель мог
                            // изменить описание или добавить вложение.
                            val raw = query["refresh"]?.firstOrNull()?.trim()?.lowercase()
                            val force = raw == "1" || raw == "true" || raw == "yes"
                            client.getAssignmentJson(id, force)
                        }
                        else -> null
                    }
                }
            } catch (e: AuthExpiredException) {
                return newFixedLengthResponse(Response.Status.UNAUTHORIZED, "application/json",
                    "{\"ok\":false, \"error\":\"Сессия истекла, войдите заново\"}")
            } catch (e: Exception) {
                Log.w("SGO_SERVER", "Ошибка запроса $uri: ${e.message}", e)
                return newFixedLengthResponse(
                    Response.Status.INTERNAL_ERROR,
                    "application/json",
                    JSONObject().put("ok", false).put("error", e.message ?: "Ошибка сервера").toString()
                )
            }

            if (payload == null) {
                return newFixedLengthResponse(Response.Status.NOT_FOUND, "application/json", "{\"ok\":false}")
            }
            Log.i("SGO_SERVER", "Ответ $uri: ${payload.length} байт")
            return newFixedLengthResponse(Response.Status.OK, "application/json", payload)
        }

        val path = if (uri == "/") "/index.html" else uri
        return try {
            val inputStream = context.assets.open("web$path")
            val mime = when {
                path.endsWith(".js") -> "application/javascript"
                path.endsWith(".css") -> "text/css"
                path.endsWith(".json") -> "application/json"
                else -> "text/html"
            }
            newChunkedResponse(Response.Status.OK, mime, inputStream)
        } catch (e: IOException) {
            newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "Файл не найден: $path")
        }
    }
}