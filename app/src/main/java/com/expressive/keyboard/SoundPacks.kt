package com.expressive.keyboard

import android.content.Context
import android.media.AudioAttributes
import android.media.SoundPool
import android.net.Uri
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * Звуковые паки в формате LeanType (собственная реализация формата, код и звуки LeanType не используются).
 *
 * Пак — .zip с `pack.json` и аудиофайлами (ogg/opus/wav/mp3). В `pack.json`:
 * `id`, `name`, `author`, `defaultMasterVolume` и `sounds`: событие → { `files`: [...], `mode`: single|random|cycle, `volume` }.
 * События: keypress.default, keypress.space, keypress.delete, keypress.return, keypress.shift, keypress.symbol.
 * Нет события — играет keypress.default. Пак без pack.json (просто файлы standard/space/delete/enter) тоже принимается.
 *
 * Пак — это только данные: скрипты и исполняемый код из архива не извлекаются. Лимиты как у LeanType:
 * zip 10 МБ, распаковано 20 МБ, 200 записей, 500 КБ на файл, до 16 вариантов на событие.
 */
object SoundPacks {
    private const val DIR = "soundpacks"
    private const val PREF_ACTIVE = "sound_pack"
    private const val MAX_ZIP = 10L * 1024 * 1024
    private const val MAX_UNPACKED = 20L * 1024 * 1024
    private const val MAX_ENTRIES = 200
    private const val MAX_FILE = 500L * 1024
    private const val MAX_VARIANTS = 16
    private val AUDIO = setOf("ogg", "opus", "wav", "mp3")
    private val ALLOWED = AUDIO + setOf("json", "png", "webp", "txt", "md")
    private val ID = Regex("^[A-Za-z0-9._-]{1,96}$")
    private val EVENT = Regex("^keypress\\.[a-z]{2,16}$")

    class Event(val files: List<String>, val mode: String, val volume: Float)
    class Pack(val id: String, val name: String, val author: String, val master: Float, val events: Map<String, Event>)

    private fun root(context: Context) = File(context.filesDir, DIR).apply { mkdirs() }
    private fun dirOf(context: Context, id: String) = File(root(context), id)

    // ------------------------------------------------------------------ каталог

    fun list(context: Context): List<Pack> =
        root(context).listFiles { f -> f.isDirectory && ID.matches(f.name) }.orEmpty().sortedBy { it.name }
            .mapNotNull { readPack(it) }

    private fun readPack(dir: File): Pack? = runCatching {
        val j = JSONObject(File(dir, "pack.json").readText())
        val sounds = j.optJSONObject("sounds") ?: return null
        val events = LinkedHashMap<String, Event>()
        for (name in sounds.keys()) {
            if (!EVENT.matches(name)) continue
            val e = sounds.optJSONObject(name) ?: continue
            val arr = e.optJSONArray("files") ?: continue
            val files = ArrayList<String>()
            for (i in 0 until minOf(arr.length(), MAX_VARIANTS)) {
                val rel = arr.optString(i)
                if (safeRelative(rel) && File(dir, rel).isFile && File(rel).extension.lowercase() in AUDIO) files += rel
            }
            if (files.isEmpty()) continue
            val mode = e.optString("mode", "single").lowercase().takeIf { it == "random" || it == "cycle" } ?: "single"
            events[name] = Event(files, mode, e.optDouble("volume", 1.0).toFloat().coerceIn(0f, 1f))
        }
        if (events.isEmpty()) return null
        Pack(
            dir.name,
            j.optString("name", dir.name).take(80).ifBlank { dir.name },
            j.optString("author", "").take(80),
            j.optDouble("defaultMasterVolume", 0.85).toFloat().coerceIn(0f, 1f),
            events
        )
    }.getOrNull()

    private fun safeRelative(p: String): Boolean =
        p.isNotEmpty() && !p.startsWith("/") && !p.startsWith("\\") && !p.contains('\u0000') &&
            p.split('/', '\\').none { it == ".." || it.isEmpty() }

    // ------------------------------------------------------------------ импорт

