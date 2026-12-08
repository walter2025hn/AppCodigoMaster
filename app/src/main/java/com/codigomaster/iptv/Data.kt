package com.codigomaster.iptv

import android.content.Context
import androidx.compose.runtime.mutableStateMapOf
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import android.util.Base64

const val DEFAULT_PLAYLIST_URL =
    "https://raw.githubusercontent.com/walter2025hn/MiListaPremium/refs/heads/main/Completa.m3u"

data class Entry(
    val name: String,
    val url: String,
    val group: String,
    val logo: String,
    val tvgId: String,
    val attributes: String = "",
    /** Sección declarada en la lista con marcas «---- CANALES ----»: LIVE, SERIES, MOVIE o vacío. */
    val section: String = ""
)

data class Series(val title: String, val episodes: List<Entry>, val poster: String, val group: String) {
    val key: String = "series:" + title.lowercase(Locale.ROOT)
}

data class Catalog(val live: List<Entry>, val movies: List<Entry>, val series: List<Series>)

/** Año explícito del contenido en el nombre, grupo o atributos M3U. */
private val CONTENT_YEAR = Regex("""\b(19\d{2}|20\d{2})\b""")
fun contentYear(name: String, group: String = "", attributes: String = ""): Int =
    CONTENT_YEAR.find("$name $group $attributes")?.groupValues?.getOrNull(1)?.toIntOrNull()
        ?.takeIf { it in 1900..2035 } ?: 0

fun newestMovies(items: List<Entry>): List<Entry> =
    items.withIndex().sortedWith(compareByDescending<IndexedValue<Entry>> {
        contentYear(it.value.name, it.value.group, it.value.attributes)
    }.thenBy { it.index }).map { it.value }

fun newestSeries(items: List<Series>): List<Series> =
    items.withIndex().sortedWith(compareByDescending<IndexedValue<Series>> {
        contentYear(it.value.title, it.value.group)
    }.thenBy { it.index }).map { it.value }

enum class Kind { LIVE, MOVIE, SERIES, OTHER }

