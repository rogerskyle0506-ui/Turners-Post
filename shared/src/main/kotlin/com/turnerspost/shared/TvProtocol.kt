package com.turnerspost.shared

object TvProtocol {
    const val UDP_DISCOVERY_PORT = 47777
    const val TCP_CONTROL_PORT = 47778
    const val NSD_SERVICE_TYPE = "_turnerspost._tcp."
    const val NSD_SERVICE_NAME = "TurnersPostTV"

    const val SHARED_SECRET = "TP_BRIAN_TURNER_UK_CROWN_948271"

    const val UDP_DISCOVER_PREFIX = "TP_DISCOVER|"
    const val UDP_HERE_PREFIX = "TP_HERE|"

    const val HEARTBEAT_INTERVAL_MS = 2000L
    const val SOCKET_READ_TIMEOUT_MS = 6500

    const val TYPE_AUTH = "AUTH"
    const val TYPE_AUTH_OK = "AUTH_OK"
    const val TYPE_PING = "PING"
    const val TYPE_PONG = "PONG"
    const val TYPE_DISPLAY = "DISPLAY"
    const val TYPE_HIDE = "HIDE"

    const val MODE_READING = "READING"
    const val MODE_COMPOSING = "COMPOSING"
    const val MODE_SCAM = "SCAM"
    const val MODE_STATUS = "STATUS"

    fun controlFrame(type: String): String {
        return "{\"type\":\"$type\",\"secret\":\"$SHARED_SECRET\"}"
    }
}

object FlatJson {
    fun parse(line: String): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        var i = 0
        val n = line.length

        fun skipWs() {
            while (i < n && line[i] <= ' ') i++
        }

        fun readString(): String? {
            if (i >= n || line[i] != '"') return null
            i++
            val sb = StringBuilder()
            while (i < n) {
                val c = line[i++]
                when {
                    c == '\\' && i < n -> {
                        val esc = line[i++]
                        when (esc) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'n' -> sb.append(' ')
                            'r' -> sb.append(' ')
                            't' -> sb.append(' ')
                            else -> sb.append(esc)
                        }
                    }
                    c == '"' -> return sb.toString()
                    else -> sb.append(c)
                }
            }
            return null
        }

        skipWs()
        if (i >= n || line[i] != '{') return emptyMap()
        i++

        while (i < n) {
            skipWs()
            if (i >= n || line[i] == '}') break
            val key = readString() ?: break
            skipWs()
            if (i >= n || line[i] != ':') break
            i++
            skipWs()
            if (i >= n) break
            val value = if (line[i] == '"') {
                readString() ?: break
            } else {
                val start = i
                while (i < n && line[i] != ',' && line[i] != '}') i++
                line.substring(start, i).trim()
            }
            map[key] = value
            skipWs()
            if (i < n && line[i] == ',') i++
        }
        return map
    }

    fun escape(raw: String): String {
        val sb = StringBuilder(raw.length + 8)
        for (ch in raw) {
            when (ch) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\n' -> sb.append(" ")
                '\r' -> sb.append(" ")
                '\t' -> sb.append(" ")
                else -> if (ch.code >= 32) sb.append(ch)
            }
        }
        return sb.toString()
    }
}

data class TvDisplayPayload(
    val mode: String,
    val sender: String,
    val appLabel: String,
    val chunkText: String,
    val statusBadge: String,
    val footerHint: String,
    val chunkIndex: Int = 0,
    val totalChunks: Int = 1,
    val scamReason: String = ""
) {
    fun toJsonLine(): String {
        return buildString {
            append("{")
            append("\"type\":\"").append(TvProtocol.TYPE_DISPLAY).append("\",")
            append("\"secret\":\"").append(FlatJson.escape(TvProtocol.SHARED_SECRET)).append("\",")
            append("\"mode\":\"").append(FlatJson.escape(mode)).append("\",")
            append("\"sender\":\"").append(FlatJson.escape(sender)).append("\",")
            append("\"appLabel\":\"").append(FlatJson.escape(appLabel)).append("\",")
            append("\"chunkText\":\"").append(FlatJson.escape(chunkText)).append("\",")
            append("\"statusBadge\":\"").append(FlatJson.escape(statusBadge)).append("\",")
            append("\"footerHint\":\"").append(FlatJson.escape(footerHint)).append("\",")
            append("\"chunkIndex\":").append(chunkIndex).append(",")
            append("\"totalChunks\":").append(totalChunks).append(",")
            append("\"scamReason\":\"").append(FlatJson.escape(scamReason)).append("\"")
            append("}")
        }
    }

    companion object {
        fun fromJsonLine(json: String): TvDisplayPayload? {
            val fields = FlatJson.parse(json)
            if (fields["type"] != TvProtocol.TYPE_DISPLAY) return null
            if (fields["secret"] != TvProtocol.SHARED_SECRET) return null
            return TvDisplayPayload(
                mode = fields["mode"] ?: TvProtocol.MODE_READING,
                sender = fields["sender"] ?: "",
                appLabel = fields["appLabel"] ?: "",
                chunkText = fields["chunkText"] ?: "",
                statusBadge = fields["statusBadge"] ?: "",
                footerHint = fields["footerHint"] ?: "",
                chunkIndex = fields["chunkIndex"]?.toIntOrNull() ?: 0,
                totalChunks = fields["totalChunks"]?.toIntOrNull() ?: 1,
                scamReason = fields["scamReason"] ?: ""
            )
        }
    }
}
