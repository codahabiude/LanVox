package com.example.wifip2pchat

/**
 * Pure SDP optimizer tuning WebRTC Opus parameters for low-bandwidth Wi-Fi Direct / LAN voice links:
 *  - `maxaveragebitrate` (default 28 kbps)
 *  - `useinbandfec=1` (forward error correction for RF packet drops)
 *  - `usedtx=1` (discontinuous transmission / silence suppression)
 *  - `stereo=0;sprop-stereo=0` (mono speech)
 *  - `a=ptime:20` (20 ms frames)
 *
 * Applied on both local and remote offers and answers before `setLocalDescription`/`setRemoteDescription`.
 */
object SdpMediaOptimizer {

    const val DEFAULT_OPUS_MAX_AVERAGE_BITRATE = 28_000
    const val DEFAULT_OPUS_PTIME_MS = 20

    fun tuneOpusSdp(
        sdpDescription: String,
        maxAverageBitrateBps: Int = DEFAULT_OPUS_MAX_AVERAGE_BITRATE,
        ptimeMs: Int = DEFAULT_OPUS_PTIME_MS
    ): String {
        if (sdpDescription.isBlank()) return sdpDescription
        val lineSep = if (sdpDescription.contains("\r\n")) "\r\n" else "\n"
        val lines = sdpDescription.split(Regex("\r?\n")).toMutableList()
        val hasTrailingEmpty = lines.lastOrNull()?.isEmpty() == true
        if (hasTrailingEmpty) lines.removeAt(lines.lastIndex)

        var inAudioSection = false
        var audioStartIdx = -1
        var audioEndIdx = lines.size
        val opusPayloadTypes = mutableListOf<String>()

        for (i in lines.indices) {
            val line = lines[i]
            if (line.startsWith("m=")) {
                if (inAudioSection) {
                    audioEndIdx = i
                    break
                }
                if (line.startsWith("m=audio ")) {
                    inAudioSection = true
                    audioStartIdx = i
                }
            } else if (inAudioSection && line.startsWith("a=rtpmap:")) {
                val rest = line.removePrefix("a=rtpmap:").trim()
                val spaceIdx = rest.indexOf(' ')
                if (spaceIdx > 0) {
                    val pt = rest.substring(0, spaceIdx).trim()
                    val codec = rest.substring(spaceIdx + 1).trim().lowercase()
                    if (codec.startsWith("opus/")) {
                        opusPayloadTypes += pt
                    }
                }
            }
        }

        if (audioStartIdx < 0 || opusPayloadTypes.isEmpty()) {
            return sdpDescription
        }

        val desiredParams = linkedMapOf(
            "minptime" to "10",
            "useinbandfec" to "1",
            "usedtx" to "1",
            "maxaveragebitrate" to maxAverageBitrateBps.coerceIn(6_000, 128_000).toString(),
            "stereo" to "0",
            "sprop-stereo" to "0"
        )

        for (pt in opusPayloadTypes) {
            val fmtpPrefix = "a=fmtp:$pt "
            val fmtpIdx = (audioStartIdx until audioEndIdx).firstOrNull { lines[it].startsWith(fmtpPrefix) }
            if (fmtpIdx != null) {
                val existing = lines[fmtpIdx].removePrefix(fmtpPrefix).trim()
                val merged = mergeFmtpParams(existing, desiredParams)
                lines[fmtpIdx] = "$fmtpPrefix$merged"
            } else {
                val rtpmapIdx = (audioStartIdx until audioEndIdx).firstOrNull {
                    lines[it].startsWith("a=rtpmap:$pt ")
                }
                val merged = mergeFmtpParams("", desiredParams)
                val insertAt = if (rtpmapIdx != null) rtpmapIdx + 1 else audioEndIdx
                lines.add(insertAt, "$fmtpPrefix$merged")
                audioEndIdx++
            }
        }

        val ptimeIdx = (audioStartIdx until audioEndIdx).firstOrNull { lines[it].startsWith("a=ptime:") }
        if (ptimeIdx != null) {
            lines[ptimeIdx] = "a=ptime:$ptimeMs"
        } else {
            val firstRtpmapIdx = (audioStartIdx until audioEndIdx).firstOrNull { lines[it].startsWith("a=rtpmap:") }
            val insertAt = if (firstRtpmapIdx != null) firstRtpmapIdx else audioEndIdx
            lines.add(insertAt, "a=ptime:$ptimeMs")
        }

        val joined = lines.joinToString(lineSep)
        return if (hasTrailingEmpty) joined + lineSep else joined
    }

    private fun mergeFmtpParams(existing: String, overrides: Map<String, String>): String {
        val map = LinkedHashMap<String, String>()
        existing.split(';').forEach { token ->
            val clean = token.trim()
            if (clean.isEmpty()) return@forEach
            val eq = clean.indexOf('=')
            if (eq > 0) {
                val k = clean.substring(0, eq).trim()
                val v = clean.substring(eq + 1).trim()
                map[k] = v
            } else {
                map[clean] = ""
            }
        }
        overrides.forEach { (k, v) -> map[k] = v }
        return map.entries.joinToString(";") { (k, v) ->
            if (v.isEmpty()) k else "$k=$v"
        }
    }
}
