package com.viptv.app.data.parser

import android.util.Log
import com.viptv.app.data.model.Channel
import com.viptv.app.data.model.EPGProgram
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.BufferedInputStream
import java.io.InputStream
import java.io.PushbackInputStream
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.regex.Pattern
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream

object XMLTVParser {

    private const val TAG = "XMLTVParser"
    private const val BATCH_SIZE = 250

    // Common channel aliases for Indian DTH/Cable/OTT names
    private val ALIASES = mapOf(
        "navbharat" to "timesnownavbharat",
        "rrepublic" to "republic",
        "republictv" to "republic",
        "9xjalwa" to "9xjalwa",
        "9xjhakas" to "9xjhakaas",
        "pitaaramovies" to "pitaara",
        "ddhimanchal" to "ddhimachal",
        "ddshayadri" to "ddsahyadri",
        "ddchhatisgarh" to "ddchhattisgarh",
        "ddyadgiri" to "ddyadagiri",
        "news24live" to "news24",
        "9xmmusic" to "9xm"
    )

    private val DATE_PATTERN = Pattern.compile(
        "^(\\d{4})(\\d{2})(\\d{2})(\\d{2})(\\d{2})(\\d{2})?(?:\\s*(Z|UTC|GMT|([+-])(\\d{2}):?(\\d{2})))?.*$",
        Pattern.CASE_INSENSITIVE
    )

    private val NOISE_TOKEN_REGEX = Regex("\\b(fhd|uhd|4k|hd|sd|hevc|vip|live|india|in)\\b")

