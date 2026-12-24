package com.dsa.test05

import java.net.URLEncoder
import java.util.Locale

/** TV 재생목록·DLNA 목록에 쓰는 최소 항목(영상 ID + 제목). */
data class TvMediaItem(val videoId: String, val title: String)

/** DLNA Browse 결과 페이지. */
data class DidlPage(val xml: String, val total: Int, val returned: Int)

/**
 * TV용 `/playlist.m3u`, DLNA/UPnP MediaServer XML(device/SCPD/DIDL-Lite/SOAP), SSDP 패킷을 만드는 순수 Kotlin 규칙.
 * Android 의존성이 없어 JVM 단위 테스트로 검증합니다.
 *
 * - 브라우저 없이 TV에서 보기 위한 경로: SSDP(1900/UDP) + DLNA ContentDirectory(Browse) → `/media?id=...&track=prog`
 * - 보조 경로: `/playlist.m3u` (VLC/Kodi 등 외부 플레이어) · 기존 `/`(브라우저)
 * - URL·제목 등 밖에서 들어온 문자열은 모두 XML/헤더 안전하게 이스케이프합니다.
 */
object TvMediaRules {

    const val M3U_MAX_CATALOG = 60
    const val DLNA_MAX_ITEMS = 60
    const val M3U_TRACK = "prog"

    const val M3U_CONTENT_TYPE = "audio/x-mpegurl; charset=utf-8"
    const val XML_CONTENT_TYPE = "text/xml; charset=utf-8"

    const val PLAYER_FRIENDLY_NAME = "여행 동영상 TV"
    const val DEVICE_TYPE = "urn:schemas-upnp-org:device:MediaServer:1"
    const val CDS_SERVICE_TYPE = "urn:schemas-upnp-org:service:ContentDirectory:1"
    const val CM_SERVICE_TYPE = "urn:schemas-upnp-org:service:ConnectionManager:1"
    const val ROOT_DEVICE_TYPE = "upnp:rootdevice"
    const val UDN = "uuid:8f6c4a7e-2d3b-4f1a-9b6e-746573743035"

    const val SSDP_GROUP = "239.255.255.250"
    const val SSDP_PORT = 1900
    const val SSDP_MAX_AGE = 1800
    const val DLNA_SERVER = "Linux/1.0 UPnP/1.0 test05/1.41"
    const val DLNA_DEVICE_TYPE_TAG = "DMS-1.50"

    const val PATH_PLAYLIST = "/playlist.m3u"
    const val PATH_DEVICE_XML = "/dlna/device.xml"
    const val PATH_CDS_XML = "/dlna/cds.xml"
    const val PATH_CM_XML = "/dlna/cm.xml"
    const val DLNA_CONTROL_PREFIX = "/dlna/control/"
    const val PATH_CDS_CONTROL = "/dlna/control/cds"
    const val PATH_CM_CONTROL = "/dlna/control/cm"

    const val PROTOCOL_INFO_SOURCE =
        "http-get:*:video/mp4:*,http-get:*:video/webm:*,http-get:*:audio/mp4:*,http-get:*:audio/webm:*"

    // ---------------------------------------------------------------- URL

    fun normalizeBaseUrl(baseUrl: String): String = baseUrl.trim().trimEnd('/')

    /** `http://<IP>:<port>/media?id=<11자>&track=<track>` (track 기본 prog = 단일 MP4 우선). */
    fun mediaUrl(baseUrl: String, videoId: String, track: String = M3U_TRACK): String {
        val id = URLEncoder.encode(videoId.trim(), "UTF-8")
        val tr = URLEncoder.encode(track.trim().ifBlank { M3U_TRACK }, "UTF-8")
        return "${normalizeBaseUrl(baseUrl)}/media?id=$id&track=$tr"
    }

    fun playlistUrl(baseUrl: String): String = "${normalizeBaseUrl(baseUrl)}$PATH_PLAYLIST"

    fun deviceXmlUrl(baseUrl: String): String = "${normalizeBaseUrl(baseUrl)}$PATH_DEVICE_XML"

    // ---------------------------------------------------------------- 제목·목록 정리

