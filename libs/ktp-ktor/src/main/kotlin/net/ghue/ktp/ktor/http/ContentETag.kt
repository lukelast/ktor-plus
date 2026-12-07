package net.ghue.ktp.ktor.http

import java.util.HexFormat
import net.ghue.ktp.core.sha256

// Half a SHA-256 is plenty to tell two versions of one resource apart and keeps the header short.
private const val ETAG_BYTES = 16

/** Unquoted ETag value of [bytes]; cost grows with size, so compute it once and cache it. */
fun contentETag(bytes: ByteArray): String = HexFormat.of().formatHex(bytes.sha256(), 0, ETAG_BYTES)

/** [contentETag] of [text] as UTF-8; pass the bytes instead when you have them, to skip a copy. */
fun contentETag(text: String): String = contentETag(text.toByteArray(Charsets.UTF_8))
