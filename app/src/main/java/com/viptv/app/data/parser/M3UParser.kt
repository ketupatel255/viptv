package com.viptv.app.data.parser

import com.viptv.app.data.model.Channel
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.util.regex.Pattern

data class M3UResult(
    val channels: List<Channel>,
    val epgUrl: String? = null
)

object M3UParser {

    private val EPG_URL_PATTERN = Pattern.compile(
        "(?:x-tvg-url|url-tvg|tvg-url|epg-url|x_tvg_url|url_tvg)\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s\"']+))",
        Pattern.CASE_INSENSITIVE
    )
    private val TVG_ID_PATTERN = Pattern.compile("tvg-id\\s*=\\s*\"([^\"]*)\"|tvg-id\\s*=\\s*([^\\s,]+)", Pattern.CASE_INSENSITIVE)
    private val TVG_NAME_PATTERN = Pattern.compile("tvg-name\\s*=\\s*\"([^\"]*)\"|tvg-name\\s*=\\s*([^\\s,]+)", Pattern.CASE_INSENSITIVE)
    private val TVG_LOGO_PATTERN = Pattern.compile("tvg-logo\\s*=\\s*\"([^\"]*)\"|tvg-logo\\s*=\\s*([^\\s,]+)", Pattern.CASE_INSENSITIVE)
    private val GROUP_TITLE_PATTERN = Pattern.compile("group-title\\s*=\\s*\"([^\"]*)\"|group-title\\s*=\\s*([^\\s,]+)", Pattern.CASE_INSENSITIVE)
    private val USER_AGENT_PATTERN = Pattern.compile("(?:http-user-agent|user-agent)\\s*=\\s*\"?([^\"\\r\\n]+)\"?|\"User-Agent\"\\s*:\\s*\"([^\"]+)\"", Pattern.CASE_INSENSITIVE)
    private val COOKIE_PATTERN = Pattern.compile("(?:http-cookie|cookie)\\s*=\\s*\"?([^\"\\r\\n]+)\"?|\"Cookie\"\\s*:\\s*\"([^\"]+)\"", Pattern.CASE_INSENSITIVE)
    private val REFERRER_PATTERN = Pattern.compile("(?:http-referrer|referrer|referer)\\s*=\\s*\"?([^\"\\r\\n]+)\"?|\"Referer\"\\s*:\\s*\"([^\"]+)\"", Pattern.CASE_INSENSITIVE)
    private val ORIGIN_PATTERN = Pattern.compile("(?:http-origin|origin)\\s*=\\s*\"?([^\"\\r\\n]+)\"?|\"Origin\"\\s*:\\s*\"([^\"]+)\"", Pattern.CASE_INSENSITIVE)
    private val HTTP_HEADER_PATTERN = Pattern.compile("http-header\\s*=\\s*\"?([^\"\\r\\n]+)\"?", Pattern.CASE_INSENSITIVE)
    private val LICENSE_TYPE_PATTERN = Pattern.compile("license_type\\s*=\\s*\"?([^\"\\r\\n]+)\"?", Pattern.CASE_INSENSITIVE)
    private val LICENSE_KEY_PATTERN = Pattern.compile("license_key\\s*=\\s*\"?([^\"\\r\\n]+)\"?", Pattern.CASE_INSENSITIVE)

    private val HEADER_PAIR_SPLIT_REGEX = Regex(
        "&(?=(?i)(?:cookie|http-cookie|user-agent|http-user-agent|referer|referrer|http-referrer|http-referer|origin|http-origin|authorization|host|accept|range|content-type|%7c|\\||x-[a-z0-9-]+|[A-Za-z][A-Za-z0-9]*-[A-Za-z0-9-]+)=)"
    )

    /** Strip only matching outer quotes ("..." or '...') so inline JSON {"keys":[...]} stays intact. */
    fun unquoteOuter(raw: String): String {
        val v = raw.trim()
        if (v.length >= 2 && ((v.startsWith("\"") && v.endsWith("\"")) || (v.startsWith("'") && v.endsWith("'")))) {
            return v.substring(1, v.length - 1).trim()
        }
        return v
    }

    /** Merge multiple Cookie header strings without clobbering earlier cookie pairs. */
    fun mergeCookies(existing: String?, incoming: String): String {
        val incClean = incoming.trim()
        if (incClean.isEmpty()) return existing ?: ""
        if (existing.isNullOrBlank()) return incClean

        val merged = linkedMapOf<String, String>()
        for (src in listOf(existing, incClean)) {
            src.split(";").map { it.trim() }.filter { it.isNotEmpty() }.forEach { part ->
                val key = part.substringBefore("=").trim()
                if (key.isNotEmpty()) merged[key] = part
            }
        }
        return merged.values.joinToString("; ")
    }

