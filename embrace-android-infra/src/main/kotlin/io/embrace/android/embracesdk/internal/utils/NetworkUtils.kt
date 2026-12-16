@file:Suppress("DEPRECATION")

package io.embrace.android.embracesdk.internal.utils

import java.net.MalformedURLException
import java.net.URL
import java.nio.charset.Charset
import java.util.regex.Pattern

object NetworkUtils {

    private const val TRACE_ID_MAXIMUM_ALLOWED_LENGTH = 64
    private const val DNS_PATTERN =
        "([a-zA-Z0-9]([a-zA-Z0-9\\-]{0,63}[a-zA-Z0-9])?)(\\.[a-zA-Z]{1,63})(\\.[a-zA-Z]{1,2})?$"
    private const val IPV4_PATTERN =
        "^((25[0-5]|2[0-4][0-9]|[01]?[0-9][0-9]?)\\.){3}(25[0-5]|2[0-4][0-9]|[01]?[0-9][0-9]?)$"
    private const val IPV6_PATTERN = "(([a-fA-F0-9]{1,4}|):){1,7}([a-fA-F0-9]{1,4}|:)"

    private val IpAddrPattern = Pattern.compile("$IPV4_PATTERN|$IPV6_PATTERN")
    private val DomainPattern = Pattern.compile("localhost|$DNS_PATTERN|$IPV4_PATTERN|$IPV6_PATTERN")
    private const val SCHEME_SEPARATOR = "://"

    fun getValidTraceId(traceId: String?): String? {
        if (traceId == null) {
            return null
        }

        if (!Charset.forName("US-ASCII").newEncoder().canEncode(traceId)) {
            return null
        }

        return if (traceId.length > TRACE_ID_MAXIMUM_ALLOWED_LENGTH) {
            traceId.substring(0, TRACE_ID_MAXIMUM_ALLOWED_LENGTH)
        } else {
            traceId
        }
    }

    /**
     * Gets the host of a URL.
     *
     * @param originalUrl the URL
     * @return the hostname or IP address
     */
    fun getDomain(originalUrl: String): String? {
        // This is necessary for the "new URL(url)" logic.
        val httpUrl = withHttpScheme(originalUrl)
        val url = if (!httpUrl.startsWith("http")) "http://$httpUrl" else httpUrl

        val matcher = try {
            DomainPattern.matcher(URL(url).host)
        } catch (ignored: MalformedURLException) {
            DomainPattern.matcher(url)
        }

        return when {
            matcher.find() -> matcher.group(0)
            else -> null
        }
    }

    /**
     * Tests whether a hostname is an IP address
     *
     * @param domain the hostname to test
     * @return true if the domain is an IP address, false otherwise
     */
    fun isIpAddress(domain: String?): Boolean =
        if (domain == null) false else IpAddrPattern.matcher(domain).find()

    /**
     * Strips off the userinfo, query string and hash fragment from a URL.
     *
     * @param url the URL to parse
     * @return the URL with any `user:password@` userinfo, hash fragment and query string parameters removed
     */
    fun stripUrl(url: String): String {
        val terminalPos = url.indexOfFirst { it == '?' || it == '#' }
        val withoutQuery = if (terminalPos < 0) url else url.substring(0, terminalPos)
        return stripUserInfo(withoutQuery)
    }

    /**
     * Applies [stripUrl] to every absolute URL found in free text, such as an exception message.
     * HttpURLConnection's `FileNotFoundException`, for example, uses the full request URL as its message.
     *
     * @param text the text to sanitize
     * @return the text with the userinfo, query string and hash fragment removed from each URL
     */
    fun stripUrlsInText(text: String): String {
        var separator = text.indexOf(SCHEME_SEPARATOR)
        if (separator < 0) {
            return text
        }
        val result = StringBuilder(text.length)
        var copied = 0
        while (separator >= 0) {
            var start = separator
            while (start > copied && isSchemeChar(text[start - 1])) {
                start--
            }
            while (start < separator && !isAsciiLetter(text[start])) {
                start++
            }
            val bodyStart = separator + SCHEME_SEPARATOR.length
            var end = bodyStart
            if (start < separator) {
                while (end < text.length && isUrlChar(text[end])) {
                    end++
                }
            }
            if (end > bodyStart) {
                result.append(text, copied, start).append(stripUrl(text.substring(start, end)))
                copied = end
                separator = text.indexOf(SCHEME_SEPARATOR, end)
            } else {
                separator = text.indexOf(SCHEME_SEPARATOR, separator + 1)
            }
        }
        return result.append(text, copied, text.length).toString()
    }

    private fun isAsciiLetter(c: Char): Boolean = c in 'a'..'z' || c in 'A'..'Z'

    private fun isSchemeChar(c: Char): Boolean = isAsciiLetter(c) || c in '0'..'9' || c == '+' || c == '.' || c == '-'

    private fun isUrlChar(c: Char): Boolean = c !in " \t\n\u000B\u000C\r\"'<>" && !Character.isSpaceChar(c)

    private fun stripUserInfo(url: String): String {
        val schemeSeparator = url.indexOf("://")
        val authorityStart = if (schemeSeparator < 0) 0 else schemeSeparator + 3
        val pathStart = url.indexOf('/', authorityStart).let { if (it < 0) url.length else it }
        val userInfoEnd = url.lastIndexOf('@', pathStart - 1)
        return if (userInfoEnd < authorityStart) {
            url
        } else {
            url.substring(0, authorityStart) + url.substring(userInfoEnd + 1)
        }
    }

    fun getUrlPath(url: String?): String? = try {
        URL(url?.let(::withHttpScheme)).path
    } catch (exception: Exception) {
        ""
    }

    /**
     * Replaces any scheme with http, as [URL] can only parse schemes it has a handler for.
     */
    private fun withHttpScheme(url: String): String {
        val separator = url.indexOf(SCHEME_SEPARATOR)
        val hasScheme = separator > 0 && (0 until separator).all { isSchemeChar(url[it]) }
        return if (hasScheme) "http" + url.substring(separator) else url
    }
}