    /** M3U 한 줄을 깨뜨리지 않도록 제어문자·줄바꿈을 공백으로 접고 길이를 제한합니다. */
    fun sanitizeTitle(raw: String?, fallbackId: String = ""): String {
        val cleaned = raw.orEmpty()
            .replace('\r', ' ').replace('\n', ' ').replace('\t', ' ')
            .replace(Regex("[\\u0000-\\u001f\\u007f]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(200)
        return cleaned.ifBlank { fallbackId.ifBlank { "여행 동영상" } }
    }

    /**
     * 현재 재생 중 영상을 맨 위에 두고, catalog 에서 유효·중복 제거한 항목을 최대 [catalogLimit] 개 붙입니다.
     * 현재 영상은 catalog 에 있어도 한 번만 들어갑니다.
     */
    fun orderedItems(
        currentId: String,
        currentTitle: String,
        catalog: List<TvMediaItem>,
        catalogLimit: Int = M3U_MAX_CATALOG
    ): List<TvMediaItem> {
        val out = ArrayList<TvMediaItem>()
        val seen = HashSet<String>()
        val cid = currentId.trim()
        if (cid.isNotEmpty() && YouTubeParser.isValidVideoId(cid)) {
            seen.add(cid)
            out.add(TvMediaItem(cid, sanitizeTitle(currentTitle, cid)))
        }
        var fromCatalog = 0
        for (item in catalog) {
            if (fromCatalog >= catalogLimit) break
            val id = item.videoId.trim()
            if (!YouTubeParser.isValidVideoId(id) || !seen.add(id)) continue
            out.add(TvMediaItem(id, sanitizeTitle(item.title, id)))
            fromCatalog++
        }
        return out
    }

    // ---------------------------------------------------------------- M3U

    /**
     * TV 재생목록(M3U8 아님, UTF-8 M3U). VLC/Kodi 등이 이 주소 하나로 현재 영상 + 목록을 이어 재생합니다.
     * 각 항목은 단일 스트림(`track=prog`) 주소입니다.
     */
    fun buildM3u(
        baseUrl: String,
        currentId: String,
        currentTitle: String,
        catalog: List<TvMediaItem>,
        catalogLimit: Int = M3U_MAX_CATALOG
    ): String {
        val items = orderedItems(currentId, currentTitle, catalog, catalogLimit)
        val sb = StringBuilder()
        sb.append("#EXTM3U\n")
        for (item in items) {
            sb.append("#EXTINF:-1,").append(sanitizeTitle(item.title, item.videoId)).append('\n')
            sb.append(mediaUrl(baseUrl, item.videoId, M3U_TRACK)).append('\n')
        }
        return sb.toString()
    }

    // ---------------------------------------------------------------- XML 이스케이프

    fun escXml(raw: String): String {
        val sb = StringBuilder(raw.length + 16)
        for (ch in raw) {
            when (ch) {
                '&' -> sb.append("&amp;")
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                '"' -> sb.append("&quot;")
                '\'' -> sb.append("&apos;")
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    // ---------------------------------------------------------------- DLNA Device / SCPD

    fun deviceXml(baseUrl: String): String {
        val base = normalizeBaseUrl(baseUrl)
        val name = escXml(PLAYER_FRIENDLY_NAME)
        return buildString {
            append("<?xml version=\"1.0\" encoding=\"utf-8\"?>")
            append("<root xmlns=\"urn:schemas-upnp-org:device-1-0\" xmlns:dlna=\"urn:schemas-dlna-org:device-1-0\">")
            append("<specVersion><major>1</major><minor>0</minor></specVersion>")
            append("<device>")
            append("<deviceType>$DEVICE_TYPE</deviceType>")
            append("<friendlyName>$name</friendlyName>")
            append("<manufacturer>DSA</manufacturer>")
            append("<manufacturerURL>https://github.com/mdkdw1-ui/test05</manufacturerURL>")
            append("<modelDescription>test05 여행 동영상 TV DLNA 서버</modelDescription>")
            append("<modelName>test05 Travel Video</modelName>")
            append("<modelNumber>1.41</modelNumber>")
            append("<modelURL>https://github.com/mdkdw1-ui/test05</modelURL>")
            append("<UDN>$UDN</UDN>")
            append("<dlna:X_DLNADOC>$DLNA_DEVICE_TYPE_TAG</dlna:X_DLNADOC>")
            append("<presentationURL>${escXml(base)}/</presentationURL>")
            append("<serviceList>")
            append("<service>")
            append("<serviceType>$CDS_SERVICE_TYPE</serviceType>")
            append("<serviceId>urn:upnp-org:serviceId:ContentDirectory</serviceId>")
            append("<SCPDURL>$PATH_CDS_XML</SCPDURL>")
            append("<controlURL>$PATH_CDS_CONTROL</controlURL>")
            append("<eventSubURL>/dlna/event/cds</eventSubURL>")
            append("</service>")
            append("<service>")
            append("<serviceType>$CM_SERVICE_TYPE</serviceType>")
            append("<serviceId>urn:upnp-org:serviceId:ConnectionManager</serviceId>")
            append("<SCPDURL>$PATH_CM_XML</SCPDURL>")
            append("<controlURL>$PATH_CM_CONTROL</controlURL>")
            append("<eventSubURL>/dlna/event/cm</eventSubURL>")
            append("</service>")
            append("</serviceList>")
            append("</device>")
            append("</root>")
        }
    }

    fun cdsScpdXml(): String = buildString {
        append("<?xml version=\"1.0\" encoding=\"utf-8\"?>")
        append("<scpd xmlns=\"urn:schemas-upnp-org:service-1-0\">")
        append("<specVersion><major>1</major><minor>0</minor></specVersion>")
        append("<actionList>")
        append("<action><name>Browse</name><argumentList>")
        append("<argument><name>ObjectID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_ObjectID</relatedStateVariable></argument>")
        append("<argument><name>BrowseFlag</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_BrowseFlag</relatedStateVariable></argument>")
        append("<argument><name>Filter</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_Filter</relatedStateVariable></argument>")
        append("<argument><name>StartingIndex</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_Index</relatedStateVariable></argument>")
        append("<argument><name>RequestedCount</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_Count</relatedStateVariable></argument>")
        append("<argument><name>SortCriteria</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_SortCriteria</relatedStateVariable></argument>")
        append("<argument><name>Result</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_Result</relatedStateVariable></argument>")
        append("<argument><name>NumberReturned</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_Count</relatedStateVariable></argument>")
        append("<argument><name>TotalMatches</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_Count</relatedStateVariable></argument>")
        append("<argument><name>UpdateID</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_UpdateID</relatedStateVariable></argument>")
        append("</argumentList></action>")
        append("<action><name>GetSearchCapabilities</name><argumentList><argument><name>SearchCaps</name><direction>out</direction><relatedStateVariable>SearchCapabilities</relatedStateVariable></argument></argumentList></action>")
        append("<action><name>GetSortCapabilities</name><argumentList><argument><name>SortCaps</name><direction>out</direction><relatedStateVariable>SortCapabilities</relatedStateVariable></argument></argumentList></action>")
        append("<action><name>GetSystemUpdateID</name><argumentList><argument><name>Id</name><direction>out</direction><relatedStateVariable>SystemUpdateID</relatedStateVariable></argument></argumentList></action>")
        append("</actionList>")
        append("<serviceStateTable>")
        append("<stateVariable sendEvents=\"no\"><name>A_ARG_TYPE_ObjectID</name><dataType>string</dataType></stateVariable>")
        append("<stateVariable sendEvents=\"no\"><name>A_ARG_TYPE_Result</name><dataType>string</dataType></stateVariable>")
        append("<stateVariable sendEvents=\"no\"><name>A_ARG_TYPE_BrowseFlag</name><dataType>string</dataType><allowedValueList><allowedValue>BrowseMetadata</allowedValue><allowedValue>BrowseDirectChildren</allowedValue></allowedValueList></stateVariable>")
        append("<stateVariable sendEvents=\"no\"><name>A_ARG_TYPE_Filter</name><dataType>string</dataType></stateVariable>")
        append("<stateVariable sendEvents=\"no\"><name>A_ARG_TYPE_SortCriteria</name><dataType>string</dataType></stateVariable>")
        append("<stateVariable sendEvents=\"no\"><name>A_ARG_TYPE_Index</name><dataType>ui4</dataType></stateVariable>")
        append("<stateVariable sendEvents=\"no\"><name>A_ARG_TYPE_Count</name><dataType>ui4</dataType></stateVariable>")
        append("<stateVariable sendEvents=\"no\"><name>A_ARG_TYPE_UpdateID</name><dataType>ui4</dataType></stateVariable>")
        append("<stateVariable sendEvents=\"no\"><name>SearchCapabilities</name><dataType>string</dataType></stateVariable>")
        append("<stateVariable sendEvents=\"no\"><name>SortCapabilities</name><dataType>string</dataType></stateVariable>")
        append("<stateVariable sendEvents=\"yes\"><name>SystemUpdateID</name><dataType>ui4</dataType></stateVariable>")
        append("</serviceStateTable>")
        append("</scpd>")
    }

    fun cmScpdXml(): String = buildString {
        append("<?xml version=\"1.0\" encoding=\"utf-8\"?>")
        append("<scpd xmlns=\"urn:schemas-upnp-org:service-1-0\">")
        append("<specVersion><major>1</major><minor>0</minor></specVersion>")
        append("<actionList>")
        append("<action><name>GetProtocolInfo</name><argumentList>")
        append("<argument><name>Source</name><direction>out</direction><relatedStateVariable>SourceProtocolInfo</relatedStateVariable></argument>")
        append("<argument><name>Sink</name><direction>out</direction><relatedStateVariable>SinkProtocolInfo</relatedStateVariable></argument>")
        append("</argumentList></action>")
        append("<action><name>GetCurrentConnectionIDs</name><argumentList><argument><name>ConnectionIDs</name><direction>out</direction><relatedStateVariable>CurrentConnectionIDs</relatedStateVariable></argument></argumentList></action>")
        append("<action><name>GetCurrentConnectionInfo</name><argumentList>")
        append("<argument><name>ConnectionID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_ConnectionID</relatedStateVariable></argument>")
        append("<argument><name>RcsID</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_RcsID</relatedStateVariable></argument>")
        append("<argument><name>AVTransportID</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_AVTransportID</relatedStateVariable></argument>")
        append("<argument><name>ProtocolInfo</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_ProtocolInfo</relatedStateVariable></argument>")
        append("<argument><name>PeerConnectionManager</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_ConnectionManager</relatedStateVariable></argument>")
        append("<argument><name>PeerConnectionID</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_ConnectionID</relatedStateVariable></argument>")
        append("<argument><name>Direction</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_Direction</relatedStateVariable></argument>")
        append("<argument><name>Status</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_ConnectionStatus</relatedStateVariable></argument>")
        append("</argumentList></action>")
        append("</actionList>")
        append("<serviceStateTable>")
        append("<stateVariable sendEvents=\"yes\"><name>SourceProtocolInfo</name><dataType>string</dataType></stateVariable>")
        append("<stateVariable sendEvents=\"yes\"><name>SinkProtocolInfo</name><dataType>string</dataType></stateVariable>")
        append("<stateVariable sendEvents=\"yes\"><name>CurrentConnectionIDs</name><dataType>string</dataType></stateVariable>")
        append("<stateVariable sendEvents=\"no\"><name>A_ARG_TYPE_ConnectionStatus</name><dataType>string</dataType><allowedValueList><allowedValue>OK</allowedValue><allowedValue>ContentFormatMismatch</allowedValue><allowedValue>InsufficientBandwidth</allowedValue><allowedValue>UnreliableChannel</allowedValue><allowedValue>Unknown</allowedValue></allowedValueList></stateVariable>")
        append("<stateVariable sendEvents=\"no\"><name>A_ARG_TYPE_ConnectionManager</name><dataType>string</dataType></stateVariable>")
        append("<stateVariable sendEvents=\"no\"><name>A_ARG_TYPE_Direction</name><dataType>string</dataType><allowedValueList><allowedValue>Input</allowedValue><allowedValue>Output</allowedValue></allowedValueList></stateVariable>")
        append("<stateVariable sendEvents=\"no\"><name>A_ARG_TYPE_ProtocolInfo</name><dataType>string</dataType></stateVariable>")
        append("<stateVariable sendEvents=\"no\"><name>A_ARG_TYPE_ConnectionID</name><dataType>i4</dataType></stateVariable>")
        append("<stateVariable sendEvents=\"no\"><name>A_ARG_TYPE_AVTransportID</name><dataType>i4</dataType></stateVariable>")
        append("<stateVariable sendEvents=\"no\"><name>A_ARG_TYPE_RcsID</name><dataType>i4</dataType></stateVariable>")
        append("</serviceStateTable>")
        append("</scpd>")
    }

    // ---------------------------------------------------------------- DLNA ContentDirectory (DIDL-Lite)

    /** DIDL-Lite 메타데이터(children 목록). 제목·URL 은 XML 이스케이프합니다. */
    fun didlLite(
        baseUrl: String,
        items: List<TvMediaItem>
    ): String = buildString {
        append("<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" ")
        append("xmlns:dc=\"http://purl.org/dc/elements/1.1/\" ")
        append("xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\">")
        for (item in items) {
            val id = item.videoId.trim()
            append("<item id=\"video:").append(escXml(id)).append("\" parentID=\"0\" restricted=\"1\">")
            append("<dc:title>").append(escXml(sanitizeTitle(item.title, id))).append("</dc:title>")
            append("<upnp:class>object.item.videoItem</upnp:class>")
            append("<res protocolInfo=\"http-get:*:video/mp4:*\">")
            append(escXml(mediaUrl(baseUrl, id, M3U_TRACK)))
            append("</res>")
            append("</item>")
        }
        append("</DIDL-Lite>")
    }

    /** 루트(0)에서 현재 영상 + catalog(최대 60)를 DIDL-Lite 페이지로 반환합니다. */
    fun browseDidlPage(
        baseUrl: String,
        currentId: String,
        currentTitle: String,
        catalog: List<TvMediaItem>,
        startingIndex: Int = 0,
        requestedCount: Int = 0,
        catalogLimit: Int = DLNA_MAX_ITEMS
    ): DidlPage {
        val all = orderedItems(currentId, currentTitle, catalog, catalogLimit)
        val start = startingIndex.coerceAtLeast(0).coerceAtMost(all.size)
        val count = if (requestedCount > 0) requestedCount else all.size
        val page = all.drop(start).take(count.coerceAtLeast(0))
        return DidlPage(didlLite(baseUrl, page), all.size, page.size)
    }

    // ---------------------------------------------------------------- SOAP

    fun soapEnvelope(bodyXml: String): String =
        "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
            "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" " +
            "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">" +
            "<s:Body>$bodyXml</s:Body></s:Envelope>"

    fun soapFault(errorCode: Int, description: String): String {
        val desc = escXml(description)
        return soapEnvelope(
            "<s:Fault><faultcode>s:Client</faultcode><faultstring>UPnPError</faultstring>" +
                "<detail><UPnPError xmlns=\"urn:schemas-upnp-org:control-1-0\">" +
                "<errorCode>$errorCode</errorCode><errorDescription>$desc</errorDescription>" +
                "</UPnPError></detail></s:Fault>"
        )
    }

    /** SOAPAction 헤더 또는 본문 태그에서 액션 이름만 꺼냅니다(없으면 빈 문자열). */
    fun detectSoapAction(soapActionHeader: String?, body: String): String {
        val h = soapActionHeader.orEmpty().trim().trim('"')
        val afterHash = h.substringAfterLast('#', "")
        if (afterHash.isNotEmpty() && afterHash.all { it.isLetterOrDigit() || it == '_' }) return afterHash
        val m = Regex(
            "<(?:[A-Za-z0-9_]+:)?(Browse|GetSearchCapabilities|GetSortCapabilities|GetSystemUpdateID|" +
                "GetProtocolInfo|GetCurrentConnectionIDs|GetCurrentConnectionInfo)\\b"
        ).find(body)
        return m?.groupValues?.get(1).orEmpty()
    }

    private fun intTag(body: String, name: String): Int? {
        val m = Regex("<(?:[A-Za-z0-9_]+:)?$name[^>]*>\\s*(-?\\d+)\\s*</").find(body) ?: return null
        return m.groupValues[1].toIntOrNull()
    }

    private fun textTag(body: String, name: String): String? {
        val m = Regex("<(?:[A-Za-z0-9_]+:)?$name[^>]*>\\s*([^<]*?)\\s*</").find(body) ?: return null
        return m.groupValues[1].trim()
    }

    /** ContentDirectory `Browse` SOAP 응답. ObjectID 가 0/빈 값이면 루트 목록, 다른 값이면 빈 결과. */
    fun soapBrowseResponse(
        soapActionHeader: String?,
        body: String,
        baseUrl: String,
        currentId: String,
        currentTitle: String,
        catalog: List<TvMediaItem>
    ): String {
        val action = detectSoapAction(soapActionHeader, body)
        return when (action) {
            "Browse" -> {
                val objectId = textTag(body, "ObjectID").orEmpty().ifBlank { "0" }
                val startingIndex = intTag(body, "StartingIndex") ?: 0
                val requestedCount = intTag(body, "RequestedCount") ?: 0
                val page = if (objectId == "0") {
                    browseDidlPage(baseUrl, currentId, currentTitle, catalog, startingIndex, requestedCount)
                } else {
                    DidlPage(didlLite(baseUrl, emptyList()), 0, 0)
                }
                soapEnvelope(
                    "<u:BrowseResponse xmlns:u=\"$CDS_SERVICE_TYPE\">" +
                        "<Result>${escXml(page.xml)}</Result>" +
                        "<NumberReturned>${page.returned}</NumberReturned>" +
                        "<TotalMatches>${page.total}</TotalMatches>" +
                        "<UpdateID>${SYSTEM_UPDATE_ID}</UpdateID>" +
                        "</u:BrowseResponse>"
                )
            }
            "GetSearchCapabilities" -> soapEnvelope(
                "<u:GetSearchCapabilitiesResponse xmlns:u=\"$CDS_SERVICE_TYPE\"><SearchCaps></SearchCaps></u:GetSearchCapabilitiesResponse>"
            )
            "GetSortCapabilities" -> soapEnvelope(
                "<u:GetSortCapabilitiesResponse xmlns:u=\"$CDS_SERVICE_TYPE\"><SortCaps></SortCaps></u:GetSortCapabilitiesResponse>"
            )
            "GetSystemUpdateID" -> soapEnvelope(
                "<u:GetSystemUpdateIDResponse xmlns:u=\"$CDS_SERVICE_TYPE\"><Id>$SYSTEM_UPDATE_ID</Id></u:GetSystemUpdateIDResponse>"
            )
            else -> soapFault(401, "Invalid Action")
        }
    }

    /** ConnectionManager SOAP 응답(GetProtocolInfo / GetCurrentConnectionIDs / GetCurrentConnectionInfo). */
    fun soapConnectionManagerResponse(soapActionHeader: String?, body: String): String {
        return when (detectSoapAction(soapActionHeader, body)) {
            "GetProtocolInfo" -> soapEnvelope(
                "<u:GetProtocolInfoResponse xmlns:u=\"$CM_SERVICE_TYPE\">" +
                    "<Source>$PROTOCOL_INFO_SOURCE</Source><Sink></Sink></u:GetProtocolInfoResponse>"
            )
            "GetCurrentConnectionIDs" -> soapEnvelope(
                "<u:GetCurrentConnectionIDsResponse xmlns:u=\"$CM_SERVICE_TYPE\">" +
                    "<ConnectionIDs>0</ConnectionIDs></u:GetCurrentConnectionIDsResponse>"
            )
            "GetCurrentConnectionInfo" -> soapEnvelope(
                "<u:GetCurrentConnectionInfoResponse xmlns:u=\"$CM_SERVICE_TYPE\">" +
                    "<RcsID>0</RcsID><AVTransportID>0</AVTransportID><ProtocolInfo></ProtocolInfo>" +
                    "<PeerConnectionManager></PeerConnectionManager><PeerConnectionID>-1</PeerConnectionID>" +
                    "<Direction>Output</Direction><Status>OK</Status></u:GetCurrentConnectionInfoResponse>"
            )
            else -> soapFault(401, "Invalid Action")
        }
    }

    const val SYSTEM_UPDATE_ID = 1

    // ---------------------------------------------------------------- SSDP

    fun ssdpTargets(): List<String> =
        listOf(ROOT_DEVICE_TYPE, UDN, DEVICE_TYPE, CDS_SERVICE_TYPE, CM_SERVICE_TYPE)

    fun usnFor(target: String): String = when (target) {
        ROOT_DEVICE_TYPE -> "$UDN::upnp:rootdevice"
        UDN -> UDN
        else -> "$UDN::$target"
    }

    /** SSDP M-SEARCH 요청에 대한 유니캐스트 응답 목록(관련 없으면 빈 목록). */
    fun ssdpSearchResponses(request: String, baseUrl: String, bootId: Int = 1): List<String> {
        val text = request.replace("\r\n", "\n").replace('\r', '\n')
        val lines = text.split('\n')
        val firstLine = lines.firstOrNull().orEmpty()
        if (!firstLine.contains("M-SEARCH", ignoreCase = true)) return emptyList()
        if (!text.contains("ssdp:discover", ignoreCase = true)) return emptyList()
        var st = ""
        for (line in lines.drop(1)) {
            val c = line.indexOf(':')
            if (c <= 0) continue
            val key = line.substring(0, c).trim().lowercase(Locale.ROOT)
            if (key == "st") st = line.substring(c + 1).trim()
        }
        if (st.isEmpty()) return emptyList()
        val targets = if (st.equals("ssdp:all", ignoreCase = true)) {
            ssdpTargets()
        } else {
            ssdpTargets().filter { it.equals(st, ignoreCase = true) }
        }
        return targets.map { ssdpSearchResponse(it, baseUrl, bootId) }
    }

    fun ssdpSearchResponse(st: String, baseUrl: String, bootId: Int = 1): String =
        "HTTP/1.1 200 OK\r\n" +
            "CACHE-CONTROL: max-age=$SSDP_MAX_AGE\r\n" +
            "EXT:\r\n" +
            "LOCATION: ${deviceXmlUrl(baseUrl)}\r\n" +
            "SERVER: $DLNA_SERVER\r\n" +
            "ST: $st\r\n" +
            "USN: ${usnFor(st)}\r\n" +
            "BOOTID.UPNP.ORG: $bootId\r\n" +
            "CONFIGID.UPNP.ORG: 1\r\n" +
            "Content-Length: 0\r\n\r\n"

    fun ssdpNotify(alive: Boolean, target: String, baseUrl: String, bootId: Int = 1): String {
        val sb = StringBuilder()
        sb.append("NOTIFY * HTTP/1.1\r\n")
        sb.append("HOST: $SSDP_GROUP:$SSDP_PORT\r\n")
        if (alive) {
            sb.append("CACHE-CONTROL: max-age=$SSDP_MAX_AGE\r\n")
            sb.append("LOCATION: ${deviceXmlUrl(baseUrl)}\r\n")
            sb.append("SERVER: $DLNA_SERVER\r\n")
        }
        sb.append("NT: $target\r\n")
        sb.append("NTS: ").append(if (alive) "ssdp:alive" else "ssdp:byebye").append("\r\n")
        sb.append("USN: ${usnFor(target)}\r\n")
        if (alive) {
            sb.append("BOOTID.UPNP.ORG: $bootId\r\n")
            sb.append("CONFIGID.UPNP.ORG: 1\r\n")
        }
        sb.append("\r\n")
        return sb.toString()
    }

    // ---------------------------------------------------------------- HTTP 메서드 허용 범위

    /** `POST` 는 DLNA 제어 경로(`/dlna/control/` 하위)에서만 허용하고 나머지는 405 로 유지합니다. */
    fun isDlnaControlPath(path: String): Boolean = path.startsWith(DLNA_CONTROL_PREFIX)

    fun isMethodAllowed(method: String, path: String): Boolean {
        val m = method.uppercase(Locale.ROOT)
        return when (m) {
            "GET", "HEAD" -> true
            "POST" -> isDlnaControlPath(path)
            else -> false
        }
    }
}