/** Persistencia local: lista en caché, favoritos, historial, posición de reproducción y ajustes. */
class Store(context: Context) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("cm_playlist", Context.MODE_PRIVATE)
    private val cacheFile = File(app.filesDir, "playlist_cache.jsonl.gz")
    private val legacyCacheFile = File(app.filesDir, "playlist_cache.json")

    var playlistUrl: String
        get() = prefs.getString("custom_url", "").orEmpty()
        set(value) { prefs.edit().putString("custom_url", value.trim()).apply() }

    val effectiveUrl: String get() = playlistUrl.ifBlank { DEFAULT_PLAYLIST_URL }

    /** Guarda la sesión cifrada con una clave protegida por Android Keystore. */
    fun saveSession(accessToken: String, deviceKey: String, refreshToken: String) {
        require(accessToken.isNotBlank() && deviceKey.isNotBlank() && refreshToken.isNotBlank())
        val raw = "$accessToken\n$deviceKey\n$refreshToken".toByteArray(Charsets.UTF_8)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, sessionSecretKey())
        val payload = cipher.iv + cipher.doFinal(raw)
        prefs.edit().putString("auth_session_v2", Base64.encodeToString(payload, Base64.NO_WRAP))
            .remove("auth_session_v1").apply()
    }

    fun savedSession(): Triple<String, String, String>? {
        val encoded = prefs.getString("auth_session_v2", null) ?: return null
        return try {
            val payload = Base64.decode(encoded, Base64.NO_WRAP)
            require(payload.size > 12)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, sessionSecretKey(), GCMParameterSpec(128, payload.copyOfRange(0, 12)))
            val parts = String(cipher.doFinal(payload.copyOfRange(12, payload.size)), Charsets.UTF_8).split("\n", limit = 3)
            if (parts.size == 3 && parts.all { it.isNotBlank() }) Triple(parts[0], parts[1], parts[2])
            else { clearSession(); null }
        } catch (_: Exception) {
            clearSession()
            null
        }
    }

    fun clearSession() { prefs.edit().remove("auth_session_v2").remove("auth_session_v1").apply() }

    private fun sessionSecretKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getKey("cm_client_session_v1", null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder(
            "cm_client_session_v1",
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true).build())
        return generator.generateKey()
    }

    /** ID de la lista personal guardada en el panel del cliente; permite respetar bloqueos remotos. */
    var selectedPlaylistId: String
        get() = prefs.getString("selected_playlist_id", "").orEmpty()
        set(value) { prefs.edit().putString("selected_playlist_id", value).apply() }

    /** AUTO, EXO o VLC. */
    var engine: String
        get() = prefs.getString("engine", "AUTO").orEmpty().ifBlank { "AUTO" }
        set(value) { prefs.edit().putString("engine", value).apply() }

    /** Mejora visual ligera activada desde el menú del reproductor. */
    var picture4kEnabled: Boolean
        get() = prefs.getBoolean("picture_4k_enabled", false)
        set(value) { prefs.edit().putBoolean("picture_4k_enabled", value).apply() }

    /** Colores de apariencia personalizados (ARGB hexadecimal). */
    var backgroundColor: String
        get() = prefs.getString("appearance_bg", "#FF05070D").orEmpty()
        set(value) { prefs.edit().putString("appearance_bg", value).apply() }

    var textColor: String
        get() = prefs.getString("appearance_text", "#FFF3F6FB").orEmpty()
        set(value) { prefs.edit().putString("appearance_text", value).apply() }

    var selectionColor: String
        get() = prefs.getString("appearance_selection", "#FF4DA3FF").orEmpty()
        set(value) { prefs.edit().putString("appearance_selection", value).apply() }

    /** Control parental: filtra categorías y títulos adultos del catálogo visible. */
    var parentalProtectionEnabled: Boolean
        get() = prefs.getBoolean("parental_enabled", false) && prefs.getString("parental_pin_hash", null) != null
        set(value) { prefs.edit().putBoolean("parental_enabled", value && prefs.getString("parental_pin_hash", null) != null).apply() }

    fun hasParentalPin(): Boolean = !prefs.getString("parental_pin_hash", null).isNullOrBlank()

    fun setParentalPin(pin: String) {
        require(pin.matches(Regex("""\d{4,6}"""))) { "El PIN debe tener entre 4 y 6 dígitos." }
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val hash = derivePinHash(pin, salt)
        prefs.edit()
            .putString("parental_pin_salt", Base64.encodeToString(salt, Base64.NO_WRAP))
            .putString("parental_pin_hash", Base64.encodeToString(hash, Base64.NO_WRAP))
            .putBoolean("parental_enabled", true)
            .apply()
    }

    fun verifyParentalPin(pin: String): Boolean {
        val saltText = prefs.getString("parental_pin_salt", null) ?: return false
        val hashText = prefs.getString("parental_pin_hash", null) ?: return false
        return try {
            val salt = Base64.decode(saltText, Base64.NO_WRAP)
            val expected = Base64.decode(hashText, Base64.NO_WRAP)
            MessageDigest.isEqual(expected, derivePinHash(pin, salt))
        } catch (_: Exception) { false }
    }

    private fun derivePinHash(pin: String, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(pin.toCharArray(), salt, 120_000, 256)
        return try { SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1").generateSecret(spec).encoded }
        finally { spec.clearPassword() }
    }

    /** Clave gratuita de TMDB (opcional) para mostrar la calificación del público. */
    var tmdbKey: String
        get() = prefs.getString("tmdb_key", "").orEmpty()
        set(value) { prefs.edit().putString("tmdb_key", value.trim()).apply() }

    /** Tus estrellas (1-5) por título/serie/canal. Observable: la interfaz se actualiza sola. */
    val userRatings = mutableStateMapOf<String, Int>().apply {
        try {
            val o = JSONObject(prefs.getString("user_ratings", "{}").orEmpty())
            o.keys().forEach { k -> put(k, o.getInt(k)) }
        } catch (_: Exception) { }
    }

    fun rate(key: String, stars: Int) {
        if (stars in 1..5) userRatings[key] = stars else userRatings.remove(key)
        prefs.edit().putString("user_ratings", JSONObject(userRatings.toMap()).toString()).apply()
    }

    fun cachedPublic(key: String): String? = prefs.getString("pr_" + key.hashCode(), null)
    fun cachePublic(key: String, value: String) { prefs.edit().putString("pr_" + key.hashCode(), value).apply() }

    fun favorites(): Set<String> = prefs.getStringSet("favs", emptySet()).orEmpty().toSet()
    fun saveFavorites(values: Set<String>) { prefs.edit().putStringSet("favs", HashSet(values)).apply() }

    fun recents(): List<String> = prefs.getString("recents", "").orEmpty().split('\n').filter { it.isNotBlank() }
    fun pushRecent(url: String) {
        val list = (listOf(url) + recents().filter { it != url }).take(24)
        prefs.edit().putString("recents", list.joinToString("\n")).apply()
    }

    fun position(url: String): Long = prefs.getLong("pos_" + url.hashCode(), 0L)
    fun savePosition(url: String, ms: Long) { prefs.edit().putLong("pos_" + url.hashCode(), ms).apply() }
    fun clearPosition(url: String) { prefs.edit().remove("pos_" + url.hashCode()).apply() }

    /**
     * Caché comprimida y en JSON Lines: no construye un JSONArray/JSON gigante en RAM.
     * El archivo antiguo (JSONArray sin comprimir) se sigue leyendo para migrar sin perder datos.
     */
    fun saveCache(entries: List<Entry>) {
        val temp = File(app.filesDir, "playlist_cache.jsonl.gz.tmp")
        GZIPOutputStream(temp.outputStream().buffered()).bufferedWriter(Charsets.UTF_8).use { out ->
            entries.forEach { e ->
                out.write(JSONObject().apply {
                    put("name", e.name); put("url", e.url); put("group", e.group)
                    put("logo", e.logo); put("tvgId", e.tvgId); put("attributes", e.attributes); put("section", e.section)
                }.toString())
                out.newLine()
            }
        }
        if (cacheFile.exists()) cacheFile.delete()
        if (!temp.renameTo(cacheFile)) {
            temp.copyTo(cacheFile, overwrite = true)
            temp.delete()
        }
        // readCache detecta automáticamente el formato comprimido nuevo.
        prefs.edit().remove("playlist").apply()
    }

    fun savePageHashes(sourceUrl: String, hashes: List<String>) {
        prefs.edit()
            .putString("page_hashes_source", sourceUrl)
            .putString("page_hashes", JSONArray(hashes).toString())
            .apply()
    }

    fun readPageHashes(sourceUrl: String): List<String> {
        if (prefs.getString("page_hashes_source", null) != sourceUrl) return emptyList()
        return try {
            val array = JSONArray(prefs.getString("page_hashes", "[]").orEmpty())
            List(array.length()) { index -> array.getString(index) }
        } catch (_: Exception) { emptyList() }
    }

    fun readCache(): List<Entry> {
        return try {
        if (!cacheFile.exists()) {
            if (legacyCacheFile.exists()) return readLegacyArray(legacyCacheFile.readText(Charsets.UTF_8))
            val legacy = prefs.getString("playlist", "[]").orEmpty()
            return readLegacyArray(legacy)
        }
        cacheFile.inputStream().buffered().use { input ->
            input.mark(2)
            val first = input.read()
            val second = input.read()
            input.reset()
            val reader = if (first == 0x1f && second == 0x8b) {
                GZIPInputStream(input).bufferedReader(Charsets.UTF_8)
            } else input.bufferedReader(Charsets.UTF_8)
            reader.use { source ->
                source.mark(1)
                var firstLine = source.readLine()
                while (firstLine != null && firstLine.isBlank()) firstLine = source.readLine()
                if (firstLine == null) emptyList()
                else if (firstLine.trimStart().startsWith("[")) {
                    readLegacyArray(firstLine + "\n" + source.readText())
                } else {
                    buildList {
                        var line: String? = firstLine
                        // Recuperar todo el contenido persistido, no solo la primera página.
                        while (line != null) {
                            if (line.isNotBlank()) {
                                val o = JSONObject(line)
                                add(Entry(o.optString("name"), o.optString("url"), o.optString("group"),
                                    o.optString("logo"), o.optString("tvgId"), o.optString("attributes"), o.optString("section")))
                            }
                            line = source.readLine()
                        }
                    }
                }
            }
        }
        } catch (_: Exception) { emptyList() }
    }

    private fun readLegacyArray(raw: String): List<Entry> {
        val arr = JSONArray(raw)
        return buildList(arr.length()) {
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                add(Entry(o.optString("name"), o.optString("url"), o.optString("group"),
                    o.optString("logo"), o.optString("tvgId"), o.optString("attributes"), o.optString("section")))
            }
        }
    }
}

