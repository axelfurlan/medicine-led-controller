package com.medicinled.controller

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * Minimal client for LibreLinkUp, the "follower" service of the FreeStyle Libre sensors. It reads the same data the
 * LibreLinkUp app shows: the current glucose value and the graph of the last 12 hours (one point every 15 minutes).
 *
 * The API is not public: it is the one the LibreLinkUp app itself uses, as documented by open-source projects
 * (Nightscout, pylibrelinkup). Abbott can change it at any time, so every failure ends up as a readable message.
 * All calls block: run them off the main thread.
 */
class LibreLinkUp(context: Context) {
    data class Point(val time: Long, val mgdl: Int)

    data class Reading(
        val patientName: String,
        val current: Point?,
        /** 1 = falling fast … 3 = stable … 5 = rising fast; 0 = unknown. */
        val trend: Int,
        val isHigh: Boolean,
        val isLow: Boolean,
        val history: List<Point>,
        val targetLow: Int,
        val targetHigh: Int,
        /** When the current sensor was started (ms), or null if LibreLinkUp does not say. */
        val sensorStart: Long?,
    )

    /** [retryAfterMs] null = do not retry by itself (e.g. wrong password: retrying could lock the account). */
    class LibreException(message: String, val retryAfterMs: Long? = 5 * 60_000L) : Exception(message)

    private class Unauthorized : Exception()

    private data class Identity(val product: String, val version: String, val userAgent: String?)

    private data class Session(val host: String, val token: String, val accountId: String, val expiresAt: Long)

    private class Response(val code: Int, val json: JSONObject?)

    private val prefs = context.applicationContext.getSharedPreferences("librelinkup", Context.MODE_PRIVATE)

    fun clearSession() {
        prefs.edit().clear().apply()
    }

    fun fetch(email: String, password: String): Reading {
        val session = loadSession() ?: login(email, password)
        return try {
            read(session)
        } catch (e: Unauthorized) {
            clearSession()
            try { read(login(email, password)) } catch (e: Unauthorized) {
                throw LibreException("LibreLinkUp ha rifiutato l'accesso ai dati. Riprova più tardi.")
            }
        }
    }

    private fun login(email: String, password: String): Session {
        val body = JSONObject().put("email", email).put("password", password)
        val saved = prefs.getInt("identity", 0).coerceIn(IDENTITIES.indices)
        val order = listOf(saved) + IDENTITIES.indices.filter { it != saved }
        for (index in order) {
            val identity = IDENTITIES[index]
            var host = prefs.getString("host", null) ?: DEFAULT_HOST
            var hops = 0
            while (hops++ <= MAX_REDIRECTS) {
                val r = call(host, "/llu/auth/login", identity, body = body)
                // An outdated app version or product is refused with 403: try the next identity.
                if (r.code == 403) break
                if (r.code == 429 || r.json?.optInt("status") == 429) {
                    throw LibreException("Troppi tentativi di accesso: LibreLinkUp ha bloccato l'account per qualche minuto.", 15 * 60_000L)
                }
                if (r.code == 401) throw LibreException("Email o password LibreLinkUp errate.", null)
                val json = r.json ?: throw LibreException("Risposta non valida da LibreLinkUp (HTTP ${r.code}).")
                val data = json.optJSONObject("data")
                if (data?.optBoolean("redirect") == true) {
                    host = hostFor(data.optString("region"))
                    continue
                }
                when (val status = json.optInt("status", -1)) {
                    0 -> {
                        val token = data?.optJSONObject("authTicket")?.optString("token").orEmpty()
                        val userId = data?.optJSONObject("user")?.optString("id").orEmpty()
                        if (token.isEmpty() || userId.isEmpty()) throw LibreException("Risposta di accesso LibreLinkUp incompleta.")
                        val expires = data?.optJSONObject("authTicket")?.optLong("expires") ?: 0L
                        val session = Session(
                            host, token, sha256(userId),
                            if (expires * 1000 > System.currentTimeMillis()) expires * 1000 else System.currentTimeMillis() + 50 * 60_000L,
                        )
                        saveSession(session, index)
                        return session
                    }
                    2 -> throw LibreException("Email o password LibreLinkUp errate.", null)
                    4 -> throw LibreException(
                        "Apri l'app LibreLinkUp con questo account e conferma i messaggi (nuovi termini d'uso o privacy), poi riprova.",
                        30 * 60_000L,
                    )
                    else -> throw LibreException("Accesso a LibreLinkUp non riuscito (stato $status).")
                }
            }
        }
        throw LibreException("LibreLinkUp ha rifiutato la versione dell'app: serve un aggiornamento di Medicine LED.", null)
    }

