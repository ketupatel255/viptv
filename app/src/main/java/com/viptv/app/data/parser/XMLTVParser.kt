package com.viptv.app.data.parser

import android.util.Log
import com.viptv.app.data.model.Channel
import com.viptv.app.data.model.EPGProgram
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.BufferedInputStream
import java.io.InputStream
import java.io.PushbackInputStream
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.zip.GZIPInputStream

object XMLTVParser {

    private const val TAG = "XMLTVParser"
    private const val BATCH_SIZE = 250

    // Common channel aliases for DTH/Cable Indian names
    private val ALIASES = mapOf(
        "navbharat" to "timesnownavbharat",
        "rrepublic" to "republic",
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

    fun cleanName(s: String?): String {
        if (s.isNullOrEmpty()) return ""
        var cleaned = s.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]"), "")
        val noiseWords = listOf("fhd", "hd", "tv", "channel", "live", "music", "india")
        for (w in noiseWords) {
            cleaned = cleaned.replace(w, "")
        }
        return cleaned
    }

    suspend fun parseStream(
        rawInputStream: InputStream,
        channels: List<Channel>,
        onBatchParsed: suspend (List<EPGProgram>) -> Unit
    ): Int {
        var totalParsedCount = 0

        // Auto-detect GZIP compression via magic bytes (0x1f, 0x8b)
        val pushbackStream = PushbackInputStream(rawInputStream, 2)
        val header = ByteArray(2)
        val bytesRead = pushbackStream.read(header)
        pushbackStream.unread(header, 0, bytesRead)

        val inputStream: InputStream = if (bytesRead == 2 &&
            (header[0].toInt() and 0xff == 0x1f) &&
            (header[1].toInt() and 0xff == 0x8b)
        ) {
            GZIPInputStream(BufferedInputStream(pushbackStream))
        } else {
            BufferedInputStream(pushbackStream)
        }

        // Pre-index existing channels
        val channelsByTvgId = mutableMapOf<String, Channel>()
        val channelsByCleanName = mutableMapOf<String, Channel>()

        for (ch in channels) {
            if (ch.tvgId.isNotEmpty()) {
                channelsByTvgId[ch.tvgId] = ch
            }
            val cleaned = cleanName(ch.name)
            if (cleaned.isNotEmpty()) {
                channelsByCleanName[cleaned] = ch
            }
        }

        val epgCidToChannel = mutableMapOf<String, Channel>()

        // Time window: only keep programs from (now - 6 hours) to (now + 36 hours)
        val now = System.currentTimeMillis()
        val minTimeCutoff = now - (6L * 3600L * 1000L)
        val maxTimeCutoff = now + (36L * 3600L * 1000L)

        val factory = XmlPullParserFactory.newInstance()
        factory.isNamespaceAware = false
        val parser = factory.newPullParser()
        parser.setInput(inputStream, "UTF-8")

        val batch = mutableListOf<EPGProgram>()

        val dateFormatWithTz = SimpleDateFormat("yyyyMMddHHmmss Z", Locale.US)
        val dateFormatNoTz = SimpleDateFormat("yyyyMMddHHmmss", Locale.US)
        dateFormatNoTz.timeZone = TimeZone.getTimeZone("UTC")

        var eventType = parser.eventType

        while (eventType != XmlPullParser.END_DOCUMENT) {
            if (eventType == XmlPullParser.START_TAG) {
                when (parser.name) {
                    "channel" -> {
                        val cid = parser.getAttributeValue(null, "id") ?: ""
                        var displayName = ""

                        while (true) {
                            val innerEvent = parser.next()
                            if (innerEvent == XmlPullParser.START_TAG && parser.name == "display-name") {
                                displayName = parser.nextText()
                            } else if (innerEvent == XmlPullParser.END_TAG && parser.name == "channel") {
                                break
                            } else if (innerEvent == XmlPullParser.END_DOCUMENT) {
                                break
                            }
                        }

                        if (cid.isNotEmpty()) {
                            // Match channel
                            var matched: Channel? = channelsByTvgId[cid]
                            if (matched == null && displayName.isNotEmpty()) {
                                val cleanDisp = cleanName(displayName)
                                matched = channelsByCleanName[cleanDisp]
                                if (matched == null) {
                                    // Check aliases
                                    for ((k, aliasClean) in ALIASES) {
                                        if (aliasClean == cleanDisp && channelsByCleanName.containsKey(k)) {
                                            matched = channelsByCleanName[k]
                                            break
                                        }
                                    }
                                }
                            }
                            if (matched != null) {
                                epgCidToChannel[cid] = matched
                            }
                        }
                    }

                    "programme" -> {
                        val progCid = parser.getAttributeValue(null, "channel") ?: ""
                        val startAttr = parser.getAttributeValue(null, "start") ?: ""
                        val stopAttr = parser.getAttributeValue(null, "stop") ?: ""

                        val matchedChannel = epgCidToChannel[progCid] ?: channelsByTvgId[progCid]

                        if (matchedChannel == null) {
                            skipTag(parser)
                        } else {
                            // Parse start and end timestamps
                            val startTime = parseDate(startAttr, dateFormatWithTz, dateFormatNoTz)
                            val endTime = parseDate(stopAttr, dateFormatWithTz, dateFormatNoTz)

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

                                if (title.isNotEmpty()) {
                                    val program = EPGProgram(
                                        channelTvgId = matchedChannel.tvgId,
                                        channelNumber = matchedChannel.channelNumber,
                                        title = title.trim(),
                                        description = desc.trim(),
                                        category = category.trim(),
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

    private fun parseDate(
        dateStr: String,
        withTz: SimpleDateFormat,
        noTz: SimpleDateFormat
    ): Long? {
        if (dateStr.isEmpty()) return null
        return try {
            if (dateStr.contains(" ")) {
                withTz.parse(dateStr)?.time
            } else {
                noTz.parse(dateStr)?.time
            }
        } catch (e: Exception) {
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