    /** Exact lowercase alphanumeric key (e.g. "Colors HD+" -> "colorshd", "Star TV" -> "startv"). */
    fun exactClean(s: String?): String {
        if (s.isNullOrBlank()) return ""
        return s.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]"), "")
    }

    /** Normalized name stripping quality suffixes safely without corrupting "MTV", "NDTV", "TV9", etc. */
    fun cleanName(s: String?): String {
        if (s.isNullOrBlank()) return ""
        var normalized = s.lowercase(Locale.ROOT)
            .replace("+", "plus")
            .replace("&", "and")
            // Strip provider prefixes like "JIOTV+ | " or "TS | "
            .substringAfter("|")
            .trim()
        normalized = normalized.replace(NOISE_TOKEN_REGEX, " ")
        val cleaned = normalized.replace(Regex("[^a-z0-9]"), "")
        return cleaned.ifEmpty { exactClean(s) }
    }

    private fun openXmlStream(rawInputStream: InputStream): InputStream {
        val pushback = PushbackInputStream(BufferedInputStream(rawInputStream, 16384), 4)
        val header = ByteArray(4)
        val read = pushback.read(header)
        if (read > 0) {
            pushback.unread(header, 0, read)
        }

        val uncompressed: InputStream = when {
            read >= 2 && (header[0].toInt() and 0xFF) == 0x1F && (header[1].toInt() and 0xFF) == 0x8B -> {
                GZIPInputStream(BufferedInputStream(pushback, 16384))
            }
            read >= 2 && (header[0].toInt() and 0xFF) == 0x50 && (header[1].toInt() and 0xFF) == 0x4B -> {
                ZipInputStream(BufferedInputStream(pushback, 16384)).apply {
                    nextEntry
                }
            }
            else -> BufferedInputStream(pushback, 16384)
        }

        // Strip UTF-8 BOM (EF BB BF) if present before <?xml
        val bomCheck = PushbackInputStream(uncompressed, 3)
        val bom = ByteArray(3)
        val bomRead = bomCheck.read(bom)
        if (bomRead == 3 &&
            (bom[0].toInt() and 0xFF) == 0xEF &&
            (bom[1].toInt() and 0xFF) == 0xBB &&
            (bom[2].toInt() and 0xFF) == 0xBF
        ) {
            return bomCheck
        } else if (bomRead > 0) {
            bomCheck.unread(bom, 0, bomRead)
        }
        return bomCheck
    }

    suspend fun parseStream(
        rawInputStream: InputStream,
        channels: List<Channel>,
        onBatchParsed: suspend (List<EPGProgram>) -> Unit
    ): Int {
        var totalParsedCount = 0
        val inputStream = openXmlStream(rawInputStream)

        // Pre-index all enabled channels (1 key -> multiple matching Channel objects across providers/qualities)
        val channelsByTvgId = mutableMapOf<String, MutableList<Channel>>()
        val channelsByExactAlpha = mutableMapOf<String, MutableList<Channel>>()
        val channelsByFuzzyClean = mutableMapOf<String, MutableList<Channel>>()

        fun MutableMap<String, MutableList<Channel>>.addChannel(key: String, ch: Channel) {
            if (key.isEmpty()) return
            val list = getOrPut(key) { mutableListOf() }
            if (list.none { it.id == ch.id && it.channelNumber == ch.channelNumber }) {
                list.add(ch)
            }
        }

        for (ch in channels) {
            val tvgKey = ch.tvgId.trim().lowercase(Locale.ROOT)
            if (tvgKey.isNotEmpty()) {
                channelsByTvgId.addChannel(tvgKey, ch)
                channelsByExactAlpha.addChannel(exactClean(tvgKey), ch)
            }
            channelsByExactAlpha.addChannel(exactClean(ch.name), ch)
            channelsByFuzzyClean.addChannel(cleanName(ch.name), ch)
        }

        fun findMatchingChannels(rawIdOrName: String): List<Channel> {
            val key = rawIdOrName.trim().lowercase(Locale.ROOT)
            if (key.isEmpty()) return emptyList()

            val results = linkedSetOf<Channel>()
            channelsByTvgId[key]?.let { results.addAll(it) }

            val exact = exactClean(rawIdOrName)
            if (exact.isNotEmpty()) {
                channelsByExactAlpha[exact]?.let { results.addAll(it) }
                ALIASES[exact]?.let { alias ->
                    channelsByExactAlpha[alias]?.let { results.addAll(it) }
                    channelsByFuzzyClean[alias]?.let { results.addAll(it) }
                }
            }

            if (results.isEmpty()) {
                val fuzzy = cleanName(rawIdOrName)
                if (fuzzy.isNotEmpty()) {
                    channelsByFuzzyClean[fuzzy]?.let { results.addAll(it) }
                    ALIASES[fuzzy]?.let { alias ->
                        channelsByFuzzyClean[alias]?.let { results.addAll(it) }
                    }
                    // Also check reverse alias match
                    for ((k, aliasVal) in ALIASES) {
                        if (aliasVal == fuzzy) {
                            channelsByFuzzyClean[k]?.let { results.addAll(it) }
                        }
                    }
                }
            }
            return results.toList()
        }

        val epgCidToChannels = mutableMapOf<String, MutableSet<Channel>>()

        // Time window: (now - 6 hours) to (now + 48 hours)
        val now = System.currentTimeMillis()
        val minTimeCutoff = now - (6L * 3600L * 1000L)
        val maxTimeCutoff = now + (48L * 3600L * 1000L)

        val factory = XmlPullParserFactory.newInstance()
        factory.isNamespaceAware = false
        val parser = factory.newPullParser()
        parser.setInput(inputStream, "UTF-8")

        val batch = mutableListOf<EPGProgram>()
        val utcCalendar = Calendar.getInstance(TimeZone.getTimeZone("UTC"), Locale.US)

        var eventType = parser.eventType

        while (eventType != XmlPullParser.END_DOCUMENT) {
            if (eventType == XmlPullParser.START_TAG) {
                when (parser.name) {
                    "channel" -> {
                        val cid = parser.getAttributeValue(null, "id")?.trim() ?: ""
                        val displayNames = mutableListOf<String>()

                        while (true) {
                            val innerEvent = parser.next()
                            if (innerEvent == XmlPullParser.START_TAG && parser.name == "display-name") {
                                val dn = parser.nextText().trim()
                                if (dn.isNotEmpty()) displayNames.add(dn)
                            } else if (innerEvent == XmlPullParser.END_TAG && parser.name == "channel") {
                                break
                            } else if (innerEvent == XmlPullParser.END_DOCUMENT) {
                                break
                            }
                        }

                        if (cid.isNotEmpty()) {
                            val cidKey = cid.lowercase(Locale.ROOT)
                            val targetSet = epgCidToChannels.getOrPut(cidKey) { linkedSetOf() }
                            targetSet.addAll(findMatchingChannels(cid))
                            for (dn in displayNames) {
                                targetSet.addAll(findMatchingChannels(dn))
                            }
                        }
                    }

                    "programme" -> {
                        val progCid = parser.getAttributeValue(null, "channel")?.trim() ?: ""
                        val startAttr = parser.getAttributeValue(null, "start")?.trim() ?: ""
                        val stopAttr = parser.getAttributeValue(null, "stop")?.trim() ?: ""

                        val progKey = progCid.lowercase(Locale.ROOT)
                        val matchedChannels = epgCidToChannels[progKey]?.takeIf { it.isNotEmpty() }?.toList()
                            ?: findMatchingChannels(progCid)

                        if (matchedChannels.isEmpty()) {
                            skipTag(parser)
                        } else {
                            val startTime = parseDate(startAttr, utcCalendar)
                            val endTime = parseDate(stopAttr, utcCalendar)

                            if (startTime != null && endTime != null &&
                                endTime >= minTimeCutoff && startTime <= maxTimeCutoff
                            ) {
                                var title = ""
                                var desc = ""
                                var category = ""

                                while (true) {
                                    val innerEvent = parser.next()
                                    if (innerEvent == XmlPullParser.START_TAG) {
                                        when (parser.name) {
                                            "title" -> if (title.isEmpty()) title = parser.nextText()
                                            "desc" -> if (desc.isEmpty()) desc = parser.nextText()
                                            "category" -> if (category.isEmpty()) category = parser.nextText()
                                            else -> skipTag(parser)
                                        }
                                    } else if (innerEvent == XmlPullParser.END_TAG && parser.name == "programme") {
                                        break
                                    } else if (innerEvent == XmlPullParser.END_DOCUMENT) {
                                        break
                                    }
                                }

                                val cleanTitle = title.trim()
                                if (cleanTitle.isNotEmpty()) {
                                    val cleanDesc = desc.trim()
                                    val cleanCategory = category.trim()
                                    val seenNumbers = hashSetOf<Int>()
                                    for (ch in matchedChannels) {
                                        if (seenNumbers.add(ch.channelNumber)) {
                                            val program = EPGProgram(
                                                channelTvgId = ch.tvgId,
                                                channelNumber = ch.channelNumber,
                                                title = cleanTitle,
                                                description = cleanDesc,
                                                category = cleanCategory,
                                                startTime = startTime,
                                                endTime = endTime
                                            )
                                            batch.add(program)
                                            totalParsedCount++

                                            if (batch.size >= BATCH_SIZE) {
                                                onBatchParsed(batch.toList())
                                                batch.clear()
                                            }
                                        }
                                    }
                                }
                            } else {
                                skipTag(parser)
                            }
                        }
                    }
                }
            }
            eventType = parser.next()
        }

        if (batch.isNotEmpty()) {
            onBatchParsed(batch.toList())
            batch.clear()
        }

        Log.d(TAG, "Finished parsing XMLTV. Total programs matched and saved: $totalParsedCount")
        return totalParsedCount
    }

    /**
     * Parses standard XMLTV dates with or without spaces/colons/seconds/timezone offsets:
     * e.g. "20261202013000 +0530", "20261202013000+0530", "20261202013000 +05:30", "20261202013000Z"
     */
    private fun parseDate(dateStr: String, utcCal: Calendar): Long? {
        if (dateStr.isEmpty()) return null
        val matcher = DATE_PATTERN.matcher(dateStr.trim())
        if (!matcher.matches()) return null
        return try {
            val year = matcher.group(1)!!.toInt()
            val month = matcher.group(2)!!.toInt() - 1
            val day = matcher.group(3)!!.toInt()
            val hour = matcher.group(4)!!.toInt()
            val minute = matcher.group(5)!!.toInt()
            val second = matcher.group(6)?.toIntOrNull() ?: 0

            utcCal.clear()
            utcCal.set(year, month, day, hour, minute, second)
            utcCal.set(Calendar.MILLISECOND, 0)
            var utcMillis = utcCal.timeInMillis

            val signStr = matcher.group(8)
            val tzHour = matcher.group(9)?.toIntOrNull()
            val tzMin = matcher.group(10)?.toIntOrNull()
            if (signStr != null && tzHour != null && tzMin != null) {
                val offsetMillis = ((tzHour * 60L) + tzMin) * 60_000L
                // If timestamp is in local time at +0530, subtract offset to obtain UTC millis
                utcMillis = if (signStr == "+") utcMillis - offsetMillis else utcMillis + offsetMillis
            }
            utcMillis
        } catch (_: Exception) {
            null
        }
    }

    private fun skipTag(parser: XmlPullParser) {
        if (parser.eventType != XmlPullParser.START_TAG) return
        var depth = 1
        while (depth != 0) {
            when (parser.next()) {
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.START_TAG -> depth++
                XmlPullParser.END_DOCUMENT -> return
            }
        }
    }
}