private val ADULT_CONTENT_TERMS = listOf(
    "18+", "+18", "xxx", "porn", "porno", "pornografia", "adult", "adultos",
    "erotico", "erotica", "hentai", "onlyfans", "desnudo", "desnudos", "nude",
    "nudity", "hardcore", "sex channel", "canal adulto", "canales adultos",
    "contenido adulto", "mayores de 18", "solo adultos", "pay per view adult"
)
private val ADULT_WORD_REGEX = Regex("""(?i)(^|[^a-z0-9])(?:sex|sexual|sexy|hot|xxx)(?:$|[^a-z0-9])""")

fun isAdultContent(name: String, group: String = "", metadata: String = ""): Boolean {
    val raw = "$name $group $metadata".lowercase(Locale.ROOT)
    val normalized = java.text.Normalizer.normalize(raw, java.text.Normalizer.Form.NFD)
        .replace(Regex("\\p{Mn}+"), "")
    return ADULT_CONTENT_TERMS.any { normalized.contains(it) } || ADULT_WORD_REGEX.containsMatchIn(normalized)
}

fun Catalog.withoutAdultContent(): Catalog = Catalog(
    live = live.filterNot { isAdultContent(it.name, it.group, it.attributes) },
    movies = movies.filterNot { isAdultContent(it.name, it.group, it.attributes) },
    series = series.filterNot { item ->
        isAdultContent(item.title, item.group) ||
            item.episodes.any { isAdultContent(it.name, it.group, it.attributes) }
    }
)