    /** Split pipe/stream header query strings while keeping '&' inside Cookie/User-Agent values intact. */
    fun splitHeaderPairs(headersPart: String): List<Pair<String, String>> {
        if (headersPart.isBlank()) return emptyList()
        return headersPart.split(HEADER_PAIR_SPLIT_REGEX)
            .mapNotNull { pair ->
                val eqIdx = pair.indexOf('=')
                if (eqIdx <= 0) return@mapNotNull null
                val k = pair.substring(0, eqIdx).trim()
                val v = unquoteOuter(pair.substring(eqIdx + 1))
                if (k.isNotEmpty() && v.isNotEmpty()) k to v else null
            }
    }
    /** Split comma/semicolon/whitespace separated EPG URLs and keep valid HTTP/HTTPS URLs. */
    fun splitEpgUrls(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.split(',', ';', ' ', '\t', '\n', '\r')
            .map { it.trim().trim('"', '\'') }
            .filter { it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true) }
            .distinct()
    }

    /** Fast header-only scan to extract EPG URL(s) from #EXTM3U without parsing all channels. */
    fun extractHeaderEpgUrl(inputStream: InputStream): String? {
        return try {
            val foundUrls = linkedSetOf<String>()
            BufferedReader(InputStreamReader(inputStream, Charsets.UTF_8)).use { reader ->
                var checkedLines = 0
                while (checkedLines < 15) {
                    val raw = reader.readLine() ?: break
                    checkedLines++
                    val line = raw.trim().removePrefix("\uFEFF")
                    if (line.isEmpty()) continue
                    if (line.startsWith("#EXTM3U", ignoreCase = true) || line.contains("tvg-url", ignoreCase = true) || line.contains("url-tvg", ignoreCase = true)) {
                        foundUrls.addAll(extractEpgUrlsFromLine(line))
                    }
                    if (line.startsWith("#EXTINF", ignoreCase = true)) break
                }
            }
            if (foundUrls.isNotEmpty()) foundUrls.joinToString(",") else null
        } catch (_: Exception) {
            null
        }
    }

    private fun extractEpgUrlsFromLine(line: String): List<String> {
        val urls = linkedSetOf<String>()
        val matcher = EPG_URL_PATTERN.matcher(line)
        while (matcher.find()) {
            val value = (matcher.group(1) ?: matcher.group(2) ?: matcher.group(3) ?: "").trim()
            urls.addAll(splitEpgUrls(value))
        }
        return urls.toList()
    }

    fun parse(inputStream: InputStream): List<Channel> {
        return parsePlaylist(inputStream).channels
    }

    fun parsePlaylist(
        inputStream: InputStream,
        startingChannelNumber: Int = 101,
        providerId: Long = 1
    ): M3UResult {
        val channels = mutableListOf<Channel>()
        val discoveredEpgUrls = linkedSetOf<String>()
        val reader = BufferedReader(InputStreamReader(inputStream, Charsets.UTF_8))

        var currentTvgId = ""
        var currentTvgName = ""
        var currentLogoUrl = ""
        var currentGroup = "General"
        var currentName = ""
        var currentUserAgent: String? = null
        var currentCookie: String? = null
        var currentReferrer: String? = null
        var currentOrigin: String? = null
        val currentCustomHeaders = mutableMapOf<String, String>()
        var currentDrmType: String? = null
        var currentDrmLicenseUrl: String? = null
        var currentDrmKey: String? = null
        var channelNumber = startingChannelNumber
        var lineCount = 0

        reader.useLines { lines ->
            for (rawLine in lines) {
                lineCount++
                val line = rawLine.trim().removePrefix("\uFEFF")
                if (line.isEmpty()) continue

                if (line.startsWith("#EXTM3U", ignoreCase = true)) {
                    discoveredEpgUrls.addAll(extractEpgUrlsFromLine(line))
                } else if (line.startsWith("#EXTINF:", ignoreCase = true)) {
                    currentTvgId = extractAttribute(TVG_ID_PATTERN, line)
                    currentTvgName = extractAttribute(TVG_NAME_PATTERN, line)
                    currentLogoUrl = extractAttribute(TVG_LOGO_PATTERN, line)
                    val group = extractAttribute(GROUP_TITLE_PATTERN, line)
                    if (group.isNotEmpty()) {
                        currentGroup = group
                    }

                    // Channel Name is after the comma
                    val commaIndex = line.lastIndexOf(',')
                    currentName = if (commaIndex != -1 && commaIndex < line.length - 1) {
                        line.substring(commaIndex + 1).trim()
                    } else if (currentTvgName.isNotEmpty()) {
                        currentTvgName
                    } else {
                        "Channel $channelNumber"
                    }
                } else if (line.startsWith("#EXTHTTP:", ignoreCase = true)) {
                    val jsonStr = line.substringAfter(":").trim()
                    try {
                        val json = org.json.JSONObject(jsonStr)
                        for (key in json.keys()) {
                            val lowerKey = key.lowercase(java.util.Locale.US)
                            val value = json.optString(key, "").trim()
                            if (value.isNotEmpty()) {
                                when (lowerKey) {
                                    "cookie" -> currentCookie = value
                                    "user-agent" -> currentUserAgent = value
                                    "referer", "referrer" -> currentReferrer = value
                                    "origin" -> currentOrigin = value
                                    "headers" -> {
                                        val headersObj = json.optJSONObject(key)
                                        if (headersObj != null) {
                                            for (hKey in headersObj.keys()) {
                                                val hVal = headersObj.optString(hKey, "").trim()
                                                if (hVal.isNotEmpty()) {
                                                    when (hKey.lowercase(java.util.Locale.US)) {
                                                        "cookie" -> currentCookie = hVal
                                                        "user-agent" -> currentUserAgent = hVal
                                                        "referer", "referrer" -> currentReferrer = hVal
                                                        "origin" -> currentOrigin = hVal
                                                        else -> currentCustomHeaders[hKey] = hVal
                                                    }
                                                }
                                            }
                                        }
                                    }
                                    else -> currentCustomHeaders[key] = value
                                }
                            }
                        }
                    } catch (e: Exception) {
                        val c = extractAttribute(COOKIE_PATTERN, line)
                        if (c.isNotEmpty()) currentCookie = c
                        val u = extractAttribute(USER_AGENT_PATTERN, line)
                        if (u.isNotEmpty()) currentUserAgent = u
                        val r = extractAttribute(REFERRER_PATTERN, line)
                        if (r.isNotEmpty()) currentReferrer = r
                        val o = extractAttribute(ORIGIN_PATTERN, line)
                        if (o.isNotEmpty()) currentOrigin = o
                    }
                } else if (line.startsWith("#EXTVLCOPT:", ignoreCase = true) || line.startsWith("#KODIPROP:", ignoreCase = true)) {
                    val payload = line.substringAfter(":").trim()
                    if (payload.contains("=")) {
                        val propKey = payload.substringBefore("=").trim().lowercase(java.util.Locale.US)
                        val propVal = unquoteOuter(payload.substringAfter("="))

                        fun applyHeader(rawKey: String, rawVal: String) {
                            val cleanVal = unquoteOuter(rawVal)
                            if (cleanVal.isEmpty()) return
                            when (rawKey.trim().lowercase(java.util.Locale.US)) {
                                "cookie", "http-cookie" -> {
                                    val c = cleanVal.replace(Regex("^(?i)cookie[:\\s]+"), "").trim()
                                    if (c.isNotEmpty()) currentCookie = mergeCookies(currentCookie, c)
                                }
                                "user-agent", "http-user-agent" -> {
                                    val u = cleanVal.replace(Regex("^(?i)user-agent[:\\s]+"), "").trim()
                                    if (u.isNotEmpty()) currentUserAgent = u
                                }
                                "referer", "referrer", "http-referrer", "http-referer" -> {
                                    val r = cleanVal.replace(Regex("^(?i)referr?er[:\\s]+"), "").trim()
                                    if (r.isNotEmpty()) currentReferrer = r
                                }
                                "origin", "http-origin" -> {
                                    val o = cleanVal.replace(Regex("^(?i)origin[:\\s]+"), "").trim()
                                    if (o.isNotEmpty()) currentOrigin = o
                                }
                                else -> currentCustomHeaders[rawKey.trim()] = cleanVal
                            }
                        }

                        when {
                            propKey == "inputstream.adaptive.license_type" || propKey == "license_type" -> {
                                if (propVal.isNotEmpty()) currentDrmType = propVal
                            }
                            propKey == "inputstream.adaptive.license_key" || propKey == "license_key" -> {
                                if (propVal.isNotEmpty()) {
                                    if (propVal.startsWith("http://", ignoreCase = true) || propVal.startsWith("https://", ignoreCase = true)) {
                                        currentDrmLicenseUrl = propVal
                                    } else {
                                        currentDrmKey = propVal
                                    }
                                }
                            }
                            propKey == "inputstream.adaptive.stream_headers" ||
                                propKey == "inputstream.adaptive.manifest_headers" ||
                                propKey == "stream_headers" ||
                                propKey == "manifest_headers" -> {
                                for ((hk, hv) in splitHeaderPairs(propVal)) {
                                    applyHeader(hk, hv)
                                }
                            }
                            propKey == "http-header" -> {
                                if (propVal.contains(":")) {
                                    applyHeader(propVal.substringBefore(":"), propVal.substringAfter(":"))
                                }
                            }
                            else -> applyHeader(propKey, propVal)
                        }
                    }
                } else if (!line.startsWith("#")) {
                    // Valid stream URL
                    if (line.startsWith("http://") || line.startsWith("https://") || line.startsWith("rtmp://")) {
                        var streamUrl = line

                        // Append any extracted cookies, user-agent, referrers, origin as pipe headers if not already in URL
                        val extraHeaders = mutableListOf<String>()
                        if (!currentCookie.isNullOrEmpty() && !streamUrl.contains("cookie=", ignoreCase = true)) {
                            extraHeaders.add("cookie=$currentCookie")
                        }
                        if (!currentUserAgent.isNullOrEmpty() && !streamUrl.contains("user-agent=", ignoreCase = true)) {
                            extraHeaders.add("user-agent=$currentUserAgent")
                        }
                        if (!currentReferrer.isNullOrEmpty() && !streamUrl.contains("referer=", ignoreCase = true)) {
                            extraHeaders.add("referer=$currentReferrer")
                        }
                        if (!currentOrigin.isNullOrEmpty() && !streamUrl.contains("origin=", ignoreCase = true)) {
                            extraHeaders.add("origin=$currentOrigin")
                        }
                        for ((k, v) in currentCustomHeaders) {
                            if (!streamUrl.contains("$k=", ignoreCase = true)) {
                                extraHeaders.add("$k=$v")
                            }
                        }
                        if (extraHeaders.isNotEmpty()) {
                            streamUrl = if (streamUrl.contains("|")) {
                                "$streamUrl&${extraHeaders.joinToString("&")}"
                            } else {
                                "$streamUrl|${extraHeaders.joinToString("&")}"
                            }
                        }

                        val cleanName = if (currentName.isNotEmpty()) currentName else "Channel $channelNumber"
                        val resolvedTvgId = currentTvgId.ifEmpty { currentTvgName }
                        val channel = Channel(
                            channelNumber = channelNumber,
                            name = cleanName,
                            tvgId = resolvedTvgId,
                            logoUrl = currentLogoUrl,
                            group = currentGroup,
                            streamUrl = streamUrl,
                            userAgent = currentUserAgent,
                            drmType = currentDrmType,
                            drmLicenseUrl = currentDrmLicenseUrl,
                            drmKey = currentDrmKey,
                            orderIndex = channels.size,
                            providerId = providerId
                        )
                        channels.add(channel)
                        channelNumber++

                        // Reset temporary fields
                        currentTvgId = ""
                        currentTvgName = ""
                        currentLogoUrl = ""
                        currentGroup = "General"
                        currentName = ""
                        currentUserAgent = null
                        currentCookie = null
                        currentReferrer = null
                        currentOrigin = null
                        currentCustomHeaders.clear()
                        currentDrmType = null
                        currentDrmLicenseUrl = null
                        currentDrmKey = null
                    }
                }
            }
        }

        val resolvedEpgUrl = if (discoveredEpgUrls.isNotEmpty()) discoveredEpgUrls.joinToString(",") else null
        android.util.Log.d("M3UParser", "Parsed $lineCount lines -> ${channels.size} channels, inlineEpg=${resolvedEpgUrl ?: "none"}")
        return M3UResult(channels = channels, epgUrl = resolvedEpgUrl)
    }

    private fun extractAttribute(pattern: Pattern, line: String): String {
        val matcher = pattern.matcher(line)
        return if (matcher.find()) {
            val g1 = matcher.group(1)?.trim()
            if (!g1.isNullOrEmpty()) {
                g1
            } else if (matcher.groupCount() >= 2) {
                matcher.group(2)?.trim() ?: ""
            } else {
                ""
            }
        } else {
            ""
        }
    }
}
