package com.weekd.miracastreceiver.dlna

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.Locale

/** A small HTTP/1.x request reader for the UPnP control endpoint. */
internal data class UpnpHttpRequest(
    val method: String,
    val target: String,
    val version: String,
    val headers: Map<String, String>,
    val body: String
)

/**
 * Reads the entire HTTP entity, not just the first InputStream.read() result.
 * TCP is a byte stream: one read is never guaranteed to fill Content-Length.
 */
internal object UpnpHttpRequestReader {
    private const val MAX_REQUEST_LINE_BYTES = 8 * 1024
    private const val MAX_HEADER_BYTES = 64 * 1024
    private const val MAX_BODY_BYTES = 4 * 1024 * 1024

    @Throws(IOException::class)
    fun read(input: InputStream): UpnpHttpRequest? {
        val requestLine = readLine(input, MAX_REQUEST_LINE_BYTES) ?: return null
        if (requestLine.isBlank()) throw IOException("Empty HTTP request line")
        val parts = requestLine.trim().split(Regex("\\s+"), limit = 3)
        if (parts.size != 3) throw IOException("Malformed HTTP request line")

        val headers = linkedMapOf<String, String>()
        var consumedHeaderBytes = requestLine.toByteArray(StandardCharsets.ISO_8859_1).size + 2
        while (true) {
            val line = readLine(input, MAX_HEADER_BYTES) ?: throw EOFException("Unexpected EOF in HTTP headers")
            consumedHeaderBytes += line.toByteArray(StandardCharsets.ISO_8859_1).size + 2
            if (consumedHeaderBytes > MAX_HEADER_BYTES) throw IOException("HTTP headers too large")
            if (line.isEmpty()) break

            val separator = line.indexOf(':')
            if (separator <= 0) continue
            val key = line.substring(0, separator).trim().lowercase(Locale.ROOT)
            val value = line.substring(separator + 1).trim()
            if (key.isNotEmpty()) {
                // Multiple values are uncommon for UPnP; retain both rather than silently
                // discarding the first header (notably for Transfer-Encoding).
                headers[key] = headers[key]?.let { "$it, $value" } ?: value
            }
        }

        val bodyBytes = when {
            headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true -> readChunked(input)
            else -> {
                val length = headers["content-length"]?.toLongOrNull() ?: 0L
                if (length < 0 || length > MAX_BODY_BYTES) throw IOException("Invalid HTTP Content-Length: $length")
                readExactly(input, length.toInt())
            }
        }
        val charset = parseCharset(headers["content-type"])
        return UpnpHttpRequest(
            method = parts[0].uppercase(Locale.ROOT),
            target = parts[1],
            version = parts[2],
            headers = headers,
            body = String(bodyBytes, charset)
        )
    }

    private fun parseCharset(contentType: String?): java.nio.charset.Charset {
        val value = contentType?.let { Regex("(?i)charset\\s*=\\s*([^;]+)").find(it)?.groupValues?.getOrNull(1) }?.trim()?.trim('"', '\'')
        if (value.isNullOrBlank()) return StandardCharsets.UTF_8
        return runCatching { java.nio.charset.Charset.forName(value) }.getOrDefault(StandardCharsets.UTF_8)
    }

    @Throws(IOException::class)
    private fun readLine(input: InputStream, maxBytes: Int): String? {
        val bytes = ByteArrayOutputStream()
        while (true) {
            val value = input.read()
            if (value == -1) {
                if (bytes.size() == 0) return null
                break
            }
            if (value == '\n'.code) break
            if (bytes.size() >= maxBytes) throw IOException("HTTP line too long")
            bytes.write(value)
        }
        val data = bytes.toByteArray()
        val size = if (data.isNotEmpty() && data.last() == '\r'.code.toByte()) data.size - 1 else data.size
        return String(data, 0, size, StandardCharsets.ISO_8859_1)
    }

    @Throws(IOException::class)
    private fun readExactly(input: InputStream, count: Int): ByteArray {
        if (count == 0) return ByteArray(0)
        val result = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val read = input.read(result, offset, count - offset)
            if (read < 0) throw EOFException("HTTP body ended after $offset of $count bytes")
            if (read == 0) continue
            offset += read
        }
        return result
    }

    @Throws(IOException::class)
    private fun readChunked(input: InputStream): ByteArray {
        val output = ByteArrayOutputStream()
        while (true) {
            val sizeLine = readLine(input, 128) ?: throw EOFException("Missing HTTP chunk size")
            val size = sizeLine.substringBefore(';').trim().toLongOrNull(16)
                ?: throw IOException("Invalid HTTP chunk size")
            if (size < 0 || size > MAX_BODY_BYTES || output.size().toLong() + size > MAX_BODY_BYTES) {
                throw IOException("Chunked HTTP body too large")
            }
            if (size == 0L) {
                // Consume optional trailer headers.
                while (true) {
                    val trailer = readLine(input, MAX_HEADER_BYTES)
                        ?: throw EOFException("Unexpected EOF in HTTP trailers")
                    if (trailer.isEmpty()) break
                }
                return output.toByteArray()
            }
            output.write(readExactly(input, size.toInt()))
            val terminator = readLine(input, 2)
            if (terminator != "") throw IOException("Malformed HTTP chunk terminator")
        }
    }
}