fun groupCounts(items: List<Entry>, limit: Int = 60): List<Pair<String, Int>> =
    items.groupingBy { it.group }.eachCount().entries
        .sortedByDescending { it.value }.take(limit).map { it.key to it.value }

fun seriesGroupCounts(items: List<Series>, limit: Int = 60): List<Pair<String, Int>> =
    items.groupingBy { it.group }.eachCount().entries
        .sortedByDescending { it.value }.take(limit).map { it.key to it.value }

// ───────────────────────── Clasificación del catálogo ─────────────────────────

fun buildCatalog(entries: List<Entry>): Catalog {
    val live = ArrayList<Entry>()
    val movies = ArrayList<Entry>()
    val seriesEntries = ArrayList<Entry>()
    for (entry in entries) {
        when (classify(entry)) {
            Kind.LIVE -> live.add(entry)
            Kind.MOVIE -> movies.add(entry)
            Kind.SERIES -> seriesEntries.add(entry)
            else -> Unit
        }
    }
    return Catalog(live, movies, buildSeries(seriesEntries))
}

private val EPISODE_PATTERN = Regex("""\b(s\d{1,2}\s*e\d{1,3}|\d{1,2}x\d{1,3}|t\d{1,2}\s*e\d{1,3}|(?:temporada|season)\s*\d+\s*(?:cap[ií]tulo|episodio|episode|ep)\s*\d+|(?:cap[ií]tulo|episodio|episode|ep)\s*\d+)\b""", RegexOption.IGNORE_CASE)
private val SEASON_ONLY_PATTERN = Regex("""\b(?:temporada|season)\s*\d+\b""", RegexOption.IGNORE_CASE)
private val YEAR_PATTERN = Regex("""\b(19\d{2}|20\d{2})\b""")
private val TOKEN_SPLIT = Regex("[^a-z0-9]+")
private val BARE_ID_PATH = Regex("""/\d+/?$""")

// Palabras COMPLETAS (tokens) del grupo. Se comparan por token para que "cinemax" o "cinecanal"
// (canales) no se confundan con "cine" (películas).
private val LIVE_GROUP_TOKENS = setOf(
    "canales", "canal", "vivo", "live", "radio", "deportes", "deporte", "sports", "noticias", "news",
    "musica", "infantil", "iptv", "abierta"
)
private val SERIES_GROUP_TOKENS = setOf("serie", "series", "temporadas", "temporada", "novelas", "telenovelas", "doramas", "shows")
private val MOVIE_GROUP_TOKENS = setOf("pelicula", "peliculas", "movie", "movies", "vod", "cine", "film", "films", "estrenos", "cinema")
private val GENRE_GROUP_TOKENS = setOf("fantasia", "accion", "aventura", "drama", "comedia", "terror", "animacion", "romance", "ciencia", "documental", "documentales", "suspenso", "thriller", "anime", "familia")
private val MOVIE_ATTRS = listOf("type=movie", "tvg-type=movie", "content-type=movie", "media-type=movie", "vod=true")
private val SERIES_ATTRS = listOf("type=series", "tvg-type=series", "content-type=series", "media-type=series")
private val LIVE_ATTRS = listOf("type=live", "tvg-type=live", "content-type=live", "media-type=live")
private val QUALITY_WORDS = listOf("1080p", "720p", "2160p", "bluray", "blu-ray", "web-dl", "webrip", "hdrip", "x264", "x265")
private val VOD_EXTENSIONS = listOf(".mp4", ".mkv", ".avi", ".mov", ".wmv", ".flv", ".m4v", ".mpg", ".mpeg", ".webm")
private val LIVE_EXTENSIONS = listOf(".m3u8", ".ts", ".m3u", ".php")
private val LIVE_PATHS = listOf("/live/", "/channel/", "/channels/", "/stream/", "/iptv/", "/tv/")
private val VOD_URL_PARTS = listOf("/vod/", "/peliculas/", "/film/", "/films/")
// Nombres de canales conocidos: el nombre EMPIEZA por ellos (o los contiene como palabra completa).
private val CHANNEL_NAMES = listOf(
    "espn", "fox", "tnt", "hbo", "cinemax", "cinecanal", "axn", "tlc", "tudn", "dazn", "directv", "win sports",
    "discovery", "national geographic", "nat geo", "cnn", "bbc", "televisa", "telemundo", "univision", "unimas",
    "cartoon network", "cartoonito", "nickelodeon", "nick jr", "animal planet", "history channel", "a&e", "disney channel",
    "disney junior", "paramount network", "comedy central", "studio universal", "star channel", "de pelicula",
    "las estrellas", "azteca", "canal", "caracol", "rcn", "telefe", "tve", "antena 3", "la sexta", "mtv", "vh1",
    "gala tv", "foro tv", "adn 40", "tvn", "chilevision", "americatv", "willax", "euronews", "france 24",
    "al jazeera", "bein", "tyc"
)

