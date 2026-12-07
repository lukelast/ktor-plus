package net.ghue.ktp.ktor.start

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe

class NettyJfrTest :
    StringSpec({
        val before = System.getProperty(NETTY_JFR_PROPERTY)
        afterEach {
            if (before == null) System.clearProperty(NETTY_JFR_PROPERTY)
            else System.setProperty(NETTY_JFR_PROPERTY, before)
        }

        "Netty's JFR events are switched off when JFR is not in use" {
            System.clearProperty(NETTY_JFR_PROPERTY)
            disableNettyJfrEventsUnlessJfrInUse(jfrInUse = { false })
            System.getProperty(NETTY_JFR_PROPERTY) shouldBe "false"
        }

        "Netty's JFR events stay on when JFR is in use" {
            System.clearProperty(NETTY_JFR_PROPERTY)
            disableNettyJfrEventsUnlessJfrInUse(jfrInUse = { true })
            System.getProperty(NETTY_JFR_PROPERTY) shouldBe null
        }

        "an explicitly set property is left alone" {
            System.setProperty(NETTY_JFR_PROPERTY, "true")
            disableNettyJfrEventsUnlessJfrInUse(jfrInUse = { false })
            System.getProperty(NETTY_JFR_PROPERTY) shouldBe "true"
        }
    })
