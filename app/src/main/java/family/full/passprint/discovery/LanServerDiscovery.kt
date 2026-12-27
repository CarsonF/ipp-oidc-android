package family.full.passprint.discovery

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import family.full.passprint.auth.OAuthDiscovery
import java.nio.charset.StandardCharsets
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Browses `_ipp-oidc._tcp.` via Android NsdManager and emits servers with public HTTPS URLs. */
class LanServerBrowser(context: Context) {
    private val nsdManager: NsdManager? = context.getSystemService(NsdManager::class.java)
    // Main executor never terminates, so async NsdManager unregister callbacks cannot be rejected.
    private val callbackExecutor: Executor = ContextCompat.getMainExecutor(context)
    private val state = LanDiscoveryState()
    val servers: StateFlow<List<DiscoveredPrintServer>> = state.servers

    private val lock = Any()
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private val activeInfoCallbacks = ConcurrentHashMap<String, NsdManager.ServiceInfoCallback>()
    private val legacyResolveQueue = ArrayDeque<Pair<Long, NsdServiceInfo>>()
    private var legacyResolveInFlight = false

    fun start() {
        val manager = nsdManager ?: return
        synchronized(lock) {
            if (discoveryListener != null) return
            val generation = state.beginSession()
            val listener = createDiscoveryListener(manager, generation)
            discoveryListener = listener
            runCatching {
                manager.discoverServices(
                    LanServerParser.SERVICE_TYPE,
                    NsdManager.PROTOCOL_DNS_SD,
                    listener,
                )
            }.onFailure { exc ->
                Log.w(TAG, "Failed to start NSD discovery", exc)
                discoveryListener = null
                state.endSession()
            }
        }
    }

    fun stop() {
        val manager = nsdManager ?: return
        synchronized(lock) {
            val listener = discoveryListener
            discoveryListener = null
            state.endSession()
            if (listener != null) {
                runCatching { manager.stopServiceDiscovery(listener) }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                unregisterAllServiceCallbacks(manager)
            }
            legacyResolveQueue.clear()
            legacyResolveInFlight = false
        }
    }

    //#region NSD callbacks
    private fun createDiscoveryListener(
        manager: NsdManager,
        generation: Long,
    ): NsdManager.DiscoveryListener = object : NsdManager.DiscoveryListener {
        override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
            Log.w(TAG, "NSD startDiscoveryFailed: code=$errorCode")
            if (state.isCurrentSession(generation)) {
                stop()
            }
        }

        override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
            Log.w(TAG, "NSD stopDiscoveryFailed: code=$errorCode")
        }

        override fun onDiscoveryStarted(serviceType: String) = Unit

        override fun onDiscoveryStopped(serviceType: String) = Unit

        override fun onServiceFound(serviceInfo: NsdServiceInfo) {
            if (!state.isCurrentSession(generation)) return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                registerInfoCallbackApi34(manager, generation, serviceInfo)
            } else {
                enqueueLegacyResolve(manager, generation, serviceInfo)
            }
        }

        override fun onServiceLost(serviceInfo: NsdServiceInfo) {
            if (!state.isCurrentSession(generation)) return
            val serviceName = serviceInfo.serviceName ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                unregisterServiceCallbackApi34(manager, serviceName)
            }
            state.onLost(generation, serviceName)
        }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun registerInfoCallbackApi34(
        manager: NsdManager,
        generation: Long,
        serviceInfo: NsdServiceInfo,
    ) {
        val serviceName = serviceInfo.serviceName ?: return
        unregisterServiceCallbackApi34(manager, serviceName)

        lateinit var callback: NsdManager.ServiceInfoCallback
        callback = object : NsdManager.ServiceInfoCallback {
            override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                Log.w(TAG, "NSD ServiceInfoCallback failed for $serviceName: code=$errorCode")
                activeInfoCallbacks.remove(serviceName, callback)
            }

            override fun onServiceUpdated(resolved: NsdServiceInfo) {
                val resolvedName = resolved.serviceName ?: return
                state.onResolved(generation, resolvedName, resolved.attributes)
            }

            override fun onServiceLost() {
                state.onLost(generation, serviceName)
            }

            override fun onServiceInfoCallbackUnregistered() {
                activeInfoCallbacks.remove(serviceName, callback)
            }
        }

        activeInfoCallbacks[serviceName] = callback
        runCatching {
            manager.registerServiceInfoCallback(serviceInfo, callbackExecutor, callback)
        }.onFailure { exc ->
            Log.w(TAG, "Failed to register NSD callback for $serviceName", exc)
            activeInfoCallbacks.remove(serviceName, callback)
        }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun unregisterServiceCallbackApi34(manager: NsdManager, serviceName: String) {
        val existing = activeInfoCallbacks.remove(serviceName) ?: return
        runCatching { manager.unregisterServiceInfoCallback(existing) }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun unregisterAllServiceCallbacks(manager: NsdManager) {
        val callbacks = activeInfoCallbacks.values.toList()
        activeInfoCallbacks.clear()
        for (callback in callbacks) {
            runCatching { manager.unregisterServiceInfoCallback(callback) }
        }
    }

    private fun enqueueLegacyResolve(
        manager: NsdManager,
        generation: Long,
        serviceInfo: NsdServiceInfo,
    ) {
        val next: Pair<Long, NsdServiceInfo>?
        synchronized(lock) {
            if (!state.isCurrentSession(generation)) return
            legacyResolveQueue.addLast(generation to serviceInfo)
            if (legacyResolveInFlight) return
            legacyResolveInFlight = true
            next = legacyResolveQueue.removeFirst()
        }
        if (next != null) {
            resolveLegacyService(manager, next.first, next.second)
        }
    }

    @Suppress("DEPRECATION")
    private fun resolveLegacyService(
        manager: NsdManager,
        generation: Long,
        serviceInfo: NsdServiceInfo,
    ) {
        runCatching {
            manager.resolveService(
                serviceInfo,
                object : NsdManager.ResolveListener {
                    override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                        Log.w(TAG, "Legacy NSD resolve failed for ${info.serviceName}: $errorCode")
                        pumpNextLegacyResolve(manager)
                    }

                    override fun onServiceResolved(resolved: NsdServiceInfo) {
                        val resolvedName = resolved.serviceName
                        if (resolvedName != null) {
                            state.onResolved(generation, resolvedName, resolved.attributes)
                        }
                        pumpNextLegacyResolve(manager)
                    }
                },
            )
        }.onFailure { exc ->
            Log.w(TAG, "Legacy NSD resolve threw for ${serviceInfo.serviceName}", exc)
            pumpNextLegacyResolve(manager)
        }
    }

    private fun pumpNextLegacyResolve(manager: NsdManager) {
        val next: Pair<Long, NsdServiceInfo>?
        synchronized(lock) {
            while (legacyResolveQueue.isNotEmpty() &&
                !state.isCurrentSession(legacyResolveQueue.first().first)
            ) {
                legacyResolveQueue.removeFirst()
            }
            if (legacyResolveQueue.isEmpty()) {
                legacyResolveInFlight = false
                return
            }
            next = legacyResolveQueue.removeFirst()
        }
        if (next != null) {
            resolveLegacyService(manager, next.first, next.second)
        }
    }

    companion object {
        private const val TAG = "LanServerBrowser"
    }
    //#endregion
}