private fun tokens(value: String): Set<String> = value.split(TOKEN_SPLIT).filter { it.isNotEmpty() }.toSet()

private fun looksLikeChannelName(name: String): Boolean = CHANNEL_NAMES.any { n ->
    name.startsWith(n) && (name.length == n.length || !name[n.length].isLetterOrDigit())
}

/** Detecta canales deportivos por nombre, grupo o metadatos; se aplica solo a elementos LIVE. */
private val SPORTS_CHANNEL_PATTERN = Regex(
    """(?i)(^|[^a-z0-9])(deportes?|sports?|futbol|football|soccer|espn|fox sports|tudn|bein(?: sports)?|dazn|nba|nfl|mlb|nhl|ufc|boxeo|boxing|formula 1|f1|motogp|tenis|tennis|golf|cricket|rugby|wrestling|lucha libre|voleibol|volleyball|basket(?:ball)?|tnt sports|claro sports|d sports|dsports|win sports|gol ?tv|tyc sports|sky sports|liga mx|la liga|premier league|champions league|uefa|conmebol|mundial|world cup|fifa|beisbol|baseball|motorsport)([^a-z0-9]|$)"""
)
fun isSportsChannel(entry: Entry): Boolean =
    classify(entry) == Kind.LIVE &&
        SPORTS_CHANNEL_PATTERN.containsMatchIn(normalize("${entry.name} ${entry.group} ${entry.attributes}"))

