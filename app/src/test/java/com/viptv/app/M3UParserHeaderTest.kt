package com.viptv.app

import com.viptv.app.data.parser.M3UParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class M3UParserHeaderTest {

    @Test
    fun parsesAllKodiPropAndExtVlcOptDirectivesCorrectly() {
        val m3u = """
            #EXTM3U x-tvg-url="https://example.com/epg1.xml.gz,https://example.com/epg2.xml.gz"
            #EXTINF:-1 tvg-id="ch1" group-title="Sports",Channel One
            #KODIPROP:inputstream.adaptive.license_type=clearkey
            #KODIPROP:inputstream.adaptive.license_key=https://lic.example.com/key?id=123
            #EXTVLCOPT:http-user-agent=CustomTVAgent/2.0 (Android 11)
            #EXTVLCOPT:http-cookie=tok_a=st=100~exp=200&extra=1
            #KODIPROP:http-cookie=session=abc; extra_flag=yes
            https://cdn.example.com/live/stream.mpd

            #EXTINF:-1 tvg-id="ch2" group-title="Movies",Inline Json ClearKey Channel
            #KODIPROP:inputstream.adaptive.license_type=org.w3.clearkey
            #KODIPROP:inputstream.adaptive.license_key={"keys":[{"kty":"oct","k":"abcd1234","kid":"efgh5678"}],"type":"temporary"}
            #KODIPROP:inputstream.adaptive.stream_headers=User-Agent=KodiStreamUA/1.0&Cookie=tok=99&Referer=https://ref.example.com/
            https://cdn.example.com/movie/index.mpd

            #EXTINF:-1 tvg-id="ch3" group-title="Kids",Multi Hex Key Channel
            #KODIPROP:inputstream.adaptive.license_type=clearkey
            #KODIPROP:inputstream.adaptive.license_key=00112233445566778899aabbccddeeff:ffeeddccbbaa99887766554433221100,11112222333344445555666677778888:88887777666655554444333322221111
            https://cdn.example.com/kids/index.mpd
        """.trimIndent()

        val result = M3UParser.parsePlaylist(m3u.byteInputStream())
        assertEquals("https://example.com/epg1.xml.gz,https://example.com/epg2.xml.gz", result.epgUrl)
        assertEquals(3, result.channels.size)

        // Channel 1: URL license, EXTVLCOPT UA, merged cookies with '&' preserved
        val ch1 = result.channels[0]
        assertEquals("clearkey", ch1.drmType)
        assertEquals("https://lic.example.com/key?id=123", ch1.drmLicenseUrl)
        assertNull(ch1.drmKey)
        assertEquals("CustomTVAgent/2.0 (Android 11)", ch1.userAgent)

        val ch1Pipe = ch1.streamUrl.substringAfter("|")
        val ch1Pairs = M3UParser.splitHeaderPairs(ch1Pipe).toMap()
        assertEquals("CustomTVAgent/2.0 (Android 11)", ch1Pairs["user-agent"])
        assertEquals("tok_a=st=100~exp=200&extra=1; session=abc; extra_flag=yes", ch1Pairs["cookie"])

        // Channel 2: Inline W3C ClearKey JSON intact (not truncated at quotes) + stream_headers
        val ch2 = result.channels[1]
        assertEquals("org.w3.clearkey", ch2.drmType)
        assertNull(ch2.drmLicenseUrl)
        assertEquals(
            """{"keys":[{"kty":"oct","k":"abcd1234","kid":"efgh5678"}],"type":"temporary"}""",
            ch2.drmKey
        )
        assertEquals("KodiStreamUA/1.0", ch2.userAgent)
        val ch2Pairs = M3UParser.splitHeaderPairs(ch2.streamUrl.substringAfter("|")).toMap()
        assertEquals("tok=99", ch2Pairs["cookie"])
        assertEquals("https://ref.example.com/", ch2Pairs["referer"])

        // Channel 3: Multi-key ClearKey string intact
        val ch3 = result.channels[2]
        assertEquals("clearkey", ch3.drmType)
        assertTrue(ch3.drmKey!!.contains(","))
    }

    @Test
    fun parsesEntryWithoutCorruptingCookieOnEncodedPipe() {
        val sampleM3u = """
            #EXTM3U

            #EXTINF:-1 tvg-id="1260000002" group-title="Entertainment", Channel Sample
            #KODIPROP:inputstream.adaptive.license_type=clearkey
            #KODIPROP:inputstream.adaptive.license_key=https://lic.example.com/clearkey/license?id=1260000002
            #EXTVLCOPT:http-user-agent=SamplePlayer/25.02.24.8 (Android/15)
            #EXTVLCOPT:http-cookie=session_tok=exp=1796256014~acl=%2f*~hmac=abc
            #KODIPROP:http-cookie=session_tok=exp=1796256014~acl=%2f*~hmac=abc
            https://cdn.example.com/mp1/ch-1/index.mpd?session_tok=exp=1796256014~acl=%2f*~hmac=abc&|cookie=session_tok=exp=1796256014~acl=%2f*~hmac=abc&%7C=session_tok=exp=1796256014~acl=%2f*~hmac=abc
        """.trimIndent()

        val result = M3UParser.parsePlaylist(sampleM3u.byteInputStream())
        assertEquals(1, result.channels.size)
        val ch = result.channels[0]
        assertEquals("SamplePlayer/25.02.24.8 (Android/15)", ch.userAgent)
        assertEquals("https://lic.example.com/clearkey/license?id=1260000002", ch.drmLicenseUrl)

        val pairs = M3UParser.splitHeaderPairs(ch.streamUrl.substringAfter("|")).toMap()
        assertEquals("session_tok=exp=1796256014~acl=%2f*~hmac=abc", pairs["cookie"])
        assertEquals("SamplePlayer/25.02.24.8 (Android/15)", pairs["user-agent"])
    }
}
