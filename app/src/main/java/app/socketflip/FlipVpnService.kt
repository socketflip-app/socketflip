package app.socketflip

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.Settings
import android.service.quicksettings.TileService
import android.util.Log
import android.widget.Toast
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArraySet

/**
 * A per-app VPN that routes nothing.
 *
 * Whenever a VPN covering an app comes up or goes down, Android closes that app's
 * open sockets. The app sees its connection drop and reconnects at once, over the
 * normal network, because the tunnel only claims one unused /32 address.
 *
 * Every flip is exactly ONE state change (up, or down), so every tap is exactly one
 * clean disconnect. Bringing the tunnel up and immediately down again would hit the
 * app twice, and a reconnect that lands between the two can wedge.
 */
class FlipVpnService : VpnService() {

    private var netCallback: ConnectivityManager.NetworkCallback? = null

    companion object {
        const val ACTION_FLIP = "app.socketflip.action.FLIP"
        const val ACTION_STOP = "app.socketflip.action.STOP"
        const val ACTION_CHECK = "app.socketflip.action.CHECK"

        private const val TAG = "SocketFlip"
        // A private /32 pair the target app will never talk to, so nothing is routed.
        private const val TUN_ADDRESS = "10.111.222.1"
        private const val TUN_ROUTE = "10.111.222.2"
        private const val WARN_CHANNEL = "warnings"
        private const val WARN_ID = 2
        private const val PROBLEM_ID = 3
        // The second tap that confirms a flip past the limit must come within this.
        private const val CONFIRM_MS = 4000L
        private val FALLBACK_DNS = listOf("1.1.1.1", "9.9.9.9")

        @Volatile private var tun: ParcelFileDescriptor? = null
        @Volatile private var lastFlip = 0L
        @Volatile private var matchFlips = 0
        // When the last reconnect was counted (a flip or a restart); separate from
        // lastFlip, which also moves when the tunnel is merely stopped.
        @Volatile private var lastCounted = 0L
        @Volatile private var limitWarnedAt = 0L

        /**
         * Reconnects this game, flips and emergency restarts alike: SocketFlip cannot
         * see games, so a quiet spell (Settings, 6 minutes by default) starts a new
         * count, or the notification's New game resets it. 0 with the counter off.
         */
        fun flipsThisMatch(context: Context): Int =
            if (!Prefs.flipCounter(context)) 0 else rawCount(context)

        private fun rawCount(context: Context): Int =
            MatchCount.current(matchFlips, lastCounted, SystemClock.elapsedRealtime(), Prefs.matchGapMs(context))

        /** Milliseconds until a quiet spell resets the count, so the badge can redraw then. */
        fun matchResetIn(context: Context): Long =
            MatchCount.resetIn(lastCounted, SystemClock.elapsedRealtime(), Prefs.matchGapMs(context))

        /**
         * Counts one reconnect of the target: a flip, a restart, or a disconnect
         * SocketFlip did not cause, added by hand with +1. Kept even with the counter off, so
         * switching it on mid-game shows the right number. Main thread only.
         */
        fun countReconnect(context: Context) {
            matchFlips = rawCount(context) + 1
            lastCounted = SystemClock.elapsedRealtime()
            limitWarnedAt = 0L
            listeners.forEach { it() }
        }

        fun newMatch() {
            matchFlips = 0
            lastCounted = 0L
            listeners.forEach { it() }
        }

        val isUp: Boolean get() = tun != null

        /**
         * Same resolvers, ignoring order: a DHCP renew often lists the same servers
         * in a different order, and that must not rebuild the tunnel (a rebuild is
         * an extra disconnect for the target app). Pure, so the unit tests cover it.
         */
        fun sameDns(a: List<InetAddress>, b: List<InetAddress>): Boolean =
            a.map { it.hostAddress }.toSet() == b.map { it.hostAddress }.toSet()

        /** Called on the main thread whenever the tunnel goes up or down. */
        val listeners = CopyOnWriteArraySet<() -> Unit>()

        /**
         * How much of the cooldown is left, from 1 (just flipped) to 0 (ready).
         * A second disconnect while the target is still reconnecting can leave it
         * stuck on its reconnect screen, so flips are spaced at least this far apart.
         */
        fun cooldownLeft(context: Context): Float {
            if (lastFlip == 0L) return 0f
            val total = Prefs.cooldownMs(context)
            val left = lastFlip + total - SystemClock.elapsedRealtime()
            return if (left <= 0) 0f else left.toFloat() / total
        }

        /**
         * The network's IPv4 resolvers (the tunnel has an IPv4 address only, and a
         * link-local one cannot be reached from it), or public ones if none are left.
         * Pure, so the unit tests cover it.
         */
        fun pickDns(servers: List<InetAddress>): List<InetAddress> =
            servers.filter { it is Inet4Address && !it.isLinkLocalAddress }
                .ifEmpty { FALLBACK_DNS.map { InetAddress.getByName(it) } }

        /**
         * The servers to give the tunnel. With Private DNS set to a provider name, none:
         * Android then gives a VPN network only the provider addresses the VPN has a
         * route to, and ignores plain servers, so copied ones would leave the ticked apps
         * with no resolver at all (GitHub issue 1). A VPN with no DNS servers makes netd
         * send their lookups out over the real network instead, Private DNS included.
         * Automatic or Off: the network's plain servers, as before. Pure, so the unit
         * tests cover it.
         */
        fun tunnelDns(servers: List<InetAddress>, privateDnsName: String?): List<InetAddress> =
            if (privateDnsName != null) emptyList() else pickDns(servers)

        /**
         * The provider name when Private DNS is set to one, else null (see [tunnelDns]).
         */
        // SocketFlip is never inside its own tunnel, so activeNetwork is the real network.
        fun strictPrivateDns(context: Context): String? = try {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            cm?.activeNetwork?.let { cm.getLinkProperties(it)?.privateDnsServerName }
        } catch (e: SecurityException) {
            null
        }

        /**
         * True when the tunnel is up in Private DNS provider mode but still carries DNS
         * servers, so the ticked apps have no resolver (a tunnel built before the setting
         * changed that could not be rebuilt). The fallback that keeps the old warning.
         */
        // While our tunnel is up, the VPN network that is there is ours.
        fun privateDnsBlocked(context: Context): Boolean = try {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            @Suppress("DEPRECATION")
            tun != null && cm != null && cm.allNetworks.any { n ->
                cm.getNetworkCapabilities(n)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true &&
                    cm.getLinkProperties(n)?.let { it.privateDnsServerName != null && it.dnsServers.isNotEmpty() } == true
            }
        } catch (e: SecurityException) {
            false
        }

        /**
         * True when a VPN other than SocketFlip is carrying this phone's traffic.
         * SocketFlip's own tunnel never covers SocketFlip itself, so any VPN seen
         * here belongs to another app, and bringing ours up will replace it.
         */
        // Looks at every network, not just activeNetwork: a per-app VPN (one that only covers a
        // game, say) is not SocketFlip's own default network, so activeNetwork never shows it.
        // While our tunnel is up, the VPN that is there is ours.
        fun otherVpnActive(context: Context): Boolean = try {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            @Suppress("DEPRECATION")
            tun == null && cm != null && cm.allNetworks.any { n ->
                cm.getNetworkCapabilities(n)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            }
        } catch (e: SecurityException) {
            false
        }

        /**
         * A real error, as opposed to a hint like "still reconnecting". A toast over a
         * full-screen game is gone before it can be read, so the reason goes into a
         * notification on the Problems channel that opens Check setup, and the toast
         * only points at it. Without notifications the toast carries the whole reason.
         */
        fun problem(context: Context, text: String) {
            val nm = context.getSystemService(NotificationManager::class.java)
            val shown = try {
                nm.createNotificationChannel(warnChannel(context))
                if (!nm.areNotificationsEnabled() ||
                    nm.getNotificationChannel(WARN_CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE
                ) {
                    false
                } else {
                    val check = PendingIntent.getActivity(
                        context, 5,
                        Intent(context, CheckActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                    )
                    nm.notify(
                        PROBLEM_ID,
                        Notification.Builder(context, WARN_CHANNEL)
                            .setSmallIcon(R.drawable.ic_flip)
                            .setContentTitle(context.getString(R.string.problem_title))
                            .setContentText(text)
                            .setStyle(Notification.BigTextStyle().bigText(text))
                            .setContentIntent(check)
                            .setAutoCancel(true)
                            .build()
                    )
                    true
                }
            } catch (e: Exception) {
                Log.w(TAG, "could not post the problem notification", e)
                false
            }
            Toast.makeText(context, if (shown) context.getString(R.string.problem_toast) else text, Toast.LENGTH_SHORT).show()
        }

        private fun warnChannel(context: Context) =
            NotificationChannel(WARN_CHANNEL, context.getString(R.string.warn_channel), NotificationManager.IMPORTANCE_HIGH)

        fun flip(context: Context) = send(context, ACTION_FLIP)

        fun stop(context: Context) = send(context, ACTION_STOP)

        /** Warns if SocketFlip has been made the Always-on VPN (see [warnIfAlwaysOn]). */
        fun check(context: Context) = send(context, ACTION_CHECK)

        private fun send(context: Context, action: String) {
            try {
                context.startService(Intent(context, FlipVpnService::class.java).setAction(action))
            } catch (e: IllegalStateException) {
                // Background start refused: say so, or a tile tap would do nothing at all.
                Log.w(TAG, "could not start service for $action", e)
                problem(context, context.getString(R.string.start_failed))
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Never crash: a crash dialog would land on top of the target app.
        try {
            when (intent?.action) {
                ACTION_FLIP -> flipOnce()
                ACTION_STOP -> stopTunnel()
            }
            warnIfAlwaysOn()
        } catch (e: Exception) {
            Log.e(TAG, "flip failed", e)
            problem(this, getString(R.string.flip_failed, e.message ?: e.javaClass.simpleName))
        }
        refreshTile()
        // Only stop if no newer command is queued: a FLIP right behind this one may
        // have just brought the tunnel up, and stopping would take it down again.
        if (tun == null) stopSelfResult(startId)
        return START_NOT_STICKY
    }

    private fun flipOnce() {
        val now = SystemClock.elapsedRealtime()
        if (cooldownLeft(this) > 0f) {
            if (Prefs.hints(this)) toast(getString(R.string.cooldown))
            return
        }
        // Past the limit the first tap only warns; a second within a few seconds flips.
        val count = flipsThisMatch(this)
        if (count >= Prefs.flipLimit(this) && now - limitWarnedAt > CONFIRM_MS) {
            limitWarnedAt = now
            toast(resources.getQuantityString(R.plurals.flip_limit, count, count))
            return
        }
        val wasUp = tun != null
        if (wasUp) down() else {
            val replacing = otherVpnActive(this)
            up()
            if (replacing && tun != null && Prefs.hints(this)) toast(getString(R.string.replaced_vpn))
        }
        // Only a real state change disconnected the app; a flip that bailed must not
        // hold the next tap back behind the cooldown.
        if ((tun != null) != wasUp) {
            lastFlip = now
            countReconnect(this)
            Prefs.countFlip(this)
        }
    }

    /**
     * Taking the tunnel down closes the target's connections just like a flip, so it
     * starts the cooldown too: the next tap then waits instead of hitting the target
     * a second time while it is still reconnecting.
     */
    private fun stopTunnel() {
        if (tun == null) return
        down()
        lastFlip = SystemClock.elapsedRealtime()
    }

    private fun up() {
        // Check the targets first: prepare() below is not a harmless question, it takes
        // the VPN slot from any other VPN app, so never call it for a flip that cannot work.
        val targets = Prefs.checked(this).filter { installed(it) }
        if (targets.isEmpty()) {
            problem(this, getString(if (Prefs.checked(this).isEmpty()) R.string.target_unset else R.string.target_missing))
            return
        }
        if (prepare(this) != null) {
            // Permission was there before, so something took it: almost always another
            // VPN app set as Always-on, which Android will not let SocketFlip replace.
            problem(this, getString(if (Prefs.vpnWorked(this)) R.string.vpn_taken else R.string.need_vpn))
            return
        }
        val dns = dnsServers()
        tun = establish(targets, dns)
        Log.i(TAG, "tunnel up for $targets: ${tun != null}")
        // null means the system refused, most often because another app holds Always-on.
        if (tun == null) {
            problem(this, getString(R.string.tunnel_failed))
        } else {
            // It works now, so an earlier problem notification no longer applies.
            getSystemService(NotificationManager::class.java).cancel(PROBLEM_ID)
            Prefs.setVpnWorked(this)
            watchNetwork(targets, dns)
            // The flip itself worked, but the apps cannot reconnect: say why.
            if (privateDnsBlocked(this)) {
                problem(this, getString(R.string.private_dns_problem, strictPrivateDns(this) ?: "?"))
            }
        }
    }

    private fun installed(pkg: String): Boolean = try {
        packageManager.getApplicationInfo(pkg, 0)
        true
    } catch (e: PackageManager.NameNotFoundException) {
        false
    }

    /** One tunnel covering every ticked app, so one state change reconnects them all. */
    private fun establish(targets: List<String>, dns: List<InetAddress>): ParcelFileDescriptor? {
        val builder = Builder()
            .setSession(getString(R.string.app_name))
            .addAddress(TUN_ADDRESS, 32)
            .addRoute(TUN_ROUTE, 32)
            .setMtu(1280)
            .setBlocking(false)
            .setMetered(false)
        targets.forEach { builder.addAllowedApplication(it) }
        dns.forEach { builder.addDnsServer(it) }
        return builder.establish()
    }

    /**
     * The tunnel copies the network's DNS servers when it comes up. If the phone
     * then moves network (home Wi-Fi to mobile data, say) those servers can be out
     * of reach, typically a router or LAN resolver, and every lookup the target app
     * makes fails while the tunnel is up. So while it is up, follow the default
     * network and rebuild the tunnel with the new servers when they change.
     *
     * The network change has already dropped the target app's connections, and its
     * reconnect cannot succeed until DNS works, so the rebuild costs no extra
     * disconnect that matters.
     */
    private fun watchNetwork(targets: List<String>, initial: List<InetAddress>) {
        unwatchNetwork()
        var current = initial
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) {
                if (tun == null) return
                // Also catches Private DNS being set to a name, or back, while the tunnel is up.
                val fresh = tunnelDns(lp.dnsServers, lp.privateDnsServerName)
                if (sameDns(fresh, current)) return
                Log.i(TAG, "network DNS changed, rebuilding tunnel")
                try {
                    val old = tun
                    val replacement = establish(targets, fresh) ?: return
                    tun = replacement
                    current = fresh
                    try {
                        old?.close()
                    } catch (e: Exception) {
                        Log.w(TAG, "close of old tunnel failed", e)
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "tunnel rebuild failed", e)
                }
            }
        }
        try {
            getSystemService(ConnectivityManager::class.java)
                ?.registerDefaultNetworkCallback(cb, Handler(Looper.getMainLooper()))
            netCallback = cb
        } catch (e: Exception) {
            Log.w(TAG, "could not watch the network", e)
        }
    }

    private fun unwatchNetwork() {
        netCallback?.let {
            try {
                getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(it)
            } catch (e: Exception) {
                Log.w(TAG, "unregister failed", e)
            }
        }
        netCallback = null
    }

    private fun down() {
        unwatchNetwork()
        tun?.let {
            try {
                it.close()
            } catch (e: Exception) {
                Log.w(TAG, "close failed", e)
            }
            Log.i(TAG, "tunnel down")
        }
        tun = null
    }

    /**
     * The tunnel must hand the app a resolver, or its lookups fail while the tunnel
     * is up. Reuse the current network's servers (they are reached outside the
     * tunnel, since it routes nothing), falling back to public resolvers; with
     * Private DNS set to a name, none, see [tunnelDns].
     */
    private fun dnsServers(): List<InetAddress> {
        val lp = try {
            val cm = getSystemService(ConnectivityManager::class.java)
            cm?.activeNetwork?.let { cm.getLinkProperties(it) }
        } catch (e: SecurityException) {
            null
        }
        return tunnelDns(lp?.dnsServers.orEmpty(), lp?.privateDnsServerName)
    }

    /**
     * SocketFlip's tunnel carries no traffic, so as the Always-on VPN with "Block
     * connections without VPN" it cuts the whole phone off the internet. Android
     * starts us with the plain VpnService action in that case. Refuse to act as
     * one and send the user straight to the setting.
     */
    private fun warnIfAlwaysOn() {
        if (!isAlwaysOn) return
        Log.w(TAG, "set as Always-on VPN (lockdown=$isLockdownEnabled)")
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(warnChannel(this))
        val fix = PendingIntent.getActivity(
            this, 4, Intent(Settings.ACTION_VPN_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE
        )
        val text = getString(if (isLockdownEnabled) R.string.always_on_lockdown else R.string.always_on)
        nm.notify(
            WARN_ID,
            Notification.Builder(this, WARN_CHANNEL)
                .setSmallIcon(R.drawable.ic_flip)
                .setContentTitle(getString(R.string.always_on_title))
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setContentIntent(fix)
                .setAutoCancel(true)
                .build()
        )
        toast(getString(R.string.always_on_title))
    }

    /** Tells the tile, and anything else watching, that the tunnel may have changed. */
    private fun refreshTile() {
        listeners.forEach { it() }
        try {
            TileService.requestListeningState(this, ComponentName(this, FlipTileService::class.java))
        } catch (e: Exception) {
            Log.w(TAG, "tile refresh failed", e)
        }
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()

    override fun onRevoke() {
        down()
        refreshTile()
        super.onRevoke()
    }

    override fun onDestroy() {
        down()
        super.onDestroy()
    }
}