fun classify(e: Entry): Kind {
    val name = normalize(e.name)
    val group = normalize(e.group)
    val attrs = normalize(e.attributes)
    val url = e.url.lowercase(Locale.ROOT)
    val path = url.substringBefore('?').substringBefore('#')
    val groupTokens = tokens(group)

    // 1) Rutas del proveedor (Xtream): la señal más fiable.
    if (path.contains("/series/")) return Kind.SERIES
    if (path.contains("/movie/") || path.contains("/movies/")) return Kind.MOVIE
    if (path.contains("/live/")) return Kind.LIVE

    // 2) Etiquetas explícitas del M3U.
    if (SERIES_ATTRS.any { attrs.contains(it) }) return Kind.SERIES
    if (MOVIE_ATTRS.any { attrs.contains(it) }) return Kind.MOVIE
    if (LIVE_ATTRS.any { attrs.contains(it) }) return Kind.LIVE

    // 3) Marcadores de episodio en el nombre.
    if (EPISODE_PATTERN.containsMatchIn(name) || SEASON_ONLY_PATTERN.containsMatchIn(name)) return Kind.SERIES

    // 4) Archivo de vídeo suelto (mp4/mkv/avi…) = contenido a la carta; no es un canal.
    val isVodFile = VOD_EXTENSIONS.any { path.endsWith(it) }
    val streamLooksLive = !isVodFile && (LIVE_EXTENSIONS.any { path.endsWith(it) } || BARE_ID_PATH.containsMatchIn(path) ||
        LIVE_PATHS.any { path.contains(it) })

    // Los formatos y rutas reales de transmisión tienen prioridad sobre rótulos erróneos
    // de una lista. Así un canal no acaba convertido en episodio o película.
    when (e.section) {
        "LIVE" -> return Kind.LIVE
        "SERIES" -> if (!streamLooksLive && !isVodFile) return Kind.SERIES
        "MOVIE" -> return Kind.MOVIE
    }

    // 5) Grupo explícito de canales: gana a «pelicula/cine» (p. ej. «Canales de Cine», «Cinemax», «TV · Películas»).
    val liveGroup = groupTokens.any { it in LIVE_GROUP_TOKENS } || group.contains("en vivo") || group.contains("24/7")
    val seriesGroup = groupTokens.any { it in SERIES_GROUP_TOKENS }
    val movieGroup = groupTokens.any { it in MOVIE_GROUP_TOKENS } || VOD_URL_PARTS.any { path.contains(it) }
    // Si el grupo dice "Telenovelas" pero la URL tiene formato/ruta de transmisión en vivo,
    // se trata como canal. Así no terminan canales de telenovelas dentro del catálogo de series.
    if (seriesGroup && streamLooksLive && !isVodFile) return Kind.LIVE
    if (liveGroup && !isVodFile) return Kind.LIVE
    if (seriesGroup) return Kind.SERIES

    // 6) Nombre de canal conocido o tvg-id (las películas casi nunca traen tvg-id) con stream en vivo.
    if (!isVodFile && looksLikeChannelName(name) && !movieGroup && !seriesGroup) return Kind.LIVE
    if (streamLooksLive && e.tvgId.isNotBlank() && !movieGroup && !seriesGroup) return Kind.LIVE

    // 7) Grupos de películas.
    if (movieGroup || isVodFile) return Kind.MOVIE

    // 8) Sin pistas claras: un stream en vivo sin año es un canal; con año/calidad/género es película.
    val year = YEAR_PATTERN.containsMatchIn(name)
    val quality = QUALITY_WORDS.any { name.contains(it) || path.contains(it) }
    val hasGenre = groupTokens.any { it in GENRE_GROUP_TOKENS }
    if (year && (hasGenre || quality)) return Kind.MOVIE
    if (streamLooksLive) return Kind.LIVE
    if (hasGenre) return Kind.MOVIE
    return Kind.OTHER
}

private val ANIME_WORDS = setOf("anime", "animacion japonesa", "animacion japonesa", "manga", "otaku", "donghua")
private val KIDS_WORDS = setOf(
    "kids", "kid", "infantil", "infantiles", "ninos", "ninas", "preescolar", "cartoons", "cartoon",
    "disney junior", "nick jr", "spongebob", "bob esponja", "bluey", "paw patrol", "peppa pig",
    "mickey mouse", "baby shark", "cocomelon", "dora la exploradora", "pocoyo", "pj masks",
    "my little pony", "tom y jerry", "looney tunes", "octonautas", "ben 10", "miraculous"
)

fun isAnimeContent(name: String, group: String): Boolean {
    val value = normalize("$name $group")
    return ANIME_WORDS.any { normalize(it) in value } ||
        listOf("naruto", "dragon ball", "one piece", "pokemon", " pokémon ", "demon slayer", "jujutsu kaisen", "my hero academia").any { value.contains(normalize(it)) }
}

fun isKidsContent(name: String, group: String): Boolean {
    val value = normalize("$name $group")
    return KIDS_WORDS.any { normalize(it) in value }
}

private val ANIMATION_WORDS = setOf(
    "animacion", "animada", "animado", "animation", "animated", "cartoon", "cartoons",
    "dibujos animados", "anime", "kids animation", "infantil animado"
)

fun isAnimatedContent(name: String, group: String): Boolean {
    val value = normalize("$name $group")
    return ANIMATION_WORDS.any { normalize(it) in value } ||
        listOf(
            "bob esponja", "spongebob", "bluey", "paw patrol", "peppa pig", "mickey mouse",
            "baby shark", "cocomelon", "dora la exploradora", "pocoyo", "pj masks",
            "my little pony", "tom y jerry", "looney tunes", "octonautas", "ben 10",
            "miraculous", "gravity falls", "phineas y ferb", "hora de aventura"
        ).any { value.contains(normalize(it)) }
}

private val DIACRITICS = Regex("\\p{Mn}+")

private fun normalize(value: String): String =
    java.text.Normalizer.normalize(value.lowercase(Locale.ROOT), java.text.Normalizer.Form.NFD)
        .replace(DIACRITICS, "")

