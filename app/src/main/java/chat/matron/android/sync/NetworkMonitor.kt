package chat.matron.android.sync

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network

/// Decides what a default-network report means for a connection that may be
/// open: nothing, "try now" (there was no network, or this is the first
/// report), or "the network under you changed".
///
/// The system reports the current default network as soon as a listener is
/// registered. That first report is not a change: a socket opened a moment
/// ago at launch is on that very network and must not be dropped.
class NetworkChangeTracker {
    private var current: Any? = null
    private var heardFirst = false

    /// A default network is available. Returns `null` for a repeat of the
    /// one already known, else whether an open connection is on a network
    /// that is no longer the default.
    @Synchronized
    fun available(network: Any): Boolean? {
        if (network == current) return null
        val changed = heardFirst
        heardFirst = true
        current = network
        return changed
    }

    @Synchronized
    fun lost(network: Any) {
        if (network == current) current = null
        heardFirst = true
    }
}

/// Watches the device's default network and calls [onAvailable] when one
/// comes (back) or is replaced by another, with whether it changed under a
/// connection that may be open. Without it a reconnect waits out its backoff,
/// up to a minute, after the signal has returned.
class NetworkMonitor(
    private val context: Context,
    private val onAvailable: (changed: Boolean) -> Unit,
) {
    private val tracker = NetworkChangeTracker()

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            tracker.available(network)?.let(onAvailable)
        }

        override fun onLost(network: Network) {
            tracker.lost(network)
        }
    }

    fun start() {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return
        manager.registerDefaultNetworkCallback(callback)
    }

    fun stop() {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return
        runCatching { manager.unregisterNetworkCallback(callback) }
    }
}