/** Generation-guarded discovery state that safely ignores late callbacks after stop/restart. */
class LanDiscoveryState {
    private val lock = Any()
    private var activeGeneration: Long = 0L
    private var isActive: Boolean = false
    private val _servers = MutableStateFlow<List<DiscoveredPrintServer>>(emptyList())
    val servers: StateFlow<List<DiscoveredPrintServer>> = _servers.asStateFlow()

    fun beginSession(): Long = synchronized(lock) {
        activeGeneration += 1L
        isActive = true
        _servers.value = emptyList()
        activeGeneration
    }

    fun endSession() = synchronized(lock) {
        activeGeneration += 1L
        isActive = false
        _servers.value = emptyList()
    }

    fun isCurrentSession(generation: Long): Boolean = synchronized(lock) {
        isActive && generation == activeGeneration
    }

    fun onResolved(
        generation: Long,
        serviceName: String,
        attributes: Map<String, ByteArray?>,
    ) {
        val server = LanServerParser.parseDiscoveredServer(serviceName, attributes) ?: return
        synchronized(lock) {
            if (!isActive || generation != activeGeneration) return
            _servers.update { current -> LanServerParser.mergeDiscovered(current, server) }
        }
    }

    fun onLost(generation: Long, serviceName: String) {
        synchronized(lock) {
            if (!isActive || generation != activeGeneration) return
            _servers.update { current ->
                LanServerParser.removeByServiceName(current, serviceName)
            }
        }
    }
}

/** Pure DNS-SD TXT parsing, HTTPS validation, and deduplication for `_ipp-oidc._tcp.` records. */
object LanServerParser {
    const val SERVICE_TYPE: String = "_ipp-oidc._tcp."
    private const val TXT_KEY_URL: String = "url"

    fun parseDiscoveredServer(
        serviceName: String,
        attributes: Map<String, ByteArray?>,
    ): DiscoveredPrintServer? {
        val rawBytes = attributes.entries
            .firstOrNull { (key, _) -> key.equals(TXT_KEY_URL, ignoreCase = true) }
            ?.value
            ?: return null
        val rawUrl = String(rawBytes, StandardCharsets.UTF_8).trim()
        if (rawUrl.isEmpty()) return null

        // Enforce explicit https:// so TXT entries cannot fall back to insecure or implicit schemes.
        if (!rawUrl.startsWith("https://", ignoreCase = true)) return null
        val normalizedUrl = runCatching {
            OAuthDiscovery.normalizeServerUrl(rawUrl, allowInsecureHttp = false)
        }.getOrNull() ?: return null

        val host = normalizedUrl.toHttpUrlOrNull()?.host?.lowercase() ?: return null
        // Never select mDNS .local addresses; printing must keep working off Wi-Fi.
        if (host == "local" || host.endsWith(".local")) return null

        val cleanServiceName = serviceName.trim()
        val displayName = cleanServiceName.ifEmpty { host }
        return DiscoveredPrintServer(
            name = displayName,
            url = normalizedUrl,
            serviceName = cleanServiceName,
        )
    }

    fun mergeDiscovered(
        existing: List<DiscoveredPrintServer>,
        incoming: DiscoveredPrintServer,
    ): List<DiscoveredPrintServer> {
        val byUrl = LinkedHashMap<String, DiscoveredPrintServer>()
        for (item in existing) {
            byUrl[item.url.lowercase()] = item
        }
        byUrl[incoming.url.lowercase()] = incoming
        return byUrl.values.sortedWith(
            compareBy<DiscoveredPrintServer> { it.name.lowercase() }.thenBy { it.url.lowercase() },
        )
    }

    fun removeByServiceName(
        existing: List<DiscoveredPrintServer>,
        serviceName: String,
    ): List<DiscoveredPrintServer> {
        val target = serviceName.trim()
        return existing.filterNot { it.serviceName == target }
    }
}

data class DiscoveredPrintServer(
    val name: String,
    val url: String,
    val serviceName: String = name,
)