fun searchRelevance(name: String, group: String, query: String): Int {
    val title = normalize(name)
    val foldedGroup = normalize(group)
    val tokens = normalize(query).split(TOKEN_SPLIT).filter { it.isNotBlank() }
    if (tokens.isEmpty() || !tokens.all { title.contains(it) || foldedGroup.contains(it) }) return 0
    val phrase = tokens.joinToString(" ")
    return when {
        title == phrase -> 1200
        title.startsWith(phrase) -> 1000
        tokens.all { token -> title.split(TOKEN_SPLIT).any { it.startsWith(token) } } -> 850
        tokens.all { title.contains(it) } -> 700
        else -> 250
    } + tokens.sumOf { (if (title.contains(it)) 30 else 0) + (if (foldedGroup.contains(it)) 5 else 0) }
}

private val episodeRegex =
    Regex("""(?i)^(.*?)[ ._\-]*(?:S\d{1,2}[ ._\-]*E\d{1,3}|\d{1,2}x\d{1,3}|T\d{1,2}[ ._\-]*E\d{1,3}|(?:temporada|season)\s*\d+\s*(?:cap[ií]tulo|episodio|episode|ep)\s*\d+)(.*)$""")
private val seasonOnlyRegex = Regex("""(?i)^(.*?)[ ._\-]*(?:temporada|season)\s*\d+.*$""")
private val SEASON_EP_REGEX = Regex("""(?i)(?:temporada|season)\s*(\d+)\s*(?:cap[ií]tulo|episodio|episode|ep)\s*(\d+)""")
private val SEASON_ONLY_NUMBER_REGEX = Regex("""(?i)(?:temporada|season)\s*(\d+)""")
private val EP_ONLY_NUMBER_REGEX = Regex("""(?i)(?:cap[ií]tulo|episodio|episode|ep)\s*(\d+)""")

private val TRAILING_SEPARATORS = Regex("""[._\-]+$""")
private val SPACES = Regex("""\s+""")
private val SXE_REGEX = Regex("""(?i)S(\d{1,2})\s*E(\d{1,3})""")
private val X_REGEX = Regex("""(?i)(\d{1,2})x(\d{1,3})""")
private val TE_REGEX = Regex("""(?i)T(\d{1,2})\s*E(\d{1,3})""")

private fun buildSeries(seriesEntries: List<Entry>): List<Series> {
    val groups = linkedMapOf<String, MutableList<Entry>>()
    for (entry in seriesEntries) {
        val match = episodeRegex.find(entry.name)
        val title = if (match != null) match.groupValues[1].replace(TRAILING_SEPARATORS, "").trim().ifBlank { entry.name.trim() }
        else seasonOnlyRegex.find(entry.name)?.groupValues?.get(1)?.replace(TRAILING_SEPARATORS, "")?.trim()?.ifBlank { entry.name.trim() }
            ?: entry.name.trim()
        val key = title.lowercase(Locale.ROOT).replace(SPACES, " ")
        groups.getOrPut(key) { mutableListOf() }.add(entry)
    }
    return groups.map { (_, eps) ->
        val sorted = eps.sortedWith(compareBy<Entry>({ episodeNumber(it.name).first }, { episodeNumber(it.name).second }, { it.name }))
        val first = sorted.first()
        val title = episodeRegex.find(first.name)?.groupValues?.get(1)
            ?.replace(TRAILING_SEPARATORS, "")?.trim()?.ifBlank { first.name }
            ?: seasonOnlyRegex.find(first.name)?.groupValues?.get(1)?.replace(TRAILING_SEPARATORS, "")?.trim()?.ifBlank { first.name }
            ?: first.name
        Series(title, sorted, sorted.firstOrNull { it.logo.isNotBlank() }?.logo.orEmpty(), first.group)
    }.sortedBy { it.title.lowercase(Locale.ROOT) }.distinctBy { it.key }
}

/** Devuelve (temporada, episodio); (0, 0) si no hay marcador. */
fun episodeNumber(name: String): Pair<Int, Int> {
    val seasonEpisode = SEASON_EP_REGEX.find(name)
    if (seasonEpisode != null) return (seasonEpisode.groupValues[1].toIntOrNull() ?: 0) to (seasonEpisode.groupValues[2].toIntOrNull() ?: 0)
    val seasonOnly = SEASON_ONLY_NUMBER_REGEX.find(name)?.groupValues?.get(1)?.toIntOrNull()
    val episodeOnly = EP_ONLY_NUMBER_REGEX.find(name)?.groupValues?.get(1)?.toIntOrNull()
    if (seasonOnly != null || episodeOnly != null) return (seasonOnly ?: 0) to (episodeOnly ?: 0)
    val sxe = SXE_REGEX.find(name)
    if (sxe != null) return (sxe.groupValues[1].toIntOrNull() ?: 0) to (sxe.groupValues[2].toIntOrNull() ?: 0)
    val x = X_REGEX.find(name)
    if (x != null) return (x.groupValues[1].toIntOrNull() ?: 0) to (x.groupValues[2].toIntOrNull() ?: 0)
    val te = TE_REGEX.find(name)
    if (te != null) return (te.groupValues[1].toIntOrNull() ?: 0) to (te.groupValues[2].toIntOrNull() ?: 0)
    return 0 to 0
}

