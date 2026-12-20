package dev.moriya.vpn.extensions

import android.content.Context
import android.net.Network
import dev.moriya.vpn.tunnel.TunnelStatus

/**
 * Extensions — app-side features hosted by the VPN service (v1.0.0,
 * DESIGN.md §9).
 *
 * The founding reason this app exists (Moriya, 2026-11-15): the stock
 * VPN app cannot carry logic of our own, while this app — designated
 * as the always-on VPN, so the system revives it — can host small
 * features next to the tunnel: health watching, startup management,
 * a proxy, and whatever comes next. Extensions are how those features
 * are added without touching the tunnel layers.
 *
 * Layering: this package is app-side (Layers 1–2 territory). It sees
 * the backend only as [dev.moriya.vpn.tunnel.TunnelBackend] status —
 * never a Layer 3 type, never libtailscale.
 */

/** Static description of one built-in extension. */
data class ExtensionInfo(
    /** Stable id; used for the persisted enabled flag. Never rename. */
    val id: String,
    val displayName: String,
    val defaultEnabled: Boolean,
    /** One-line explanation shown under the switch in the UI. */
    val description: String,
)

/**
 * One extension. Implementations must be cheap to construct (the
 * manager builds all of them) and do their work only between
 * [start] and [stop]. All methods may be called from arbitrary
 * threads; implementations keep their own state thread-safe.
 */
interface VpnExtension {
    val info: ExtensionInfo

    /** Begin work. [context] is the host service's application context. */
    fun start(context: Context)

    /** Stop work and release timers/threads. Safe to call when not started. */
    fun stop()

    /**
     * The tunnel backend's status changed (state, addresses, DNS
     * flags — Layer 2 terms only). Delivered only while started.
     */
    fun onTunnelStatus(status: TunnelStatus) {}

    /** One-line status for the UI. Safe to call started or not. */
    fun statusText(): String
}

/** Registry of the built-in extensions, in UI display order. */
object Extensions {

    val HEALTH = ExtensionInfo(
        id = "health",
        displayName = "Health check",
        // Pure observation; on by default so the watcher half of the
        // helper exists even before startup management is opted into.
        defaultEnabled = true,
        description = "Polls the node stack's health endpoint on this " +
            "device every 60 s and records the result.",
    )

    val STARTUP_MANAGEMENT = ExtensionInfo(
        id = "startup-management",
        displayName = "Startup management",
        // Acts on another app (starts phone-node), so it is opt-in.
        defaultEnabled = false,
        description = "When the health check keeps failing, restarts " +
            "phone-node; also starts it once when the tunnel connects.",
    )

    val PROXY = ExtensionInfo(
        id = "proxy",
        displayName = "Proxy",
        // Opens a listening socket, so it is opt-in like startup
        // management.
        defaultEnabled = false,
        description = "Forward proxy on this node's tailnet address " +
            "(port 8080) for Moriya's own devices; traffic leaves " +
            "through this phone's network.",
    )

    val ADB_KEEPALIVE = ExtensionInfo(
        id = "adb-keepalive",
        displayName = "ADB keepalive",
        // Writes a system setting, so it is opt-in like startup
        // management.
        defaultEnabled = false,
        description = "Keeps wireless debugging on: if it turns " +
            "itself off while Wi-Fi is connected, turns it back on " +
            "so adb on port 5555 keeps answering. Also serves a " +
            "token-guarded control endpoint on this node's tailnet " +
            "address (port 8091) so the VM can turn USB debugging " +
            "on/off when wireless debugging is unavailable (e.g. " +
            "on mobile data). Needs a one-time grant: " +
            "adb shell pm grant dev.moriya.vpn " +
            "android.permission.WRITE_SECURE_SETTINGS",
    )

    val SPEED_METER = ExtensionInfo(
        id = "speed-meter",
        displayName = "Speed meter",
        // Draws a persistent status-bar icon, so it is opt-in like
        // startup management and the proxy.
        defaultEnabled = false,
        description = "Shows the device's current total network " +
            "speed in the status bar, always in MB/s, refreshed on " +
            "the interval below while the screen is on. Stops " +
            "entirely while the screen is off or the switch is off.",
    )

    val POWER_OBSERVER = ExtensionInfo(
        id = "power-observer",
        displayName = "Power observer",
        // Pure observation, like Health: writes only its own
        // app-private log, opens no socket, holds no wakelock.
        defaultEnabled = true,
        description = "Records battery charge vs screen/charging/" +
            "audio state every 5 minutes to an on-device log, so " +
            "standby drain can be separated from background " +
            "playback. No wakelock: screen-off sampling is " +
            "opportunistic and gaps are recorded. The log stays " +
            "on this device and is readable only through the " +
            "token-guarded control endpoint (port 8091). " +
            "Foreground-package records additionally need Usage " +
            "access granted in Settings > Special access.",
    )

    val ALL: List<ExtensionInfo> = listOf(
        HEALTH, STARTUP_MANAGEMENT, PROXY, ADB_KEEPALIVE, SPEED_METER,
        POWER_OBSERVER,
    )

    /**
     * Build the extension instances. [healthResults] is the shared
     * channel between them: the Health extension publishes into it,
     * Startup management consumes from it (wired by the host, per
     * the v1.0.0 design). [underlyingNetwork] supplies the host's
     * current non-VPN network (Layer 1's DefaultNetworkTracker pick,
     * passed through by the manager) for extensions that care about
     * the physical network — the Proxy binds its outbound sockets
     * to it, and ADB keepalive reads its transports to tell Wi-Fi
     * from mobile data; it is a Layer 1 facility, not a backend
     * type.
     */
    fun createAll(
        healthResults: HealthResults,
        underlyingNetwork: () -> Network?,
    ): List<VpnExtension> {
        // Power observer owns its log files; the ADB control
        // endpoint serves retrieval through this channel, so the
        // two extensions never reference each other (§9.10).
        val powerObservations = PowerObservationChannel()
        return listOf(
            HealthExtension(HEALTH, healthResults),
            StartupManagementExtension(STARTUP_MANAGEMENT, healthResults),
            ProxyExtension(PROXY, underlyingNetwork),
            AdbKeepaliveExtension(
                ADB_KEEPALIVE, underlyingNetwork, powerObservations,
            ),
            SpeedMeterExtension(SPEED_METER),
            PowerObserverExtension(
                POWER_OBSERVER, underlyingNetwork, powerObservations,
            ),
        )
    }
}