    private fun read(session: Session): Reading {
        val identity = IDENTITIES[prefs.getInt("identity", 0).coerceIn(IDENTITIES.indices)]
        val connections = get(session, "/llu/connections", identity).optJSONArray("data") ?: JSONArray()
        if (connections.length() == 0) {
            throw LibreException(
                "Nessun paziente collegato. Nell'app FreeStyle Libre del paziente: Menu > App connesse > LibreLinkUp, " +
                    "invita l'email di questo account, poi accetta l'invito nell'app LibreLinkUp.",
                10 * 60_000L,
            )
        }
        val patientId = connections.getJSONObject(0).optString("patientId")
        val graph = get(session, "/llu/connections/$patientId/graph", identity).optJSONObject("data")
            ?: throw LibreException("Dati della glicemia non disponibili.")
        val connection = graph.optJSONObject("connection") ?: connections.getJSONObject(0)
        val measurement = connection.optJSONObject("glucoseMeasurement") ?: connection.optJSONObject("glucoseItem")

        val history = mutableListOf<Point>()
        val graphData = graph.optJSONArray("graphData") ?: JSONArray()
        for (i in 0 until graphData.length()) parsePoint(graphData.optJSONObject(i))?.let(history::add)

        return Reading(
            patientName = listOf(connection.optString("firstName"), connection.optString("lastName")).filter { it.isNotBlank() }.joinToString(" "),
            current = parsePoint(measurement),
            trend = measurement?.optInt("TrendArrow", 0) ?: 0,
            isHigh = measurement?.optBoolean("isHigh") == true,
            isLow = measurement?.optBoolean("isLow") == true,
            history = history.sortedBy { it.time },
            targetLow = connection.optInt("targetLow", 0).takeIf { it in 40..200 } ?: 70,
            targetHigh = connection.optInt("targetHigh", 0).takeIf { it in 100..400 } ?: 180,
            sensorStart = sensorStart(graph, connection, connections.getJSONObject(0)),
        )
    }

    /** The newest sensor activation ("a", Unix seconds) among the sensors listed in the responses. */
    private fun sensorStart(graph: JSONObject, connection: JSONObject, listed: JSONObject): Long? {
        val sensors = mutableListOf(connection.optJSONObject("sensor"), listed.optJSONObject("sensor"))
        val active = graph.optJSONArray("activeSensors") ?: JSONArray()
        for (i in 0 until active.length()) sensors += active.optJSONObject(i)?.optJSONObject("sensor")
        val now = System.currentTimeMillis()
        return sensors.mapNotNull { it?.optLong("a", 0L)?.times(1000) }
            .filter { it in (now - 60L * 86_400_000L)..(now + 86_400_000L) }
            .maxOrNull()
    }

    private fun get(session: Session, path: String, identity: Identity): JSONObject {
        val r = call(session.host, path, identity, session = session)
        if (r.code == 401) throw Unauthorized()
        if (r.code == 429 || r.json?.optInt("status") == 429) {
            throw LibreException("LibreLinkUp chiede di rallentare: nuovo tentativo tra qualche minuto.", 5 * 60_000L)
        }
        val json = r.json
        if (r.code !in 200..299 || json == null) throw LibreException("LibreLinkUp non risponde (HTTP ${r.code}).")
        if (json.optInt("status", 0) != 0) throw Unauthorized()
        return json
    }

