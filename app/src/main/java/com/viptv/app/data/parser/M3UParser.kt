package com.viptv.app.data.parser

import com.viptv.app.data.model.Channel
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.util.regex.Pattern

object M3UParser {

    private val TVG_ID_PATTERN = Pattern.compile("tvg-id=\"([^\"]*)\"")
    private val TVG_LOGO_PATTERN = Pattern.compile("tvg-logo=\"([^\"]*)\"")
    private val GROUP_TITLE_PATTERN = Pattern.compile("group-title=\"([^\"]*)\"")
    private val USER_AGENT_PATTERN = Pattern.compile("http-user-agent=\"([^\"]*)\"")

    fun parse(inputStream: InputStream): List<Channel> {
        val channels = mutableListOf<Channel>()
        val reader = BufferedReader(InputStreamReader(inputStream, Charsets.UTF_8))

        var currentTvgId = ""
        var currentLogoUrl = ""
        var currentGroup = "General"
        var currentName = ""
        var currentUserAgent: String? = null
        var channelNumber = 101

        reader.useLines { lines ->
            for (rawLine in lines) {
                val line = rawLine.trim()
                if (line.isEmpty()) continue

                if (line.startsWith("#EXTINF:", ignoreCase = true)) {
                    currentTvgId = extractAttribute(TVG_ID_PATTERN, line)
                    currentLogoUrl = extractAttribute(TVG_LOGO_PATTERN, line)
                    val group = extractAttribute(GROUP_TITLE_PATTERN, line)
                    if (group.isNotEmpty()) {
                        currentGroup = group
                    }

                    // Channel Name is after the comma
                    val commaIndex = line.lastIndexOf(',')
                    currentName = if (commaIndex != -1 && commaIndex < line.length - 1) {
                        line.substring(commaIndex + 1).trim()
                    } else {
                        "Channel $channelNumber"
                    }
                } else if (line.startsWith("#EXTVLCOPT:", ignoreCase = true)) {
                    val ua = extractAttribute(USER_AGENT_PATTERN, line)
                    if (ua.isNotEmpty()) {
                        currentUserAgent = ua
                    }
                } else if (!line.startsWith("#")) {
                    // Valid stream URL
                    if (line.startsWith("http://") || line.startsWith("https://") || line.startsWith("rtmp://")) {
                        val cleanName = if (currentName.isNotEmpty()) currentName else "Channel $channelNumber"
                        val channel = Channel(
                            channelNumber = channelNumber,
                            name = cleanName,
                            tvgId = currentTvgId,
                            logoUrl = currentLogoUrl,
                            group = currentGroup,
                            streamUrl = line,
                            userAgent = currentUserAgent,
                            orderIndex = channelNumber
                        )
                        channels.add(channel)
                        channelNumber++

                        // Reset temporary fields
                        currentTvgId = ""
                        currentLogoUrl = ""
                        currentName = ""
                        currentUserAgent = null
                    }
                }
            }
        }

        return channels
    }

    private fun extractAttribute(pattern: Pattern, line: String): String {
        val matcher = pattern.matcher(line)
        return if (matcher.find()) {
            matcher.group(1)?.trim() ?: ""
        } else {
            ""
        }
    }
}
