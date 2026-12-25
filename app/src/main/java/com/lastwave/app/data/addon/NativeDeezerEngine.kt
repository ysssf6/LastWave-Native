package com.lastwave.app.data.addon

import kotlinx.serialization.json.JsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

object NativeDeezerEngine {
    private val http = OkHttpClient()
    private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"
    private val DZ_WEB = "https://" + "www." + "deezer.com"
    private val DZ_API = "https://" + "api." + "deezer.com"
    private val DZ_MEDIA = "https://" + "media." + "deezer.com"

    @Volatile private var localPort: Int = 0

    @Synchronized
    fun ensureLocalProxy(): Int {
        if (localPort > 0) return localPort
        val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        localPort = server.localPort
        Thread {
            while (true) {
                try {
                    val sock = server.accept()
                    Thread {
                        sock.use { s ->
                            val reader = s.getInputStream().bufferedReader()
                            val firstLine = reader.readLine() ?: return@Thread
                            while (true) {
                                val h = reader.readLine() ?: break
                                if (h.isEmpty()) break
                            }
                            val path = firstLine.split(" ").getOrNull(1) ?: return@Thread
                            val qMap = path.substringAfter("?", "").split("&").mapNotNull {
                                val kv = it.split("=", limit = 2)
                                if (kv.size == 2) kv[0] to URLDecoder.decode(kv[1], "UTF-8") else null
                            }.toMap()
                            val trackId = qMap["id"] ?: return@Thread
                            val arl = qMap["arl"] ?: return@Thread
                            val quality = qMap["q"] ?: "hi_res"
                            val resolved = resolveStream(arl, trackId, quality) ?: return@Thread
                            val isFlac = resolved.first.contains("FLAC", ignoreCase = true)
                            val mime = if (isFlac) "audio/flac" else "audio/mpeg"

                            val req = Request.Builder().url(resolved.second).header("User-Agent", UA).build()
                            http.newCall(req).execute().use { resp ->
                                val cLen = resp.header("Content-Length")
                                val lenLine = if (!cLen.isNullOrBlank()) "Content-Length: $cLen\r\n" else ""
                                val out = BufferedOutputStream(s.getOutputStream())
                                val header = "HTTP/1.1 200 OK\r\nContent-Type: $mime\r\n${lenLine}Connection: close\r\n\r\n"
                                out.write(header.toByteArray(Charsets.UTF_8))
                                out.flush()
                                val body = resp.body?.byteStream() ?: return@use
                                val key = blowfishKey(trackId)
                                val iv = IvParameterSpec(byteArrayOf(0, 1, 2, 3, 4, 5, 6, 7))
                                val buf = ByteArray(2048)
                                var chunkIdx = 0
                                while (true) {
                                    var read = 0
                                    while (read < 2048) {
                                        val r = body.read(buf, read, 2048 - read)
                                        if (r <= 0) break
                                        read += r
                                    }
                                    if (read <= 0) break
                                    if (read == 2048 && chunkIdx % 3 == 0) {
                                        val cipher = Cipher.getInstance("Blowfish/CBC/NoPadding")
                                        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "Blowfish"), iv)
                                        out.write(cipher.doFinal(buf))
                                    } else {
                                        out.write(buf, 0, read)
                                    }
                                    chunkIdx++
                                }
                                out.flush()
                            }
                        }
                    }.start()
                } catch (_: Exception) {}
            }
        }.apply { isDaemon = true }.start()
        return localPort
    }

    fun extractArl(baseUrl: String): String? {
        val m = Regex("""deezer\.local/arl/([^/?#]+)""", RegexOption.IGNORE_CASE).find(baseUrl)
        return m?.groupValues?.get(1)?.takeIf { it.isNotBlank() }
    }

    private fun blowfishKey(trackId: String): ByteArray {
        val secret = "g4el58wc0zvf9na1"
        val md = MessageDigest.getInstance("MD5").digest(trackId.toByteArray(Charsets.UTF_8))
        val hex = md.joinToString("") { "%02x".format(it) }
        return ByteArray(16) { i -> (hex[i].code xor hex[i + 16].code xor secret[i].code).toByte() }
    }

    private fun parseFlacInfo(firstBlock: ByteArray): Pair<Int, Double> {
        if (firstBlock.size >= 26 && firstBlock[0] == 'f'.code.toByte() && firstBlock[1] == 'L'.code.toByte() && firstBlock[2] == 'a'.code.toByte() && firstBlock[3] == 'C'.code.toByte()) {
            val b10 = firstBlock[18].toInt() and 0xFF
            val b11 = firstBlock[19].toInt() and 0xFF
            val b12 = firstBlock[20].toInt() and 0xFF
            val b13 = firstBlock[21].toInt() and 0xFF
            val v = (b10 shl 24) or (b11 shl 16) or (b12 shl 8) or b13
            val sr = (v ushr 12) and 0xFFFFF
            val bd = ((v ushr 4) and 0x1F) + 1
            if (sr > 0 && bd in listOf(16, 24, 32)) return bd to sr.toDouble()
        }
        return 16 to 44100.0
    }

    private fun resolveStream(arl: String, trackId: String, quality: String): Triple<String, String, Pair<Int, Double>>? {
        val cookie = "arl=$arl"
        val userReq = Request.Builder()
            .url("$DZ_WEB/ajax/gw-light.php?method=deezer.getUserData&input=3&api_version=1.0&api_token=null")
            .header("User-Agent", UA).header("Cookie", cookie)
            .post("{}".toRequestBody("application/json".toMediaType()))
            .build()
        val userJson = JSONObject(http.newCall(userReq).execute().use { it.body?.string() ?: "{}" })
        val resObj = userJson.optJSONObject("results") ?: return null
        val apiToken = resObj.optString("checkForm")
        val licenseToken = resObj.optJSONObject("USER")?.optJSONObject("OPTIONS")?.optString("license_token") ?: return null

        val songBody = JSONObject().put("sng_id", trackId).toString().toRequestBody("application/json".toMediaType())
        val songReq = Request.Builder()
            .url("$DZ_WEB/ajax/gw-light.php?method=song.getData&input=3&api_version=1.0&api_token=$apiToken")
            .header("User-Agent", UA).header("Cookie", cookie)
            .post(songBody)
            .build()
        val songJson = JSONObject(http.newCall(songReq).execute().use { it.body?.string() ?: "{}" })
        val trackToken = songJson.optJSONObject("results")?.optString("TRACK_TOKEN")?.takeIf { it.isNotBlank() } ?: return null

        val allFmts = listOf("FLAC_HIRES", "FLAC_24_192", "FLAC_24_96", "FLAC_24_48", "FLAC_24_44", "FLAC_24", "FLAC", "MP3_320")
        val chosen = when (quality.lowercase()) {
            "lossless", "cd" -> allFmts.drop(6)
            "high", "320" -> allFmts.drop(7)
            else -> allFmts
        }
        val fmtArr = JSONArray()
        chosen.forEach { fmtArr.put(JSONObject().put("cipher", "BF_CBC_STRIPE").put("format", it)) }
        val mediaPayload = JSONObject()
            .put("license_token", licenseToken)
            .put("media", JSONArray().put(JSONObject().put("type", "FULL").put("formats", fmtArr)))
            .put("track_tokens", JSONArray().put(trackToken))
        val mediaReq = Request.Builder()
            .url("$DZ_MEDIA/v1/get_url")
            .header("User-Agent", UA).header("Cookie", cookie)
            .post(mediaPayload.toString().toRequestBody("application/json".toMediaType()))
            .build()
        val mediaJson = JSONObject(http.newCall(mediaReq).execute().use { it.body?.string() ?: "{}" })
        val item = mediaJson.optJSONArray("data")?.optJSONObject(0)?.optJSONArray("media")?.optJSONObject(0) ?: return null
        val fmt = item.optString("format")
        val cdnUrl = item.optJSONArray("sources")?.optJSONObject(0)?.optString("url")?.takeIf { it.isNotBlank() } ?: return null

        var info = 16 to 44100.0
        if (fmt.contains("FLAC", ignoreCase = true)) {
            val headReq = Request.Builder().url(cdnUrl).header("User-Agent", UA).header("Range", "bytes=0-2047").build()
            val headBytes = http.newCall(headReq).execute().use { it.body?.bytes() }
            if (headBytes != null && headBytes.size == 2048) {
                val cipher = Cipher.getInstance("Blowfish/CBC/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(blowfishKey(trackId), "Blowfish"), IvParameterSpec(byteArrayOf(0, 1, 2, 3, 4, 5, 6, 7)))
                info = parseFlacInfo(cipher.doFinal(headBytes))
            }
        }
        return Triple(fmt, cdnUrl, info)
    }

    fun search(query: String): List<AddonTrack> {
        val enc = URLEncoder.encode(query, "UTF-8")
        val req = Request.Builder().url("$DZ_API/search?q=$enc&limit=15").header("User-Agent", UA).build()
        val root = JSONObject(http.newCall(req).execute().use { it.body?.string() ?: "{}" })
        val data = root.optJSONArray("data") ?: return emptyList()
        val list = mutableListOf<AddonTrack>()
        for (i in 0 until data.length()) {
            val item = data.optJSONObject(i) ?: continue
            val album = item.optJSONObject("album")
            list.add(
                AddonTrack(
                    id = item.optLong("id").toString(),
                    title = item.optString("title"),
                    artist = item.optJSONObject("artist")?.optString("name").orEmpty(),
                    album = album?.optString("title").orEmpty(),
                    duration = item.optDouble("duration", 0.0),
                    audioQuality = "HI_RES_LOSSLESS",
                    artworkURL = album?.optString("cover_xl")?.takeIf { it.isNotBlank() } ?: album?.optString("cover_big")
                )
            )
        }
        return list
    }

    fun stream(arl: String, trackId: String, quality: String): AddonStream? {
        val port = ensureLocalProxy()
        val resolved = resolveStream(arl, trackId, quality) ?: return null
        val isFlac = resolved.first.contains("FLAC", ignoreCase = true)
        val (bd, sr) = resolved.third
        val encArl = URLEncoder.encode(arl, "UTF-8")
        val localUrl = "http://127.0.0.1:$port/audio?id=$trackId&q=$quality&arl=$encArl"
        return AddonStream(
            url = localUrl,
            format = if (isFlac) "flac" else "mp3",
            codec = if (isFlac) "flac" else "mp3",
            quality = if (isFlac && (bd > 16 || sr > 48000.0)) "HI_RES_LOSSLESS" else if (isFlac) "LOSSLESS" else "HIGH",
            rawBitDepth = JsonPrimitive(if (isFlac) bd else 16),
            rawSampleRate = JsonPrimitive(if (isFlac) sr else 44100.0),
            rawBitrate = JsonPrimitive(if (isFlac) ((bd * sr * 2) / 1000).toInt() else 320)
        )
    }
}
