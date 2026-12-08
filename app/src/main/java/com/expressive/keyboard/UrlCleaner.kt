package com.expressive.keyboard

import java.net.URLDecoder

/**
 * HBSE: очистка ссылок от трекинговых параметров (utm_*, fbclid, igsh, si и т. п.).
 * Чистая логика без Android-классов — проверяется обычными юнит-тестами.
 * Удаляются только известные трекинговые параметры: v=, t=, list= у YouTube и подобное не трогается.
 */
object UrlCleaner {
    private val urlRegex = Regex("""https?://[^\s<>"]+""", RegexOption.IGNORE_CASE)
    private const val TRAILING = ".,;:!?)]}'»”"

    /** Параметры, трекинговые на любом сайте (сравнение без учёта регистра). */
    private val globalExact = setOf(
        "fbclid", "gclid", "gclsrc", "dclid", "gbraid", "wbraid", "msclkid", "yclid", "twclid", "ttclid",
        "li_fat_id", "mc_cid", "mc_eid", "igshid", "igsh", "_ga", "_gl", "mkt_tok", "vero_id", "ref_src",
        "ref_url", "spm", "scm", "cmpid", "s_cid", "oly_enc_id", "oly_anon_id", "__s", "_hsenc", "_hsmi",
        "hsctatracking", "wickedid", "rb_clickid", "zanpid", "irclickid", "mibextid"
    )
    private val globalPrefix = listOf("utm_", "hsa_", "pk_", "piwik_", "mtm_", "matomo_", "stm_", "ga_")

    private val youtube = setOf("si", "feature", "pp", "source_ve_path")
    private val twitter = setOf("s", "t", "ref_src", "ref_url")
    private val facebook = setOf("__cft__[0]", "__tn__", "rdid", "share_url", "sfnsn", "ref", "refsrc", "fref")
    private val reddit = setOf("share_id", "ref", "ref_source", "ref_campaign", "rdt", "correlation_id", "\$deep_link")
    private val spotify = setOf("si", "nd", "dlsi")
    private val tiktok = setOf(
        "_t", "_r", "_d", "is_from_webapp", "sender_device", "sender_web_id", "share_app_id", "share_link_id",
        "share_item_id", "source", "u_code", "user_id", "sec_user_id", "social_sharing", "timestamp",
        "tt_from", "enter_from", "checksum", "refer", "web_id", "share_app_name", "share_author_id", "sec_uid"
    )
    private val amazonExact = setOf("tag", "linkcode", "linkid", "ascsubtag", "ref", "ref_", "content-id", "dib", "dib_tag", "qid", "sr", "crid", "sprefix", "smid")
    private val amazonPrefix = listOf("pd_rd_", "pf_rd_")
    private val googleSearch = setOf("ved", "ei", "sxsrf", "sca_esv", "gs_lcp", "gs_lp", "sclient", "uact", "oq", "iflsig", "bih", "biw", "dpr", "gs_ssp", "rlz")

    fun clean(text: String): String {
        if (!text.contains("http", ignoreCase = true)) return text
        return urlRegex.replace(text) { m ->
            var url = m.value
            var tail = ""
            while (url.isNotEmpty() && url.last() in TRAILING) {
                tail = url.last() + tail
                url = url.dropLast(1)
            }
            cleanUrl(url) + tail
        }
    }

    fun cleanUrl(url: String): String = runCatching { cleanUrlUnsafe(url) }.getOrDefault(url)

    private fun host(url: String): String =
        url.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#')
            .substringAfter('@').substringBefore(':').lowercase().removePrefix("www.")

    private fun decode(s: String): String = runCatching { URLDecoder.decode(s, "UTF-8") }.getOrDefault(s)

    private fun cleanUrlUnsafe(input: String, depth: Int = 0): String {
        var url = input
        val frag = if ('#' in url) "#" + url.substringAfter('#') else ""
        url = url.substringBefore('#')
        val base = url.substringBefore('?')
        val query = if ('?' in url) url.substringAfter('?') else ""
        val host = host(base)
        val path = base.substringAfter("://").let { if ('/' in it) "/" + it.substringAfter('/') else "" }

        // обёртки-редиректы: google.com/url?q=…, l.facebook.com/l.php?u=…
        if (depth < 3) {
            val target = when {
                host.startsWith("google.") && path == "/url" -> param(query, "q") ?: param(query, "url")
                host == "l.facebook.com" || host == "lm.facebook.com" -> param(query, "u")
                else -> null
            }
            if (target != null && target.startsWith("http", ignoreCase = true)) return cleanUrlUnsafe(target, depth + 1)
        }

        var newBase = base
        // amazon: /ref=… в пути — трекинг
        if (host.contains("amazon.")) newBase = newBase.replace(Regex("/ref=[^/?#]*"), "")

        if (query.isEmpty()) return newBase + frag
        val kept = query.split('&').filter { part ->
            if (part.isEmpty()) return@filter false
            val key = decode(part.substringBefore('=')).lowercase()
            !isTracking(key, host, path)
        }
        return newBase + (if (kept.isEmpty()) "" else "?" + kept.joinToString("&")) + frag
    }

    private fun param(query: String, name: String): String? =
        query.split('&').firstOrNull { decode(it.substringBefore('=')).equals(name, true) }
            ?.substringAfter('=', "")?.let { decode(it) }?.takeIf { it.isNotEmpty() }

    private fun isTracking(key: String, host: String, path: String): Boolean {
        if (key in globalExact || globalPrefix.any { key.startsWith(it) }) return true
        fun h(vararg names: String) = names.any { host == it || host.endsWith(".$it") }
        return when {
            h("youtube.com", "youtu.be", "youtube-nocookie.com") -> key in youtube
            h("x.com", "twitter.com", "fxtwitter.com", "vxtwitter.com") -> key in twitter
            h("facebook.com", "fb.com", "fb.me", "messenger.com") -> key in facebook
            h("reddit.com", "redd.it") -> key in reddit
            h("spotify.com", "spoti.fi") -> key in spotify
            h("tiktok.com") -> key in tiktok
            host.contains("amazon.") || h("amzn.to", "amzn.eu") ->
                key in amazonExact || amazonPrefix.any { key.startsWith(it) }
            host.startsWith("google.") || host.contains(".google.") -> path.startsWith("/search") && key in googleSearch
            h("instagram.com") -> false
            else -> false
        }
    }
}
