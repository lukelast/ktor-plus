package net.ghue.ktp.ktor.start

import jdk.jfr.FlightRecorder

internal const val NETTY_JFR_PROPERTY = "io.netty.jfr.enabled"

/** Netty 4.2's buffer events load JFR's metadata on the first connection even with no recording. */
internal fun disableNettyJfrEventsUnlessJfrInUse(
    jfrInUse: () -> Boolean = FlightRecorder::isInitialized
) {
    if (System.getProperty(NETTY_JFR_PROPERTY) == null && !jfrInUse()) {
        System.setProperty(NETTY_JFR_PROPERTY, "false")
    }
}
