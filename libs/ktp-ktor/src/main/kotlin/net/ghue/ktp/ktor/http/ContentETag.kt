package net.ghue.ktp.ktor.http

import net.ghue.ktp.core.sha256

// Half a SHA-256 is plenty to tell two versions of one resource apart and keeps the header short.
private const val ETAG_BYTES = 16

/** Unquoted ETag value of [text]: equal content gets the same tag on every instance. */
fun contentETag(text: String): String =
    text.sha256().take(ETAG_BYTES).joinToString("") { "%02x".format(it) }