// ───────────────────────── Descarga y lectura M3U ─────────────────────────

/** Descarga y analiza línea por línea: evita mantener la M3U completa como String en memoria. */
fun downloadEntries(url: String): List<Entry> {
    val conn = (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = 15000
        readTimeout = 60000
        setRequestProperty("User-Agent", "CodigoMasterIPTV/4.4")
        setRequestProperty("Cache-Control", "no-cache")
        instanceFollowRedirects = true
    }
    return try {
        conn.inputStream.bufferedReader(Charsets.UTF_8).use { reader -> parseM3u(reader) }
    } finally { conn.disconnect() }
}

private val groupRegex = Regex("""(?i)group-title="([^"]*)"""")
private val logoRegex = Regex("""(?i)tvg-logo="([^"]*)"""")
private val idRegex = Regex("""(?i)tvg-id="([^"]*)"""")

private val SECTION_MARKER = Regex("""^[-=_*#~\s]{2,}([^-=_*#~].*?)[-=_*#~\s]{2,}$""")

private fun sectionOf(marker: String): String {
    val t = java.text.Normalizer.normalize(marker.lowercase(Locale.ROOT), java.text.Normalizer.Form.NFD).replace(DIACRITICS, "")
    return when {
        t.contains("canal") || t.contains("en vivo") || t.contains("live") -> "LIVE"
        t.contains("serie") || t.contains("novela") -> "SERIES"
        t.contains("pelicula") || t.contains("peli") || t.contains("cine") || t.contains("movie") || t.contains("vod") -> "MOVIE"
        t.contains("tv") -> "LIVE"
        else -> ""
    }
}

fun parseM3u(text: String): List<Entry> = parseM3uLines(text.removePrefix("\uFEFF").lineSequence())

fun parseM3u(reader: BufferedReader): List<Entry> = parseM3uLines(reader.lineSequence())

private fun parseM3uLines(lines: Sequence<String>): List<Entry> {
    val result = ArrayList<Entry>()
    var name = ""
    var group = ""
    var logo = ""
    var tvgId = ""
    var attributes = ""
    var section = ""
    for (raw in lines) {
        val line = raw.trim()
        if (line.startsWith("#EXTINF", true)) {
            // Las comas dentro del título («El león, la bruja y el ropero») no deben cortarlo:
            // el título empieza tras el último «",» de los atributos.
            val cut = line.lastIndexOf("\",")
            val titleStart = if (cut >= 0) cut + 2 else line.indexOf(',') + 1
            name = (if (titleStart > 0) line.substring(titleStart) else "").trim().ifBlank { "Sin título" }
            group = groupRegex.find(line)?.groupValues?.get(1).orEmpty()
            logo = logoRegex.find(line)?.groupValues?.get(1).orEmpty()
            tvgId = idRegex.find(line)?.groupValues?.get(1).orEmpty()
            attributes = if (titleStart > 0) line.substring(0, titleStart - 1) else line
        } else if (line.startsWith("http://", true) || line.startsWith("https://", true) ||
            line.startsWith("rtsp://", true) || line.startsWith("rtmp://", true) || line.startsWith("udp://", true)
        ) {
            val placeholder = name.startsWith("Nombre de la Película", true) || line.contains("servidor.com", true)
            if (name.isNotBlank() && !placeholder) result.add(Entry(name, line, group.ifBlank { "Sin categoría" }, logo, tvgId, attributes, section))
            name = ""; group = ""; logo = ""; tvgId = ""; attributes = ""
        } else if (line.isNotEmpty() && !line.startsWith("#")) {
            // Marca de sección tipo «---- CANALES ----».
            SECTION_MARKER.find(line)?.let { m ->
                val found = sectionOf(m.groupValues[1])
                if (found.isNotEmpty()) section = found
            }
        }
    }
    return result.distinctBy { it.url }
}