    private fun call(host: String, path: String, identity: Identity, body: JSONObject? = null, session: Session? = null): Response {
        val conn = try {
            URL("https://$host$path").openConnection() as HttpURLConnection
        } catch (e: Exception) {
            throw LibreException("Indirizzo LibreLinkUp non valido.")
        }
        try {
            conn.connectTimeout = 15_000
            conn.readTimeout = 20_000
            conn.requestMethod = if (body != null) "POST" else "GET"
            conn.setRequestProperty("Accept", "application/json")
            conn.setRequestProperty("Content-Type", "application/json;charset=UTF-8")
            conn.setRequestProperty("product", identity.product)
            conn.setRequestProperty("version", identity.version)
            identity.userAgent?.let { conn.setRequestProperty("User-Agent", it) }
            if (session != null) {
                conn.setRequestProperty("Authorization", "Bearer ${session.token}")
                conn.setRequestProperty("Account-Id", session.accountId)
            }
            if (body != null) {
                conn.doOutput = true
                conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
            return Response(code, runCatching { JSONObject(text) }.getOrNull())
        } catch (e: LibreException) {
            throw e
        } catch (e: java.io.IOException) {
            throw LibreException("Nessuna connessione a LibreLinkUp. Controlla internet.", 2 * 60_000L)
        } finally {
            conn.disconnect()
        }
    }

    private fun parsePoint(o: JSONObject?): Point? {
        if (o == null) return null
        val mgdl = when {
            o.has("ValueInMgPerDl") -> o.optDouble("ValueInMgPerDl")
            else -> o.optDouble("Value")
        }
        if (mgdl.isNaN() || mgdl <= 0) return null
        val time = parseTime(o.optString("FactoryTimestamp"), utc = true)
            ?: parseTime(o.optString("Timestamp"), utc = false)
            ?: return null
        return Point(time, Math.round(mgdl).toInt())
    }

    /** FactoryTimestamp is UTC, Timestamp is the patient phone's local time; both look like "12/26/2026 9:05:00 AM". */
    private fun parseTime(text: String, utc: Boolean): Long? {
        if (text.isBlank()) return null
        for (pattern in TIME_PATTERNS) {
            val format = SimpleDateFormat(pattern, Locale.US).apply {
                isLenient = false
                if (utc) timeZone = TimeZone.getTimeZone("UTC")
            }
            runCatching { format.parse(text)?.time }.getOrNull()?.let { return it }
        }
        return null
    }

    private fun loadSession(): Session? {
        val token = prefs.getString("token", null) ?: return null
        val expires = prefs.getLong("expires", 0)
        if (expires < System.currentTimeMillis() + 60_000) return null
        return Session(prefs.getString("host", null) ?: DEFAULT_HOST, token, prefs.getString("account_id", "").orEmpty(), expires)
    }

    private fun saveSession(s: Session, identity: Int) {
        prefs.edit()
            .putString("host", s.host)
            .putString("token", s.token)
            .putString("account_id", s.accountId)
            .putLong("expires", s.expiresAt)
            .putInt("identity", identity)
            .apply()
    }

    private fun hostFor(region: String): String {
        val r = region.lowercase(Locale.ROOT)
        if (!r.matches(Regex("[a-z0-9]{2,4}"))) throw LibreException("Regione LibreLinkUp sconosciuta: $region")
        return when (r) {
            "ru" -> "api.libreview.ru"
            "cn" -> "api-cn.myfreestyle.cn"
            "gb", "uk" -> "api-eu2.libreview.io"
            else -> "api-$r.libreview.io"
        }
    }

    private fun sha256(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private companion object {
        /** Italy belongs to the EU region; LibreLinkUp redirects the login to another region when needed. */
        const val DEFAULT_HOST = "api-eu.libreview.io"
        const val MAX_REDIRECTS = 2

        /** App identities sent to LibreLinkUp, tried in order; the one that works is remembered. */
        val IDENTITIES = listOf(
            Identity("llu.android", "4.16.0", null),
            Identity(
                "llu.ios", "4.16.0",
                "Mozilla/5.0 (iPhone; CPU OS 17_4.1 like Mac OS X) AppleWebKit/536.26 (KHTML, like Gecko) Version/17.4.1 Mobile/10A5355d Safari/8536.25",
            ),
        )

        val TIME_PATTERNS = listOf("M/d/yyyy h:mm:ss a", "yyyy-MM-dd'T'HH:mm:ss.SSSX", "yyyy-MM-dd'T'HH:mm:ssX")
    }
}
