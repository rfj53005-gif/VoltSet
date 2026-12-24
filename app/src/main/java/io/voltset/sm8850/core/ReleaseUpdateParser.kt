package io.voltset.sm8850.core

import java.net.URI
import java.util.Locale

data class ReleaseAsset(
    val name: String,
    val downloadUrl: String,
    val sizeBytes: Long,
    val sha256: String?,
)

data class ReleaseUpdateInfo(
    val tagName: String,
    val versionName: String,
    val title: String,
    val body: String,
    val htmlUrl: String,
    val publishedAt: String?,
    val apkAsset: ReleaseAsset?,
    val ksuZipAsset: ReleaseAsset?,
    val currentVersion: String,
    val hasUpdate: Boolean,
)

/**
 * Pure-Kotlin parser and security validator for GitHub Release metadata.
 * Kept free of Android and `org.json` dependencies for JVM unit testing.
 */
object ReleaseUpdateParser {
    const val GITHUB_OWNER = "rfj53005-gif"
    const val GITHUB_REPO = "VoltSet"
    const val LATEST_RELEASE_API_URL =
        "https://api.github.com/repos/$GITHUB_OWNER/$GITHUB_REPO/releases/latest"
    const val RELEASES_PAGE_URL =
        "https://github.com/$GITHUB_OWNER/$GITHUB_REPO/releases"

    private val VERSION_PATTERN = Regex("""^\d+(\.\d+)*(-[0-9A-Za-z.-]+)?(\+[0-9A-Za-z.-]+)?$""")
    private val SHA256_DIGEST_PATTERN = Regex("""^sha256:([0-9a-fA-F]{64})$""")
    private val TRUSTED_ASSET_HOSTS = setOf(
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com",
    )

    fun normalizeVersion(raw: String): String? {
        val firstToken = raw.trim().split(Regex("""\s+"""), limit = 2).firstOrNull().orEmpty()
        if (firstToken.isEmpty()) return null
        val stripped = if (firstToken.startsWith("v") || firstToken.startsWith("V")) {
            firstToken.substring(1)
        } else {
            firstToken
        }
        return stripped.takeIf { VERSION_PATTERN.matches(it) }
    }

    fun compareSemVer(a: String, b: String): Int {
        val na = normalizeVersion(a) ?: throw IllegalArgumentException("无效版本号: $a")
        val nb = normalizeVersion(b) ?: throw IllegalArgumentException("无效版本号: $b")

        val coreAndPreA = na.substringBefore('+')
        val coreAndPreB = nb.substringBefore('+')
        val coreA = coreAndPreA.substringBefore('-').split('.').map { it.toLong() }
        val coreB = coreAndPreB.substringBefore('-').split('.').map { it.toLong() }

        val maxLen = maxOf(coreA.size, coreB.size)
        for (i in 0 until maxLen) {
            val va = coreA.getOrElse(i) { 0L }
            val vb = coreB.getOrElse(i) { 0L }
            if (va != vb) return va.compareTo(vb)
        }

        val preA = coreAndPreA.substringAfter('-', missingDelimiterValue = "")
        val preB = coreAndPreB.substringAfter('-', missingDelimiterValue = "")
        if (preA.isEmpty() && preB.isEmpty()) return 0
        if (preA.isEmpty()) return 1
        if (preB.isEmpty()) return -1

        val partsA = preA.split('.')
        val partsB = preB.split('.')
        val preMax = maxOf(partsA.size, partsB.size)
        for (i in 0 until preMax) {
            if (i >= partsA.size) return -1
            if (i >= partsB.size) return 1
            val pa = partsA[i]
            val pb = partsB[i]
            if (pa == pb) continue
            val da = pa.all { it.isDigit() }
            val db = pb.all { it.isDigit() }
            return when {
                da && db -> {
                    val numA = pa.toLongOrNull()
                    val numB = pb.toLongOrNull()
                    if (numA != null && numB != null) numA.compareTo(numB) else pa.compareTo(pb)
                }
                da -> -1
                db -> 1
                else -> pa.compareTo(pb)
            }
        }
        return 0
    }

