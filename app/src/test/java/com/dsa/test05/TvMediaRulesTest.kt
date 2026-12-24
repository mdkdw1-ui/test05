package com.dsa.test05

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TvMediaRulesTest {

    private val base = "http://192.168.43.1:18080"

    private fun catalog(vararg pairs: Pair<String, String>): List<TvMediaItem> =
        pairs.map { TvMediaItem(it.first, it.second) }

    private fun id(n: Int): String = "vid%08d".format(n)

    // ---------------------------------------------------------------- M3U

    @Test
    fun m3uStartsWithExtM3uAndListsCurrentFirstWithProgUrls() {
        val m3u = TvMediaRules.buildM3u(
            base,
            "dQw4w9WgXcQ",
            "옌타이 바다 산책",
            catalog("abc_-123XYZ" to "두 번째 영상", "zzzzzzzzzzz" to "세 번째")
        )
        val lines = m3u.trimEnd('\n').split("\n")
        assertEquals("#EXTM3U", lines[0])
        assertEquals("#EXTINF:-1,옌타이 바다 산책", lines[1])
        assertEquals("$base/media?id=dQw4w9WgXcQ&track=prog", lines[2])
        assertEquals("#EXTINF:-1,두 번째 영상", lines[3])
        assertEquals("$base/media?id=abc_-123XYZ&track=prog", lines[4])
        assertEquals("#EXTINF:-1,세 번째", lines[5])
        assertEquals("$base/media?id=zzzzzzzzzzz&track=prog", lines[6])
        // UTF-8 직렬화 시 한글 제목이 그대로 보존됩니다.
        assertTrue(String(m3u.toByteArray(Charsets.UTF_8), Charsets.UTF_8).contains("옌타이 바다 산책"))
        assertTrue(m3u.endsWith("\n"))
    }

    @Test
    fun m3uCurrentIsFirstEvenWhenAlsoInCatalogAndNotDuplicated() {
        val m3u = TvMediaRules.buildM3u(
            base, "dQw4w9WgXcQ", "지금 재생",
            catalog("aaa_-123XYZ" to "앞 영상", "dQw4w9WgXcQ" to "목록의 같은 영상", "bbb_-123XYZ" to "뒤 영상")
        )
        val urls = m3u.split("\n").filter { it.startsWith("http") }
        assertEquals(3, urls.size)
        assertTrue(urls[0].contains("id=dQw4w9WgXcQ"))
        assertTrue(urls[1].contains("id=aaa_-123XYZ"))
        assertTrue(urls[2].contains("id=bbb_-123XYZ"))
        assertEquals(1, m3u.split("id=dQw4w9WgXcQ").size - 1)
        assertTrue(m3u.contains("#EXTINF:-1,지금 재생"))
        assertFalse(m3u.contains("목록의 같은 영상"))
    }

    @Test
    fun m3uLimitsCatalogTo60AndSkipsInvalidIds() {
        val items = ArrayList<TvMediaItem>()
        items.add(TvMediaItem("invalid", "잘못된 ID"))
        items.add(TvMediaItem("../etc/passwd", "경로 주입"))
        for (i in 1..70) items.add(TvMediaItem(id(i), "영상 $i"))
        val m3u = TvMediaRules.buildM3u(base, "", "", items)
        val urls = m3u.split("\n").filter { it.startsWith("http") }
        assertEquals(60, urls.size)
        assertTrue(urls.first().contains("id=${id(1)}"))
        assertTrue(urls.last().contains("id=${id(60)}"))
        assertFalse(m3u.contains("invalid"))
        assertFalse(m3u.contains("passwd"))

        // 현재 영상은 catalog 60개와 별도로 맨 위에 추가됩니다.
        val withCurrent = TvMediaRules.buildM3u(base, "dQw4w9WgXcQ", "현재", items)
        val urlsWithCurrent = withCurrent.split("\n").filter { it.startsWith("http") }
        assertEquals(61, urlsWithCurrent.size)
        assertTrue(urlsWithCurrent.first().contains("id=dQw4w9WgXcQ"))
    }

    @Test
    fun m3uSanitizesNewlinesAndControlCharsInTitle() {
        val m3u = TvMediaRules.buildM3u(
            base, "dQw4w9WgXcQ", "첫 줄\n둘째 줄\r\t셋째\u0000끝",
            catalog("abc_-123XYZ" to "제목\n#EXTM3U\n악의")
        )
        val lines = m3u.trimEnd('\n').split("\n")
        // 헤더 1 + (EXTINF+URL)*2 = 5줄만 있어야 합니다.
        assertEquals(5, lines.size)
        assertEquals("#EXTINF:-1,첫 줄 둘째 줄 셋째 끝", lines[1])
        assertEquals("#EXTINF:-1,제목 #EXTM3U 악의", lines[3])
        assertEquals(1, lines.count { it == "#EXTM3U" })
    }

    @Test
    fun m3uWithNoCurrentOrCatalogIsHeaderOnlyAndBlankTitleFallsBackToId() {
        assertEquals("#EXTM3U\n", TvMediaRules.buildM3u(base, "", "", emptyList()))
        val m3u = TvMediaRules.buildM3u(base, "dQw4w9WgXcQ", "   ", emptyList())
        assertTrue(m3u.contains("#EXTINF:-1,dQw4w9WgXcQ"))
        assertEquals(
            "$base/media?id=dQw4w9WgXcQ&track=prog",
            TvMediaRules.mediaUrl("$base/", "dQw4w9WgXcQ")
        )
        assertEquals("$base/playlist.m3u", TvMediaRules.playlistUrl("$base/"))
    }

    @Test
    fun m3uUsesClientConnectedBaseUrlAndProgTrack() {
        val m3u = TvMediaRules.buildM3u("http://10.0.0.7:18080/", "abc_-123XYZ", "t", emptyList())
        assertEquals("#EXTM3U\n#EXTINF:-1,t\nhttp://10.0.0.7:18080/media?id=abc_-123XYZ&track=prog\n", m3u)
        assertEquals(
            "http://10.0.0.7:18080/media?id=abc_-123XYZ&track=audio",
            TvMediaRules.mediaUrl("http://10.0.0.7:18080", "abc_-123XYZ", "audio")
        )
    }

    // ---------------------------------------------------------------- DLNA XML

    private fun assertWellFormed(name: String, xml: String) {
        val f = javax.xml.parsers.DocumentBuilderFactory.newInstance()
        f.isNamespaceAware = true
        try {
            f.newDocumentBuilder().parse(xml.toByteArray(Charsets.UTF_8).inputStream())
        } catch (e: Exception) {
            throw AssertionError("$name is not well-formed: ${e.message}\n$xml", e)
        }
    }

    @Test
    fun allDlnaXmlOutputsAreWellFormedXml() {
        assertWellFormed("deviceXml", TvMediaRules.deviceXml(base))
        assertWellFormed("cdsScpdXml", TvMediaRules.cdsScpdXml())
        assertWellFormed("cmScpdXml", TvMediaRules.cmScpdXml())
        assertWellFormed("didlLite", TvMediaRules.didlLite(base, listOf(TvMediaItem("dQw4w9WgXcQ", "제목 <b>&\"'</b>"))))

        val browseBody = "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\"><s:Body>" +
            "<u:Browse xmlns:u=\"${TvMediaRules.CDS_SERVICE_TYPE}\"><ObjectID>0</ObjectID></u:Browse></s:Body></s:Envelope>"
        assertWellFormed(
            "soapBrowse",
            TvMediaRules.soapBrowseResponse(
                "\"${TvMediaRules.CDS_SERVICE_TYPE}#Browse\"", browseBody, base, "dQw4w9WgXcQ", "제목 & <b>\"'</b>",
                catalog("abc_-123XYZ" to "목록 <2> & 'x'")
            )
        )
        val cmBody = "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\"><s:Body>" +
            "<u:GetProtocolInfo xmlns:u=\"${TvMediaRules.CM_SERVICE_TYPE}\"/></s:Body></s:Envelope>"
        assertWellFormed("soapCm", TvMediaRules.soapConnectionManagerResponse(null, cmBody))
        assertWellFormed("soapFault", TvMediaRules.soapFault(401, "Invalid <Action> & 'x'"))
    }

    @Test
    fun escXmlEscapesAllFiveXmlEntities() {
        assertEquals("a &amp; b &lt; c &gt; d &quot;e&quot; &apos;f&apos;", TvMediaRules.escXml("a & b < c > d \"e\" 'f'"))
        assertEquals("평범한 제목 123", TvMediaRules.escXml("평범한 제목 123"))
    }

    @Test
    fun deviceXmlDescribesUpnpMediaServerWithBothServicesAndDlnaDoc() {
        val xml = TvMediaRules.deviceXml("$base/")
        assertTrue(xml.startsWith("<?xml version=\"1.0\" encoding=\"utf-8\"?>"))
        assertTrue(xml.contains("<deviceType>${TvMediaRules.DEVICE_TYPE}</deviceType>"))
        assertTrue(xml.contains("<friendlyName>여행 동영상 TV</friendlyName>"))
        assertTrue(xml.contains("<serviceType>${TvMediaRules.CDS_SERVICE_TYPE}</serviceType>"))
        assertTrue(xml.contains("<serviceType>${TvMediaRules.CM_SERVICE_TYPE}</serviceType>"))
        assertTrue(xml.contains("<SCPDURL>/dlna/cds.xml</SCPDURL>"))
        assertTrue(xml.contains("<controlURL>/dlna/control/cds</controlURL>"))
        assertTrue(xml.contains("<SCPDURL>/dlna/cm.xml</SCPDURL>"))
        assertTrue(xml.contains("<controlURL>/dlna/control/cm</controlURL>"))
        assertTrue(xml.contains("<UDN>${TvMediaRules.UDN}</UDN>"))
        assertTrue(xml.contains("<presentationURL>$base/</presentationURL>"))
        assertTrue(xml.contains("X_DLNADOC"))
    }

    @Test
    fun scpdXmlsContainRequiredActions() {
        val cds = TvMediaRules.cdsScpdXml()
        assertTrue(cds.contains("<name>Browse</name>"))
        listOf("ObjectID", "BrowseFlag", "StartingIndex", "RequestedCount", "Result", "NumberReturned", "TotalMatches", "UpdateID")
            .forEach { assertTrue("cds missing $it", cds.contains("<name>$it</name>")) }
        assertTrue(cds.contains("GetSearchCapabilities"))
        assertTrue(cds.contains("GetSystemUpdateID"))

        val cm = TvMediaRules.cmScpdXml()
        assertTrue(cm.contains("<name>GetProtocolInfo</name>"))
        assertTrue(cm.contains("<name>Source</name>"))
        assertTrue(cm.contains("<name>Sink</name>"))
        assertTrue(cm.contains("<name>GetCurrentConnectionIDs</name>"))
    }

    @Test
    fun didlLiteEscapesTitlesAndUsesVideoMp4ProtocolWithProgUrl() {
        val xml = TvMediaRules.didlLite(
            base,
            listOf(TvMediaItem("dQw4w9WgXcQ", "제목 <b>&\"'</b>"))
        )
        assertTrue(xml.startsWith("<DIDL-Lite"))
        assertTrue(xml.contains("<item id=\"video:dQw4w9WgXcQ\" parentID=\"0\" restricted=\"1\">"))
        assertTrue(xml.contains("<dc:title>제목 &lt;b&gt;&amp;&quot;&apos;&lt;/b&gt;</dc:title>"))
        assertTrue(xml.contains("<upnp:class>object.item.videoItem</upnp:class>"))
        assertTrue(xml.contains("<res protocolInfo=\"http-get:*:video/mp4:*\">"))
        assertTrue(xml.contains("$base/media?id=dQw4w9WgXcQ&amp;track=prog</res>"))
        assertFalse(xml.contains("&track=prog</res>"))
    }

    @Test
    fun browseDidlPageAppliesPagingAndReportsTotals() {
        val items = (1..10).map { TvMediaItem(id(it), "영상 $it") }
        val page = TvMediaRules.browseDidlPage(base, "", "", items, startingIndex = 2, requestedCount = 3)
        assertEquals(10, page.total)
        assertEquals(3, page.returned)
        assertEquals(3, Regex("<item ").findAll(page.xml).count())
        assertTrue(page.xml.contains("video:${id(3)}"))
        assertFalse(page.xml.contains("video:${id(2)}\""))
        assertFalse(page.xml.contains("video:${id(6)}"))

        val all = TvMediaRules.browseDidlPage(base, "dQw4w9WgXcQ", "현재", items)
        assertEquals(11, all.total)
        assertEquals(11, all.returned)
        assertTrue(all.xml.indexOf("video:dQw4w9WgXcQ") < all.xml.indexOf("video:${id(1)}"))
    }

    @Test
    fun soapBrowseResponseContainsEscapedDidlAndCounts() {
        val body = """
            <?xml version="1.0"?>
            <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body>
            <u:Browse xmlns:u="${TvMediaRules.CDS_SERVICE_TYPE}">
            <ObjectID>0</ObjectID><BrowseFlag>BrowseDirectChildren</BrowseFlag><Filter>*</Filter>
            <StartingIndex>0</StartingIndex><RequestedCount>0</RequestedCount><SortCriteria></SortCriteria>
            </u:Browse></s:Body></s:Envelope>
        """.trimIndent()
        val soap = TvMediaRules.soapBrowseResponse(
            "\"${TvMediaRules.CDS_SERVICE_TYPE}#Browse\"", body, base, "dQw4w9WgXcQ", "현재 영상",
            catalog("abc_-123XYZ" to "두 번째 & <제목>")
        )
        assertTrue(soap.contains("<u:BrowseResponse xmlns:u=\"${TvMediaRules.CDS_SERVICE_TYPE}\">"))
        assertTrue(soap.contains("<NumberReturned>2</NumberReturned>"))
        assertTrue(soap.contains("<TotalMatches>2</TotalMatches>"))
        assertTrue(soap.contains("<UpdateID>1</UpdateID>"))
        // DIDL-Lite 은 Result 안에서 XML 이스케이프되어야 합니다.
        assertTrue(soap.contains("&lt;DIDL-Lite"))
        assertTrue(soap.contains("&lt;dc:title&gt;현재 영상&lt;/dc:title&gt;"))
        assertTrue(soap.contains("두 번째 &amp;amp; &amp;lt;제목&amp;gt;"))
        assertTrue(soap.contains("id=dQw4w9WgXcQ&amp;amp;track=prog"))
        assertFalse(soap.contains("<DIDL-Lite"))
    }

    @Test
    fun soapBrowseResponseEscapesHostileTitleSoapStaysWellFormed() {
        val body = "<s:Envelope><s:Body><u:Browse><ObjectID>0</ObjectID></u:Browse></s:Body></s:Envelope>"
        val soap = TvMediaRules.soapBrowseResponse(
            null, body, base, "dQw4w9WgXcQ", "제목</Result><evil attr='1'>",
            catalog()
        )
        // DIDL 단계에서 한 번, Result 문자열로 한 번 더 이스케이프되어 원문 그대로는 나오지 않습니다.
        assertTrue(soap.contains("&amp;lt;/Result&amp;gt;"))
        assertTrue(soap.contains("&amp;lt;evil attr=&amp;apos;1&amp;apos;&amp;gt;"))
        assertFalse(soap.contains("</Result><evil"))
        assertFalse(soap.contains("<evil"))
        // Result 여는/닫는 태그는 정확히 한 쌍만 존재합니다.
        assertEquals(1, Regex("</Result>").findAll(soap).count())
    }

    @Test
    fun soapBrowseNonZeroObjectIdReturnsEmptyResultAndInvalidActionReturnsFault() {
        val nonZero = "<s:Envelope><s:Body><u:Browse><ObjectID>folder-5</ObjectID></u:Browse></s:Body></s:Envelope>"
        val empty = TvMediaRules.soapBrowseResponse(
            "\"${TvMediaRules.CDS_SERVICE_TYPE}#Browse\"", nonZero, base, "dQw4w9WgXcQ", "현재",
            catalog("abc_-123XYZ" to "두 번째")
        )
        assertTrue(empty.contains("<NumberReturned>0</NumberReturned>"))
        assertTrue(empty.contains("<TotalMatches>0</TotalMatches>"))

        val fault = TvMediaRules.soapBrowseResponse("urn:x#DestroySystem", "<x/>", base, "", "", emptyList())
        assertTrue(fault.contains("<faultstring>UPnPError</faultstring>"))
        assertTrue(fault.contains("<errorCode>401</errorCode>"))
    }

    @Test
    fun detectSoapActionUsesHeaderFirstThenBodyTag() {
        assertEquals(
            "Browse",
            TvMediaRules.detectSoapAction("\"${TvMediaRules.CDS_SERVICE_TYPE}#Browse\"", "")
        )
        assertEquals(
            "GetProtocolInfo",
            TvMediaRules.detectSoapAction(null, "<s:Envelope><s:Body><u:GetProtocolInfo xmlns:u=\"x\"></u:GetProtocolInfo></s:Body></s:Envelope>")
        )
        assertEquals("", TvMediaRules.detectSoapAction(null, "<s:Envelope/>"))
    }

    @Test
    fun soapConnectionManagerProtocolInfoAndFault() {
        val getInfo = "<s:Envelope><s:Body><u:GetProtocolInfo xmlns:u=\"${TvMediaRules.CM_SERVICE_TYPE}\"/></s:Body></s:Envelope>"
        val soap = TvMediaRules.soapConnectionManagerResponse(null, getInfo)
        assertTrue(soap.contains("<u:GetProtocolInfoResponse xmlns:u=\"${TvMediaRules.CM_SERVICE_TYPE}\">"))
        assertTrue(soap.contains("<Source>${TvMediaRules.PROTOCOL_INFO_SOURCE}</Source>"))
        assertTrue(soap.contains("http-get:*:video/mp4:*"))
        assertTrue(soap.contains("<Sink></Sink>"))

        val connIds = "<s:Envelope><s:Body><u:GetCurrentConnectionIDs/></s:Body></s:Envelope>"
        assertTrue(TvMediaRules.soapConnectionManagerResponse(null, connIds).contains("<ConnectionIDs>0</ConnectionIDs>"))

        val fault = TvMediaRules.soapConnectionManagerResponse("\"x#Nope\"", "")
        assertTrue(fault.contains("<errorCode>401</errorCode>"))
    }

    // ---------------------------------------------------------------- SSDP

    private fun mSearch(st: String): String =
        "M-SEARCH * HTTP/1.1\r\n" +
            "HOST: 239.255.255.250:1900\r\n" +
            "MAN: \"ssdp:discover\"\r\n" +
            "MX: 1\r\n" +
            "ST: $st\r\n\r\n"

    @Test
    fun ssdpSearchForContentDirectoryReturnsLocationAndUsn() {
        val replies = TvMediaRules.ssdpSearchResponses(
            mSearch(TvMediaRules.CDS_SERVICE_TYPE), base, bootId = 7
        )
        assertEquals(1, replies.size)
        val r = replies[0]
        assertTrue(r.startsWith("HTTP/1.1 200 OK\r\n"))
        assertTrue(r.contains("LOCATION: $base/dlna/device.xml\r\n"))
        assertTrue(r.contains("ST: ${TvMediaRules.CDS_SERVICE_TYPE}\r\n"))
        assertTrue(r.contains("USN: ${TvMediaRules.UDN}::${TvMediaRules.CDS_SERVICE_TYPE}\r\n"))
        assertTrue(r.contains("EXT:\r\n"))
        assertTrue(r.contains("CACHE-CONTROL: max-age=1800\r\n"))
        assertTrue(r.contains("BOOTID.UPNP.ORG: 7\r\n"))
        assertTrue(r.endsWith("\r\n\r\n"))
    }

    @Test
    fun ssdpSearchAllReturnsAllTargetsAndIgnoresUnrelatedRequests() {
        val all = TvMediaRules.ssdpSearchResponses(mSearch("ssdp:all"), base)
        assertEquals(5, all.size)
        assertTrue(all.any { it.contains("ST: upnp:rootdevice\r\n") && it.contains("USN: ${TvMediaRules.UDN}::upnp:rootdevice\r\n") })
        assertTrue(all.any { it.contains("ST: ${TvMediaRules.UDN}\r\n") })
        assertTrue(all.any { it.contains("ST: ${TvMediaRules.DEVICE_TYPE}\r\n") })
        assertTrue(all.any { it.contains("ST: ${TvMediaRules.CDS_SERVICE_TYPE}\r\n") })
        assertTrue(all.any { it.contains("ST: ${TvMediaRules.CM_SERVICE_TYPE}\r\n") })

        assertEquals(1, TvMediaRules.ssdpSearchResponses(mSearch("upnp:rootdevice"), base).size)
        assertTrue(TvMediaRules.ssdpSearchResponses(mSearch("urn:schemas-upnp-org:service:AVTransport:1"), base).isEmpty())
        assertTrue(TvMediaRules.ssdpSearchResponses("NOTIFY * HTTP/1.1\r\nNT: upnp:rootdevice\r\n", base).isEmpty())
        assertTrue(TvMediaRules.ssdpSearchResponses("M-SEARCH * HTTP/1.1\r\nST: ssdp:all\r\n\r\n", base).isEmpty())
        assertTrue(TvMediaRules.ssdpSearchResponses("", base).isEmpty())
    }

    @Test
    fun ssdpNotifyAliveHasLocationAndByebyeDoesNot() {
        val alive = TvMediaRules.ssdpNotify(true, TvMediaRules.CDS_SERVICE_TYPE, base)
        assertTrue(alive.startsWith("NOTIFY * HTTP/1.1\r\n"))
        assertTrue(alive.contains("HOST: 239.255.255.250:1900\r\n"))
        assertTrue(alive.contains("LOCATION: $base/dlna/device.xml\r\n"))
        assertTrue(alive.contains("NT: ${TvMediaRules.CDS_SERVICE_TYPE}\r\n"))
        assertTrue(alive.contains("NTS: ssdp:alive\r\n"))
        assertTrue(alive.contains("USN: ${TvMediaRules.UDN}::${TvMediaRules.CDS_SERVICE_TYPE}\r\n"))

        val bye = TvMediaRules.ssdpNotify(false, TvMediaRules.ROOT_DEVICE_TYPE, base)
        assertTrue(bye.contains("NTS: ssdp:byebye\r\n"))
        assertTrue(bye.contains("NT: upnp:rootdevice\r\n"))
        assertFalse(bye.contains("LOCATION:"))
        assertFalse(bye.contains("ssdp:alive"))
    }

    // ---------------------------------------------------------------- HTTP 메서드 허용 범위

    @Test
    fun postIsAllowedOnlyForDlnaControlPaths() {
        assertTrue(TvMediaRules.isMethodAllowed("GET", "/"))
        assertTrue(TvMediaRules.isMethodAllowed("GET", "/playlist.m3u"))
        assertTrue(TvMediaRules.isMethodAllowed("HEAD", "/playlist.m3u"))
        assertTrue(TvMediaRules.isMethodAllowed("GET", "/dlna/device.xml"))
        assertTrue(TvMediaRules.isMethodAllowed("POST", "/dlna/control/cds"))
        assertTrue(TvMediaRules.isMethodAllowed("POST", "/dlna/control/cm"))
        assertTrue(TvMediaRules.isMethodAllowed("post", "/dlna/control/other"))

        assertFalse(TvMediaRules.isMethodAllowed("POST", "/"))
        assertFalse(TvMediaRules.isMethodAllowed("POST", "/watch"))
        assertFalse(TvMediaRules.isMethodAllowed("POST", "/media"))
        assertFalse(TvMediaRules.isMethodAllowed("POST", "/api/status"))
        assertFalse(TvMediaRules.isMethodAllowed("POST", "/playlist.m3u"))
        assertFalse(TvMediaRules.isMethodAllowed("POST", "/dlna/device.xml"))
        assertFalse(TvMediaRules.isMethodAllowed("POST", "/dlna/control"))
        assertFalse(TvMediaRules.isMethodAllowed("PUT", "/dlna/control/cds"))
        assertFalse(TvMediaRules.isMethodAllowed("DELETE", "/dlna/control/cds"))
    }

    @Test
    fun isDlnaControlPathBoundaries() {
        assertTrue(TvMediaRules.isDlnaControlPath("/dlna/control/cds"))
        assertTrue(TvMediaRules.isDlnaControlPath("/dlna/control/cm"))
        assertTrue(TvMediaRules.isDlnaControlPath("/dlna/control/x"))
        assertFalse(TvMediaRules.isDlnaControlPath("/dlna/control"))
        assertFalse(TvMediaRules.isDlnaControlPath("/dlna/device.xml"))
        assertFalse(TvMediaRules.isDlnaControlPath("/dlna/controlx"))
        assertFalse(TvMediaRules.isDlnaControlPath("/"))
    }

    // ---------------------------------------------------------------- TvHotspotConfig

    @Test
    fun tvHotspotConfigDefaultsPreferProgressiveForTvOn() {
        val cfg = TvHotspotConfig()
        assertFalse(cfg.enabled)
        assertFalse(cfg.shareMyInternetHotspot)
        assertEquals(18080, cfg.port)
        assertTrue(cfg.preferProgressiveForTv)
        assertTrue(TvHotspotConfig.DEFAULT_PREFER_PROGRESSIVE_FOR_TV)
        assertFalse(TvHotspotConfig(enabled = true, preferProgressiveForTv = false).preferProgressiveForTv)
    }

    @Test
    fun tvHotspotConfigCodecRoundTripsPreferProgressiveAndDefaultsMissingToOn() {
        val off = TvHotspotConfig(enabled = true, shareMyInternetHotspot = true, port = 18090, preferProgressiveForTv = false)
        val map = TvHotspotConfigCodec.toPrefsMap(off)
        assertEquals(true, map[TvHotspotConfigCodec.KEY_ENABLED])
        assertEquals(true, map[TvHotspotConfigCodec.KEY_SHARE_MY_INTERNET_HOTSPOT])
        assertEquals(18090, map[TvHotspotConfigCodec.KEY_PORT])
        assertEquals(false, map[TvHotspotConfigCodec.KEY_PREFER_PROGRESSIVE_FOR_TV])
        assertEquals(off, TvHotspotConfigCodec.fromPrefsMap(map))
        assertEquals("prefer_progressive_for_tv", TvHotspotConfigCodec.KEY_PREFER_PROGRESSIVE_FOR_TV)

        val legacy = mapOf(
            TvHotspotConfigCodec.KEY_ENABLED to true,
            TvHotspotConfigCodec.KEY_PORT to 18080
        )
        val restored = TvHotspotConfigCodec.fromPrefsMap(legacy)
        assertTrue(restored.enabled)
        assertFalse(restored.shareMyInternetHotspot)
        assertTrue("저장값 없는 구버전은 기본 ON", restored.preferProgressiveForTv)
        assertEquals(off, TvHotspotConfigCodec.fromPrefs(true, true, 18090, false))
        assertTrue(TvHotspotConfigCodec.fromPrefs(false, false, 18080, null).preferProgressiveForTv)
    }

    @Test
    fun tvHotspotConfigCodecSanitizesPort() {
        assertEquals(18080, TvHotspotConfigCodec.sanitizePort(80))
        assertEquals(18080, TvHotspotConfigCodec.sanitizePort(70000))
        assertEquals(18080, TvHotspotConfigCodec.sanitizePort(1080))
        assertEquals(18080, TvHotspotConfigCodec.sanitizePort(-1))
        assertEquals(18111, TvHotspotConfigCodec.sanitizePort(18111))
        assertEquals(18080, TvHotspotConfigCodec.fromPrefsMap(mapOf(TvHotspotConfigCodec.KEY_PORT to 99999)).port)
    }

    // ---------------------------------------------------------------- StreamSelector.selectProgressive

    private fun pFormat(itag: Int, height: Int, url: String = "https://rr1.googlevideo.com/videoplayback?itag=$itag", cipher: String = "", mime: String = "video/mp4; codecs=\"avc1.64001F, mp4a.40.2\""): JSONObject =
        JSONObject().apply {
            put("itag", itag); put("url", url); put("signatureCipher", cipher); put("cipher", "")
            put("mimeType", mime); put("bitrate", height * 2000); put("width", height * 16 / 9); put("height", height)
            put("fps", 30); put("qualityLabel", "${height}p"); put("audioQuality", "")
            put("audioSampleRate", ""); put("contentLength", "1000000"); put("approxDurationMs", "60000")
        }

    private fun vFormat(itag: Int, height: Int, codec: String = "avc1.640028"): JSONObject =
        JSONObject().apply {
            put("itag", itag); put("url", "https://rr1.googlevideo.com/videoplayback?itag=$itag")
            put("signatureCipher", ""); put("cipher", "")
            put("mimeType", "video/mp4; codecs=\"$codec\""); put("bitrate", 3_000_000); put("width", height * 16 / 9)
            put("height", height); put("fps", 30); put("qualityLabel", "${height}p")
            put("audioQuality", ""); put("audioSampleRate", ""); put("contentLength", "1000000"); put("approxDurationMs", "60000")
        }

    private fun aFormat(itag: Int = 140): JSONObject =
        JSONObject().apply {
            put("itag", itag); put("url", "https://rr1.googlevideo.com/videoplayback?itag=$itag")
            put("signatureCipher", ""); put("cipher", ""); put("mimeType", "audio/mp4; codecs=\"mp4a.40.2\"")
            put("bitrate", 128_000); put("width", 0); put("height", 0); put("fps", 0); put("qualityLabel", "")
            put("audioQuality", "AUDIO_QUALITY_MEDIUM"); put("audioSampleRate", "48000")
            put("contentLength", "100000"); put("approxDurationMs", "60000")
        }

    private fun playerJson(formats: List<JSONObject>, adaptive: List<JSONObject>, status: String = "OK"): String =
        JSONObject().apply {
            put("playabilityStatus", JSONObject().put("status", status).put("reason", ""))
            put("videoDetails", JSONObject().put("videoId", "dQw4w9WgXcQ"))
            put("streamingData", JSONObject().apply {
                put("formats", JSONArray(formats))
                put("adaptiveFormats", JSONArray(adaptive))
            })
        }.toString()

    @Test
    fun selectProgressivePicksHighestPlainMuxedFormatWithoutChangingPhoneSelection() {
        val json = playerJson(
            formats = listOf(
                pFormat(18, 360),
                pFormat(22, 720),
                pFormat(43, 360, url = "https://rr1.googlevideo.com/videoplayback?itag=43", mime = "video/webm; codecs=\"vp8, vorbis\""),
                pFormat(137, 1080, url = "", cipher = "s=abc")
            ),
            adaptive = listOf(vFormat(137, 1080), aFormat(140))
        )
        val prog = StreamSelector.selectProgressive(json)
        assertNotNull(prog)
        prog!!
        assertEquals(720, prog.height)
        assertEquals("720p", prog.qualityLabel)
        assertEquals("avc1", prog.codec)
        assertTrue(prog.url.contains("itag=22"))
        assertEquals(listOf(720, 360), prog.qualities.map { it.height })

        // 폰 재생 선택은 기존처럼 적응형 Merged 최고 화질 그대로입니다.
        val phone = StreamSelector.select(json)
        assertTrue(phone is StreamSelection.Merged)
        assertEquals(1080, (phone as StreamSelection.Merged).height)
    }

    @Test
    fun selectProgressiveReturnsNullWithoutPlainMuxedFormat() {
        val onlyAdaptive = playerJson(formats = emptyList(), adaptive = listOf(vFormat(137, 1080), aFormat(140)))
        assertNull(StreamSelector.selectProgressive(onlyAdaptive))

        val cipherOnly = playerJson(
            formats = listOf(pFormat(22, 720, url = "", cipher = "s=abc")),
            adaptive = listOf(vFormat(137, 1080), aFormat(140))
        )
        assertNull(StreamSelector.selectProgressive(cipherOnly))

        val notOk = playerJson(formats = listOf(pFormat(22, 720)), adaptive = emptyList(), status = "LOGIN_REQUIRED")
        assertNull(StreamSelector.selectProgressive(notOk))
        assertNull(StreamSelector.selectProgressive("{not json"))
        assertNull(StreamSelector.selectProgressive(null))
    }

    // ---------------------------------------------------------------- PhoneInnerTubeResolver.progressive 후보

    @Test
    fun phoneInnerTubeSuccessCarriesProgressiveCandidateForTvWithoutChangingSelection() {
        val body = playerJson(
            formats = listOf(pFormat(18, 360, url = "https://rr1.googlevideo.com/videoplayback?itag=18&sig=PROG_SECRET_18")),
            adaptive = listOf(
                vFormat(137, 1080).put("url", "https://rr1.googlevideo.com/videoplayback?itag=137&sig=VIDEO_SECRET_137"),
                aFormat(140).put("url", "https://rr1.googlevideo.com/videoplayback?itag=140&sig=AUDIO_SECRET_140")
            )
        )
        val outcome = PhoneInnerTubeResolver.evaluateResponse(
            body, null, 120L, PhoneInnerTubeResolver.CLIENTS[0]
        )
        assertTrue(outcome is PhoneInnerTubeOutcome.Success)
        val ok = outcome as PhoneInnerTubeOutcome.Success
        // 폰 재생 선택·진단 토큰은 그대로(1080p merged).
        assertEquals("merged", ok.kind)
        assertEquals(1080, ok.height)
        assertTrue(ok.selection is StreamSelection.Merged)
        assertEquals("OK_1080p_120ms", PhoneInnerTubeResolver.diagToken(ok))

        // TV 용 단일 MP4 후보가 360p progressive 로 함께 담깁니다.
        val prog = ok.progressive
        assertNotNull(prog)
        prog!!
        assertEquals(360, prog.height)
        assertEquals(StreamSource.PHONE, prog.source)
        assertTrue(prog.url.contains("itag=18"))
        // 안전 헤더만 들어가고 쿠키·스트림 비밀값은 없습니다.
        assertEquals(setOf("User-Agent", "Origin", "Referer"), prog.httpHeaders.keys)
        assertFalse(prog.httpHeaders.values.joinToString(" ").contains("PROG_SECRET"))
        assertFalse(prog.httpHeaders.values.joinToString(" ").contains("Cookie"))
    }

    @Test
    fun phoneInnerTubeSuccessWithoutPlainProgressiveHasNullCandidate() {
        val body = playerJson(
            formats = emptyList(),
            adaptive = listOf(
                vFormat(137, 1080).put("url", "https://rr1.googlevideo.com/videoplayback?itag=137&sig=VIDEO_SECRET_137"),
                aFormat(140).put("url", "https://rr1.googlevideo.com/videoplayback?itag=140&sig=AUDIO_SECRET_140")
            )
        )
        val outcome = PhoneInnerTubeResolver.evaluateResponse(body, null, 50L, PhoneInnerTubeResolver.CLIENTS[0])
        val ok = outcome as PhoneInnerTubeOutcome.Success
        assertEquals("merged", ok.kind)
        assertNull(ok.progressive)

        // 선택 자체가 Progressive면 후보도 같은 선택을 가리킵니다.
        val progBody = playerJson(
            formats = listOf(pFormat(22, 720, url = "https://rr1.googlevideo.com/videoplayback?itag=22&sig=PROG_SECRET_22")),
            adaptive = emptyList()
        )
        val progOk = PhoneInnerTubeResolver.evaluateResponse(progBody, null, 80L, PhoneInnerTubeResolver.CLIENTS[0]) as PhoneInnerTubeOutcome.Success
        assertEquals("progressive", progOk.kind)
        assertEquals(720, progOk.height)
        assertNotNull(progOk.progressive)
        assertEquals(720, progOk.progressive!!.height)
        assertTrue(progOk.progressive!!.url.contains("itag=22"))
    }
}
