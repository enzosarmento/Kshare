package br.edu.fileshare.network.discovery

import br.edu.fileshare.core.concurrency.PlatformLock
import br.edu.fileshare.core.logging.FsapLogger
import br.edu.fileshare.core.logging.LogContext
import br.edu.fileshare.core.time.Clock
import br.edu.fileshare.core.time.SystemClock
import br.edu.fileshare.protocol.FsapConstants
import br.edu.fileshare.protocol.model.DeviceIdentity
import br.edu.fileshare.protocol.statemachine.PeerConnectionState
import br.edu.fileshare.protocol.validation.FsapMessageValidator
import br.edu.fileshare.security.tls.FsapTlsCapabilities
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/**
 * Fallback de descoberta via TCP unicast (`POST /fsap/v1/identify`) para redes de Hotspot
 * movel (Android SoftAP 4G/5G / Windows Mobile Hotspot) onde multicast e broadcast UDP
 * possam ser bloqueados pelo firmware ou firewall.
 *
 * Opera em duas pontas usando apenas mensagens oficiais FSAP/1.0:
 * 1. Cliente conectado ao Hotspot sonda o IP do gateway da sub-rede na porta padrao.
 * 2. Servidor que recebe `IDENTIFY` verifica de volta o remetente sem gerar laco infinito.
 */