    fun isTrustedReleaseUrl(url: String): Boolean {
        val trimmed = url.trim()
        if (trimmed.isEmpty() || trimmed.any { it <= ' ' }) return false
        val uri = try {
            URI(trimmed)
        } catch (_: Exception) {
            return false
        }
        if (!"https".equals(uri.scheme, ignoreCase = true)) return false
        if (uri.rawUserInfo != null) return false
        val host = uri.host?.lowercase(Locale.US) ?: return false
        if (host == "github.com") {
            val path = uri.rawPath ?: return false
            return path.startsWith("/$GITHUB_OWNER/$GITHUB_REPO/")
        }
        return host in TRUSTED_ASSET_HOSTS
    }

    fun parseGitHubRelease(jsonText: String, currentVersion: String): ReleaseUpdateInfo {
        val root = JsonReader(jsonText).parse() as? Map<*, *>
            ?: throw IllegalArgumentException("GitHub Release 响应不是有效的 JSON 对象")

        if (root["draft"] == true) {
            throw IllegalArgumentException("忽略草稿 Release")
        }
        if (root["prerelease"] == true) {
            throw IllegalArgumentException("忽略预发布 Release")
        }

        val tagName = (root["tag_name"] as? String)?.trim().orEmpty()
        val versionName = normalizeVersion(tagName)
            ?: throw IllegalArgumentException("Release tag_name 无效: $tagName")
        val title = (root["name"] as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: tagName
        val body = (root["body"] as? String).orEmpty()
        val rawHtmlUrl = (root["html_url"] as? String)?.trim().orEmpty()
        val htmlUrl = if (isTrustedReleaseUrl(rawHtmlUrl)) rawHtmlUrl else RELEASES_PAGE_URL
        val publishedAt = (root["published_at"] as? String)?.trim()?.takeIf { it.isNotEmpty() }

        val parsedAssets = mutableListOf<ReleaseAsset>()
        val assetsRaw = root["assets"] as? List<*>
        if (assetsRaw != null) {
            for (item in assetsRaw) {
                val obj = item as? Map<*, *> ?: continue
                val name = (obj["name"] as? String)?.trim().orEmpty()
                val downloadUrl = (obj["browser_download_url"] as? String)?.trim().orEmpty()
                if (name.isEmpty() || !isTrustedReleaseUrl(downloadUrl)) continue
                val sizeBytes = when (val s = obj["size"]) {
                    is Number -> s.toLong().coerceAtLeast(0L)
                    else -> 0L
                }
                val digestRaw = (obj["digest"] as? String)?.trim().orEmpty()
                val sha256 = SHA256_DIGEST_PATTERN.matchEntire(digestRaw)
                    ?.groupValues?.get(1)?.lowercase(Locale.US)
                parsedAssets += ReleaseAsset(
                    name = name,
                    downloadUrl = downloadUrl,
                    sizeBytes = sizeBytes,
                    sha256 = sha256,
                )
            }
        }

        val apkCandidates = parsedAssets.filter { it.name.endsWith(".apk", ignoreCase = true) }
        val apkAsset = apkCandidates.firstOrNull {
            it.name.startsWith("VoltSet-", ignoreCase = true)
        } ?: apkCandidates.firstOrNull()

        val zipCandidates = parsedAssets.filter { it.name.endsWith(".zip", ignoreCase = true) }
        val ksuZipAsset = zipCandidates.firstOrNull {
            it.name.startsWith("VoltSet-KSU-", ignoreCase = true)
        } ?: zipCandidates.firstOrNull()

        val curNormalized = normalizeVersion(currentVersion)
        val hasUpdate = curNormalized != null && compareSemVer(versionName, curNormalized) > 0

        return ReleaseUpdateInfo(
            tagName = tagName,
            versionName = versionName,
            title = title,
            body = body,
            htmlUrl = htmlUrl,
            publishedAt = publishedAt,
            apkAsset = apkAsset,
            ksuZipAsset = ksuZipAsset,
            currentVersion = currentVersion,
            hasUpdate = hasUpdate,
        )
    }

    /** Minimal strict RFC 8259 JSON reader. */
    private class JsonReader(private val input: String) {
        private var pos = 0

        fun parse(): Any? {
            skipWs()
            val value = parseValue()
            skipWs()
            if (pos != input.length) {
                throw IllegalArgumentException("JSON 末尾存在多余字符 (pos=$pos)")
            }
            return value
        }

        private fun parseValue(): Any? {
            skipWs()
            if (pos >= input.length) throw IllegalArgumentException("JSON 意外结束")
            return when (input[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> parseLiteral("true", true)
                'f' -> parseLiteral("false", false)
                'n' -> parseLiteral("null", null)
                '-', in '0'..'9' -> parseNumber()
                else -> throw IllegalArgumentException("JSON 非法字符 '${input[pos]}' (pos=$pos)")
            }
        }

        private fun parseObject(): Map<String, Any?> {
            expect('{')
            skipWs()
            val map = linkedMapOf<String, Any?>()
            if (pos < input.length && input[pos] == '}') {
                pos++
                return map
            }
            while (true) {
                skipWs()
                if (pos >= input.length || input[pos] != '"') {
                    throw IllegalArgumentException("JSON 对象键必须是字符串 (pos=$pos)")
                }
                val key = parseString()
                skipWs()
                expect(':')
                val value = parseValue()
                map[key] = value
                skipWs()
                if (pos >= input.length) throw IllegalArgumentException("JSON 对象未闭合")
                when (input[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> throw IllegalArgumentException("JSON 对象缺少逗号或闭合括号 (pos=$pos)")
                }
            }
        }

        private fun parseArray(): List<Any?> {
            expect('[')
            skipWs()
            val list = mutableListOf<Any?>()
            if (pos < input.length && input[pos] == ']') {
                pos++
                return list
            }
            while (true) {
                list += parseValue()
                skipWs()
                if (pos >= input.length) throw IllegalArgumentException("JSON 数组未闭合")
                when (input[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return list
                    }
                    else -> throw IllegalArgumentException("JSON 数组缺少逗号或闭合括号 (pos=$pos)")
                }
            }
        }

        private fun parseString(): String {
            expect('"')
            val sb = StringBuilder()
            while (pos < input.length) {
                val ch = input[pos++]
                when {
                    ch == '"' -> return sb.toString()
                    ch == '\\' -> {
                        if (pos >= input.length) throw IllegalArgumentException("JSON 转义未完成")
                        when (val esc = input[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > input.length) throw IllegalArgumentException("JSON Unicode 转义截断")
                                val hex = input.substring(pos, pos + 4)
                                val code = hex.toIntOrNull(16)
                                    ?: throw IllegalArgumentException("JSON Unicode 转义无效: \\u$hex")
                                pos += 4
                                sb.append(code.toChar())
                            }
                            else -> throw IllegalArgumentException("JSON 未知转义: \\$esc")
                        }
                    }
                    ch < ' ' -> throw IllegalArgumentException("JSON 字符串包含未转义控制字符")
                    else -> sb.append(ch)
                }
            }
            throw IllegalArgumentException("JSON 字符串未闭合")
        }

        private fun parseNumber(): Number {
            val start = pos
            if (input[pos] == '-') pos++
            if (pos >= input.length) throw IllegalArgumentException("JSON 数值无效")
            if (input[pos] == '0') {
                pos++
            } else if (input[pos] in '1'..'9') {
                while (pos < input.length && input[pos] in '0'..'9') pos++
            } else {
                throw IllegalArgumentException("JSON 数值无效 (pos=$pos)")
            }
            var isFloat = false
            if (pos < input.length && input[pos] == '.') {
                isFloat = true
                pos++
                if (pos >= input.length || input[pos] !in '0'..'9') {
                    throw IllegalArgumentException("JSON 小数部分无效")
                }
                while (pos < input.length && input[pos] in '0'..'9') pos++
            }
            if (pos < input.length && (input[pos] == 'e' || input[pos] == 'E')) {
                isFloat = true
                pos++
                if (pos < input.length && (input[pos] == '+' || input[pos] == '-')) pos++
                if (pos >= input.length || input[pos] !in '0'..'9') {
                    throw IllegalArgumentException("JSON 指数部分无效")
                }
                while (pos < input.length && input[pos] in '0'..'9') pos++
            }
            val token = input.substring(start, pos)
            return if (isFloat) {
                token.toDouble()
            } else {
                token.toLongOrNull() ?: token.toDouble()
            }
        }

        private fun parseLiteral(expected: String, value: Any?): Any? {
            if (!input.startsWith(expected, pos)) {
                throw IllegalArgumentException("JSON 期望字面量 $expected (pos=$pos)")
            }
            pos += expected.length
            return value
        }

        private fun expect(ch: Char) {
            if (pos >= input.length || input[pos] != ch) {
                throw IllegalArgumentException("JSON 期望 '$ch' (pos=$pos)")
            }
            pos++
        }

        private fun skipWs() {
            while (pos < input.length) {
                when (input[pos]) {
                    ' ', '\t', '\r', '\n' -> pos++
                    else -> return
                }
            }
        }
    }
}
