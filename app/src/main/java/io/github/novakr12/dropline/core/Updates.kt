package io.github.novakr12.dropline.core

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

const val DOWNLOADS_URL = "https://github.com/novakr12/dropline-android/releases/latest"
private const val LATEST_URL = "https://api.github.com/repos/novakr12/dropline-android/releases/latest"
private const val MAX_ANSWER_BYTES = 1_000_000
private const val TIMEOUT_MS = 10_000
private const val CHECK_EVERY_MS = 24 * 60 * 60_000L
private val VERSION = Regex("""v?(\d{1,9})\.(\d{1,9})\.(\d{1,9})""")

fun fetchLatestRelease(): String {
    val connection = URL(LATEST_URL).openConnection() as HttpURLConnection
    try {
        connection.connectTimeout = TIMEOUT_MS
        connection.readTimeout = TIMEOUT_MS
        connection.setRequestProperty("User-Agent", "dropline")
        connection.setRequestProperty("Accept", "application/vnd.github+json")
        check(connection.responseCode == HttpURLConnection.HTTP_OK) { "HTTP ${connection.responseCode}" }
        val answer = connection.inputStream.use { readAnswer(it, MAX_ANSWER_BYTES + 1) }
        check(answer.size <= MAX_ANSWER_BYTES) { "answer too large" }
        return String(answer, Charsets.UTF_8)
    } finally {
        connection.disconnect()
    }
}

fun newerRelease(current: String, answer: String): String? {
    val latest = parseVersion(JSONObject(answer).getString("tag_name"))
    return latest.joinToString(".").takeIf { compareVersions(latest, parseVersion(current)) > 0 }
}

fun dailyUpdateCheck(file: File, current: String, fetch: () -> String = ::fetchLatestRelease): String? {
    val age = System.currentTimeMillis() - file.lastModified()
    if (age !in 0 until CHECK_EVERY_MS) {
        runCatching { file.writeText(newerRelease(current, fetch()) ?: current) }
    }
    return runCatching { file.readText().takeIf { compareVersions(parseVersion(it), parseVersion(current)) > 0 } }
        .getOrNull()
}

private fun readAnswer(input: InputStream, limit: Int): ByteArray {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(8_192)
    while (out.size() < limit) {
        val read = input.read(buffer, 0, minOf(buffer.size, limit - out.size()))
        if (read < 0) break
        out.write(buffer, 0, read)
    }
    return out.toByteArray()
}

private fun parseVersion(raw: String): List<Int> {
    val match = requireNotNull(VERSION.matchEntire(raw)) { "Unsupported version: $raw" }
    return match.groupValues.drop(1).map { it.toInt() }
}

private fun compareVersions(left: List<Int>, right: List<Int>): Int {
    for (i in left.indices) {
        val diff = left[i].compareTo(right[i])
        if (diff != 0) return diff
    }
    return 0
}