    /** Ставит пак из zip. Возвращает установленный пак или ошибку с понятным текстом. */
    fun import(context: Context, uri: Uri): Result<Pack> = runCatching {
        val app = context.applicationContext
        val tmp = File(app.cacheDir, "soundpack_${System.nanoTime()}").apply { mkdirs() }
        try {
            var total = 0L
            var count = 0
            var zipBytes = 0L
            val counting = object : java.io.FilterInputStream(
                app.contentResolver.openInputStream(uri) ?: error("не удалось открыть файл")
            ) {
                override fun read(): Int = super.read().also { if (it >= 0 && ++zipBytes > MAX_ZIP) error("архив больше 10 МБ") }
                override fun read(b: ByteArray, off: Int, len: Int): Int =
                    super.read(b, off, len).also { if (it > 0) { zipBytes += it; if (zipBytes > MAX_ZIP) error("архив больше 10 МБ") } }
            }
            java.util.zip.ZipInputStream(counting).use { zin ->
                while (true) {
                    val e = zin.nextEntry ?: break
                    if (e.isDirectory) continue
                    if (++count > MAX_ENTRIES) error("слишком много файлов в архиве")
                    val name = e.name.replace('\\', '/')
                    if (!safeRelative(name)) error("недопустимый путь в архиве")
                    if (File(name).extension.lowercase() !in ALLOWED) continue // чужие типы просто пропускаем
                    val out = File(tmp, name)
                    if (!out.canonicalPath.startsWith(tmp.canonicalPath + File.separator)) error("недопустимый путь в архиве")
                    out.parentFile?.mkdirs()
                    var size = 0L
                    FileOutputStream(out).use { o ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            val n = zin.read(buf)
                            if (n < 0) break
                            size += n
                            total += n
                            if (size > MAX_FILE) error("файл «${name}» больше 500 КБ")
                            if (total > MAX_UNPACKED) error("в распакованном виде больше 20 МБ")
                            o.write(buf, 0, n)
                        }
                    }
                }
            }
            val manifest = tmp.walkTopDown().maxDepth(3).firstOrNull { it.isFile && it.name == "pack.json" }
            val base = manifest?.parentFile ?: tmp
            val audio = base.walkTopDown().maxDepth(3).filter { it.isFile && it.extension.lowercase() in AUDIO }.toList()
            if (audio.isEmpty()) error("в архиве нет аудиофайлов")

            // pack.json пересобираем сами: берём из чужого только проверенные поля
            val src = manifest?.let { runCatching { JSONObject(it.readText()) }.getOrNull() }
            val rawId = src?.optString("id").orEmpty()
            val id = if (ID.matches(rawId)) rawId else "pack." + (uri.lastPathSegment?.substringAfterLast('/')?.substringBeforeLast('.')
                ?.replace(Regex("[^A-Za-z0-9._-]"), "-")?.take(40)?.ifBlank { null } ?: System.currentTimeMillis().toString())
            val out = JSONObject()
            out.put("schemaVersion", 1)
            out.put("id", id)
            out.put("name", src?.optString("name").orEmpty().ifBlank { id }.take(80))
            out.put("author", src?.optString("author").orEmpty().take(80))
            out.put("defaultMasterVolume", (src?.optDouble("defaultMasterVolume", 0.85) ?: 0.85).coerceIn(0.0, 1.0))
            val sounds = JSONObject()
            val srcSounds = src?.optJSONObject("sounds")
            if (srcSounds != null) {
                for (name in srcSounds.keys()) {
                    if (!EVENT.matches(name)) continue
                    val e = srcSounds.optJSONObject(name) ?: continue
                    val arr = e.optJSONArray("files") ?: continue
                    val files = org.json.JSONArray()
                    for (i in 0 until minOf(arr.length(), MAX_VARIANTS)) {
                        val rel = arr.optString(i).replace('\\', '/')
                        if (safeRelative(rel) && File(base, rel).isFile && File(rel).extension.lowercase() in AUDIO) files.put(rel)
                    }
                    if (files.length() == 0) continue
                    sounds.put(name, JSONObject().put("files", files)
                        .put("mode", e.optString("mode", "single").lowercase().takeIf { it == "random" || it == "cycle" } ?: "single")
                        .put("volume", e.optDouble("volume", 1.0).coerceIn(0.0, 1.0)))
                }
            }
            if (sounds.length() == 0) {
                // пак без pack.json: ищем файлы по именам (standard/click/default, space, delete/backspace, enter/return)
                fun find(vararg names: String): File? = audio.firstOrNull { f ->
                    val n = f.nameWithoutExtension.lowercase()
                    names.any { n == it || n.startsWith("${it}_") || n.startsWith("$it-") }
                }
                val std = find("standard", "click", "default", "key", "press", "tap", "keypress_default") ?: audio.first()
                fun rel(f: File) = f.relativeTo(base).path.replace('\\', '/')
                fun put(ev: String, f: File) { sounds.put(ev, JSONObject().put("files", org.json.JSONArray().put(rel(f))).put("mode", "single").put("volume", 1.0)) }
                put("keypress.default", std)
                put("keypress.space", find("space", "spacebar") ?: std)
                put("keypress.delete", find("delete", "backspace", "del") ?: std)
                put("keypress.return", find("enter", "return") ?: std)
            }
            out.put("sounds", sounds)
            File(base, "pack.json").writeText(out.toString())

            val dest = dirOf(app, id)
            dest.deleteRecursively()
            if (!base.renameTo(dest)) {
                base.copyRecursively(dest, overwrite = true)
            }
            val pack = readPack(dest) ?: run { dest.deleteRecursively(); error("в pack.json нет подходящих звуков") }
            if (active(app) == id) reload(app)
            pack
        } finally {
            tmp.deleteRecursively()
        }
    }

    fun delete(context: Context, id: String) {
        if (!ID.matches(id)) return
        if (active(context) == id) setActive(context, null)
        dirOf(context, id).deleteRecursively()
    }

    // ------------------------------------------------------------------ выбор и воспроизведение

    @Volatile private var activeId: String? = null
    @Volatile private var activeRead = false

    fun active(context: Context): String? {
        if (!activeRead) {
            activeId = KeyboardPrefs.prefs(context).getString(PREF_ACTIVE, "")?.takeIf { it.isNotEmpty() && ID.matches(it) }
            activeRead = true
        }
        return activeId
    }

    fun setActive(context: Context, id: String?) {
        KeyboardPrefs.edit(context) { putString(PREF_ACTIVE, id.orEmpty()) }
        activeId = id?.takeIf { ID.matches(it) }
        activeRead = true
        reload(context)
    }

    private class Loaded(val ids: IntArray, val mode: String, val volume: Float)

    private var pool: SoundPool? = null
    private val events = ConcurrentHashMap<String, Loaded>()
    private val ready = ConcurrentHashMap.newKeySet<Int>()
    private val cycle = ConcurrentHashMap<String, Int>()
    private val rnd = java.util.Random()
    @Volatile private var master = 0.85f
    @Volatile private var loadedFor: String? = null

    @Synchronized
    private fun reload(context: Context) {
        val app = context.applicationContext
        runCatching { pool?.release() }
        pool = null
        events.clear(); ready.clear(); cycle.clear()
        loadedFor = null
        val id = active(app) ?: return
        val pack = readPack(dirOf(app, id)) ?: return
        val sp = SoundPool.Builder().setMaxStreams(8).setAudioAttributes(
            AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
        ).build()
        sp.setOnLoadCompleteListener { _, sample, status -> if (status == 0) ready += sample }
        val dir = dirOf(app, id)
        val byPath = HashMap<String, Int>()
        for ((name, e) in pack.events) {
            val ids = e.files.map { rel -> byPath.getOrPut(rel) { sp.load(File(dir, rel).absolutePath, 1) } }
            events[name] = Loaded(ids.toIntArray(), e.mode, e.volume)
        }
        master = pack.master
        pool = sp
        loadedFor = id
    }

    /** true — звук проигран паком; false — пака нет/ещё грузится, играет обычный звук. */
    fun play(context: Context, event: String, volume: Float): Boolean {
        val id = active(context) ?: return false
        if (loadedFor != id) reload(context)
        val sp = pool ?: return false
        val e = events[event] ?: events["keypress.default"] ?: return false
        if (e.ids.isEmpty()) return false
        val idx = when (e.mode) {
            "random" -> rnd.nextInt(e.ids.size)
            "cycle" -> (cycle[event] ?: 0).also { cycle[event] = (it + 1) % e.ids.size }
            else -> 0
        }
        val sample = e.ids[idx % e.ids.size]
        if (sample !in ready) return false
        val v = (volume * master * e.volume).coerceIn(0f, 1f)
        if (v <= 0f) return true
        runCatching { sp.play(sample, v, v, 1, 0, 1f) }
        return true
    }
}