class HotspotFallbackCoordinator(
    private val localDeviceId: String,
    private val localAddressesProvider: () -> List<String>,
    private val gatewayCandidatesProvider: () -> List<String>,
    private val peerRegistry: PeerRegistry,
    private val probeConnector: ManualPeerConnector,
    private val clock: Clock = SystemClock,
    private val defaultHttpPort: Int = FsapConstants.DEFAULT_HTTP_PORT,
    private val autoProbeIntervalMs: Long = DEFAULT_AUTO_PROBE_INTERVAL_MS,
    private val reciprocalCooldownMs: Long = DEFAULT_RECIPROCAL_COOLDOWN_MS,
    private val allowLoopbackRemoteIdentify: Boolean = false,
    private val logger: FsapLogger? = null,
) {
    private val stateLock = PlatformLock()
    private var probingInFlight: Boolean = false
    private var lastAutoProbeAtMs: Long = Long.MIN_VALUE
    private val reciprocalAttemptsMs = LinkedHashMap<String, Long>()

    suspend fun probeGateways(force: Boolean = false) {
        val now = clock.epochMillis()
        if (!force && peerRegistry.snapshot().isNotEmpty()) {
            return
        }

        val acquired = stateLock.withLock {
            if (probingInFlight) return@withLock false
            if (!force && lastAutoProbeAtMs != Long.MIN_VALUE && (now - lastAutoProbeAtMs) < autoProbeIntervalMs) {
                return@withLock false
            }
            probingInFlight = true
            lastAutoProbeAtMs = now
            true
        }
        if (!acquired) return

        try {
            val ownIps = localAddressesProvider().toSet()
            val connectedEndpoints = peerRegistry.snapshot()
                .filter { it.connectionState == PeerConnectionState.CONNECTED }
                .mapTo(hashSetOf()) { "${it.ipAddress}:${it.port}" }

            val targets = gatewayCandidatesProvider()
                .map { it.trim() }
                .distinct()
                .filter { gw ->
                    gw.isNotBlank() &&
                        gw !in ownIps &&
                        "$gw:$defaultHttpPort" !in connectedEndpoints
                }

            if (targets.isEmpty()) return

            coroutineScope {
                targets.map { gatewayIp ->
                    async {
                        runCatching {
                            probeConnector.connectByManualIp(
                                ipAddress = gatewayIp,
                                port = defaultHttpPort,
                            )
                        }.onFailure { err ->
                            if (err is CancellationException) throw err
                        }.getOrNull()
                    }
                }.awaitAll()
            }
        } finally {
            stateLock.withLock {
                probingInFlight = false
            }
        }
    }

    fun handleIncomingIdentify(
        scope: CoroutineScope,
        callerIdentity: DeviceIdentity,
        remoteAddress: String,
        httpServerUsesTls: Boolean = false,
    ) {
        val cleanIp = normalizeRemoteIp(remoteAddress)
        if (cleanIp.isEmpty() || callerIdentity.deviceId == localDeviceId) return
        if (!FsapMessageValidator.isValidPort(callerIdentity.httpPort)) return

        val isLoopback = isLoopbackOrUnspecifiedIp(cleanIp)
        if ((httpServerUsesTls || !allowLoopbackRemoteIdentify) && isLoopback) {
            return
        }
        if (!isLoopback && cleanIp in localAddressesProvider()) {
            return
        }

        val now = clock.epochMillis()
        val existing = peerRegistry.findById(callerIdentity.deviceId)
        val shouldProbeBack = stateLock.withLock {
            if (existing != null &&
                existing.connectionState == PeerConnectionState.CONNECTED &&
                existing.ipAddress == cleanIp &&
                existing.port == callerIdentity.httpPort &&
                (now - existing.lastSeenEpochMillis) < reciprocalCooldownMs
            ) {
                return@withLock false
            }
            val lastAttempt = reciprocalAttemptsMs[callerIdentity.deviceId]
            if (lastAttempt != null && (now - lastAttempt) < reciprocalCooldownMs) {
                return@withLock false
            }
            if (reciprocalAttemptsMs.size >= MAX_TRACKED_ATTEMPTS) {
                val cutoff = now - reciprocalCooldownMs
                val iterator = reciprocalAttemptsMs.entries.iterator()
                while (iterator.hasNext()) {
                    if (iterator.next().value < cutoff) iterator.remove()
                }
            }
            reciprocalAttemptsMs[callerIdentity.deviceId] = now
            true
        }
        if (!shouldProbeBack) return

        val callerTlsSha = FsapTlsCapabilities.extractSha256Fingerprint(callerIdentity.capabilities)
        scope.launch {
            runCatching {
                val res = probeConnector.connectByManualIp(
                    ipAddress = cleanIp,
                    port = callerIdentity.httpPort,
                    useTls = callerTlsSha != null,
                    expectedTlsFingerprintSha256 = callerTlsSha,
                )
                if (res is ManualConnectResult.Connected) {
                    logger?.info(
                        component = COMPONENT,
                        message = "Par '${res.peer.alias}' registrado reciprocamente via IDENTIFY ($cleanIp:${callerIdentity.httpPort}).",
                        context = LogContext(deviceId = localDeviceId, peerId = res.peer.deviceId),
                    )
                }
            }.onFailure { err ->
                if (err is CancellationException) throw err
            }
        }
    }

    companion object {
        const val DEFAULT_PROBE_TIMEOUT_MS: Long = 1_500L
        const val DEFAULT_AUTO_PROBE_INTERVAL_MS: Long = 8_000L
        const val DEFAULT_RECIPROCAL_COOLDOWN_MS: Long = 15_000L
        private const val MAX_TRACKED_ATTEMPTS = 64
        private const val COMPONENT = "HotspotFallbackCoordinator"

        internal fun normalizeRemoteIp(raw: String): String {
            val trimmed = raw.trim().removePrefix("[").substringBefore("]")
            // Remove scope zone id IPv6 se houver (ex: fe80::1%wlan0)
            return trimmed.substringBefore('%')
        }

        internal fun isLoopbackOrUnspecifiedIp(ip: String): Boolean {
            val lower = ip.trim().lowercase()
            return lower.isEmpty() ||
                lower == "localhost" ||
                lower == "0.0.0.0" ||
                lower == "::" ||
                lower == "::1" ||
                lower == "0:0:0:0:0:0:0:1" ||
                lower.startsWith("127.")
        }
    }
}
