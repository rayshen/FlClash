package com.follow.clash.service

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.ProxyInfo
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import androidx.core.content.getSystemService
import com.follow.clash.common.AccessControlMode
import com.follow.clash.common.GlobalState
import com.follow.clash.common.RunId
import com.follow.clash.common.R as CommonR
import com.follow.clash.core.Core
import com.follow.clash.core.TunOptions
import com.follow.clash.service.models.VpnOptions
import com.follow.clash.service.models.configureTun
import com.follow.clash.service.models.tunMtu
import com.follow.clash.service.modules.ServiceModules
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import android.net.VpnService as SystemVpnService

class VpnService : SystemVpnService(), ManagedService, RunResources {
    private val modules = ServiceModules(this)
    private val runs = ManagedRuns(this)
    private val binder = LocalBinder()
    private val starts = VpnStartRequests { notifyVpnStartRequested() }

    @Suppress("DEPRECATION")
    override fun onCreate() {
        super.onCreate()
        // A sticky restart can recreate the service without delivering a null start command.
        val self = ComponentName(this, VpnService::class.java)
        val record = runCatching {
            getSystemService<ActivityManager>()?.getRunningServices(Int.MAX_VALUE)
                ?.firstOrNull { it.service == self }
        }.onFailure { GlobalState.log("Unable to check VPN service state: $it") }.getOrNull()
        starts.restore(started = record?.started == true, foreground = record?.foreground == true)
    }

    override fun onDestroy() {
        try {
            runs.end()
        } finally {
            super.onDestroy()
        }
    }

    private val connectivity by lazy {
        getSystemService<ConnectivityManager>()
    }
    private val uidPackageNameMap = ConcurrentHashMap<Int, String>()

    private fun resolveUid(
        protocol: Int,
        source: InetSocketAddress,
        target: InetSocketAddress,
    ): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return -1
        }
        return connectivity?.getConnectionOwnerUid(protocol, source, target) ?: -1
    }

    private fun resolvePackage(uid: Int): String {
        val cached = uidPackageNameMap[uid]
        if (cached != null) return cached
        val packageName = packageManager
            .getPackagesForUid(uid)
            ?.firstOrNull()
            ?.takeIf { it.isNotEmpty() }
            .orEmpty()
        return uidPackageNameMap.putIfAbsent(uid, packageName) ?: packageName
    }

    override fun onLowMemory() {
        lowCoreMemory()
        super.onLowMemory()
    }

    override fun onTrimMemory(level: Int) {
        trimCoreMemory(level)
        super.onTrimMemory(level)
    }

    inner class LocalBinder : Binder() {
        val service: VpnService
            get() = this@VpnService
    }

    override fun onBind(intent: Intent): IBinder? =
        if (intent.action == SystemVpnService.SERVICE_INTERFACE) {
            super.onBind(intent)
        } else {
            binder
        }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        starts.command(sticky = intent == null, action = intent?.action)
        return super.onStartCommand(intent, flags, startId)
    }

    override fun onRevoke() {
        val revoked = try {
            runs.end()
        } finally {
            stopSelf()
        }
        revoked?.let(::notifyVpnRevoked)
    }

    override fun openTunnel(options: VpnOptions): Tunnel {
        val builder = Builder()
        val tun = options.configureTun(
            addAddress = { ip, prefix -> builder.addAddress(ip, prefix) },
            addRoute = { ip, prefix -> builder.addRoute(ip, prefix) },
            addDns = { builder.addDnsServer(it) },
            onIpv6Failure = { GlobalState.log("IPv6 VPN address rejected, disabling IPv6: $it") },
        )
        val fd = with(builder) {
            setMtu(options.tunMtu)
            configureAccessControl(options)
            setSession(getString(CommonR.string.app_name))
            setBlocking(false)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                setMetered(false)
            }
            if (options.allowBypass) {
                allowBypass()
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && options.systemProxy) {
                GlobalState.log("Enable VPN HTTP proxy")
                setHttpProxy(
                    ProxyInfo.buildDirectProxy(
                        LOCAL_HOST,
                        options.port,
                        options.bypassDomain,
                    ),
                )
            }
            establish()?.detachFd()
                ?: error("VPN establishment was rejected by the system")
        }
        return object : Tunnel {
            override fun attach() {
                Core.startTun(
                    fd = fd,
                    protect = this@VpnService::protect,
                    resolveUid = this@VpnService::resolveUid,
                    resolvePackage = this@VpnService::resolvePackage,
                    options = TunOptions(
                        mtu = options.tunMtu,
                        address = tun.address,
                        dns = tun.dns,
                        congestionController = options.congestionController,
                    ),
                )
                retainService()
            }

            override fun discard() = ParcelFileDescriptor.adoptFd(fd).close()

            override fun detach() {
                Core.stopTun()
            }
        }
    }

    private fun retainService() {
        runCatching {
            startService(Intent(this, VpnService::class.java).setAction(RETAIN_VPN))
        }.onFailure { GlobalState.log("Unable to retain VPN service: $it") }
    }

    private fun Builder.configureAccessControl(options: VpnOptions) {
        val accessControl = options.accessControlProps
        if (!accessControl.enable) return
        when (accessControl.mode) {
            AccessControlMode.ACCEPT_SELECTED -> {
                (accessControl.acceptList + packageName).forEach { name ->
                    addApplication(name, ::addAllowedApplication)
                }
            }

            AccessControlMode.REJECT_SELECTED -> {
                (accessControl.rejectList - packageName).forEach { name ->
                    addApplication(name, ::addDisallowedApplication)
                }
            }
        }
    }

    // A selected package that was uninstalled since must not veto the whole tunnel.
    private fun addApplication(name: String, add: (String) -> Builder) {
        try {
            add(name)
        } catch (_: PackageManager.NameNotFoundException) {
            GlobalState.log("Access control skipped an uninstalled package: $name")
        }
    }

    override fun start(run: RunId, options: VpnOptions, admitted: () -> Boolean) =
        runs.start(run, options, admitted)

    override fun holds(run: RunId): Boolean = runs.holds(run)

    override fun stop() {
        try {
            runs.end()
        } finally {
            stopSelf()
        }
    }

    override fun startModules() = modules.start()

    override fun stopModules() = modules.stop()

    companion object {
        private const val LOCAL_HOST = "127.0.0.1"
    }
}
