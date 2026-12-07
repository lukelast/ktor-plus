package net.ghue.ktp.ktor.http

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe

class ContentETagTest :
    StringSpec({
        "is the first half of the SHA-256 in lowercase hex" {
            contentETag("hello world") shouldBe "b94d27b9934d3e08a52e52d7da7dabfa"
        }

        "text and its UTF-8 bytes give the same tag" {
            val text = "héllo – wörld"

            contentETag(text.toByteArray(Charsets.UTF_8)) shouldBe contentETag(text)
        }

        "different content gives a different tag" {
            contentETag("version 1") shouldNotBe contentETag("version 2")
        }
    })
