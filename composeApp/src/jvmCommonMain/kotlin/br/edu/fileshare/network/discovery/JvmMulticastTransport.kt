package br.edu.fileshare.network.discovery

import br.edu.fileshare.core.logging.FsapLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.StandardSocketOptions

/**
 * Implementacao JVM/Android de [MulticastTransport] sobre `MulticastSocket` com TTL=1,
 * `SO_REUSEADDR=true`, `SO_BROADCAST=true`, `joinGroup` explicito nas interfaces LAN/Hotspot,
 * envio complementar via broadcast direcionado de sub-rede (para SoftAP Android/Windows que filtram multicast)
 * e atualizacao dinamica de interfaces (`refreshInterfaces`).
 */
class JvmMulticastTransport(
    private val groupIp: String = DiscoveryDefaults.MULTICAST_GROUP,
    private val port: Int = DiscoveryDefaults.UDP_PORT,
    private val ttl: Int = DiscoveryDefaults.MULTICAST_TTL,
    private val maxDatagramBytes: Int = DiscoveryDefaults.MAX_DATAGRAM_BYTES,
    private val interfaceProvider: JvmNetworkInterfaceProvider = JvmNetworkInterfaceProvider(),
    private val enableLoopback: Boolean = true,
    private val allowLoopbackFallback: Boolean = false,
    private val logger: FsapLogger? = null,
) : MulticastTransport {

    private val lifecycleMutex = Mutex()
    private val sendMutex = Mutex()

    @Volatile
    private var socket: MulticastSocket? = null

    @Volatile
    private var groupAddress: InetAddress? = null

    @Volatile
    private var joinedInterfaces: List<NetworkInterface> = emptyList()

    @Volatile
    private var broadcastTargets: List<Inet4Address> = emptyList()

    @Volatile
    private var interfaceSnapshotKey: List<String> = emptyList()

    @Volatile
    private var openFlag: Boolean = false

    @Volatile
    private var activePort: Int = port

    override val isOpen: Boolean
        get() = openFlag

    override val boundPort: Int
        get() = activePort

    override suspend fun open(): Unit {
        lifecycleMutex.withLock {
            if (openFlag) return@withLock

            withContext(Dispatchers.IO) {
                val multicastSocket = MulticastSocket(null)
                try {
                    multicastSocket.reuseAddress = true
                    multicastSocket.broadcast = true
                    multicastSocket.soTimeout = RECEIVE_POLL_TIMEOUT_MS
                    multicastSocket.bind(InetSocketAddress(port))
                    multicastSocket.timeToLive = ttl
                    runCatching {
                        multicastSocket.setOption(StandardSocketOptions.IP_MULTICAST_LOOP, enableLoopback)
                    }

                    val resolvedGroup = InetAddress.getByName(groupIp)
                    val resolvedPort = multicastSocket.localPort
                    syncInterfacesLocked(
                        multicastSocket = multicastSocket,
                        resolvedGroup = resolvedGroup,
                        resolvedPort = resolvedPort,
                        initialOpen = true,
                    )

                    socket = multicastSocket
                    groupAddress = resolvedGroup
                    activePort = resolvedPort
                    openFlag = true

                    logger?.info(
                        component = "JvmMulticastTransport",
                        message = "Socket UDP aberto em $groupIp:$resolvedPort " +
                            "(multicast=${joinedInterfaces.map { it.name }}, " +
                            "broadcast=${broadcastTargets.mapNotNull { it.hostAddress }}).",
                    )
                } catch (ex: Throwable) {
                    runCatching { multicastSocket.close() }
                    socket = null
                    groupAddress = null
                    joinedInterfaces = emptyList()
                    broadcastTargets = emptyList()
                    interfaceSnapshotKey = emptyList()
                    openFlag = false
                    throw ex
                }
            }
        }
    }

    override suspend fun refreshInterfaces(): Boolean = lifecycleMutex.withLock {
        val currentSocket = socket ?: return@withLock false
        val currentGroup = groupAddress ?: return@withLock false
        if (!openFlag || currentSocket.isClosed) return@withLock false

        withContext(Dispatchers.IO) {
            syncInterfacesLocked(
                multicastSocket = currentSocket,
                resolvedGroup = currentGroup,
                resolvedPort = activePort,
                initialOpen = false,
            )
        }
    }

    private fun syncInterfacesLocked(
        multicastSocket: MulticastSocket,
        resolvedGroup: InetAddress,
        resolvedPort: Int,
        initialOpen: Boolean,
    ): Boolean {
        val discoverableNics = interfaceProvider.selectDiscoverableInterfaces()
        val newSnapshotKey = discoverableNics.map { nic ->
            "${nic.info.name}|${nic.info.ipv4Address}|${nic.info.broadcastAddress}|${nic.supportsMulticast}"
        }
        if (!initialOpen && newSnapshotKey == interfaceSnapshotKey) {
            return false
        }

        val groupSocketAddr = InetSocketAddress(resolvedGroup, resolvedPort)
        val joinableNics = discoverableNics.filter { it.supportsMulticast }
        val desiredByName = joinableNics.associateBy { it.networkInterface.name }
        val currentByName = joinedInterfaces.associateBy { it.name }

        // Sai das interfaces que desapareceram antes de ingressar nas novas
        for ((oldName, oldIf) in currentByName) {
            if (oldName !in desiredByName) {
                runCatching { multicastSocket.leaveGroup(groupSocketAddr, oldIf) }
            }
        }

        val updatedJoined = mutableListOf<NetworkInterface>()
        for (item in joinableNics) {
            val ifName = item.networkInterface.name
            val existing = currentByName[ifName]
            if (existing != null) {
                updatedJoined += existing
                continue
            }
            runCatching {
                multicastSocket.joinGroup(groupSocketAddr, item.networkInterface)
                updatedJoined += item.networkInterface
            }.onFailure { err ->
                logger?.warn(
                    component = "JvmMulticastTransport",
                    message = "Falha ao ingressar multicast na interface ${item.info.name} (${item.info.ipv4Address}): ${err.message}",
                )
            }
        }

        val updatedBroadcasts = discoverableNics
            .mapNotNull { it.broadcastAddress }
            .distinctBy { it.hostAddress }

        if (initialOpen && updatedJoined.isEmpty() && allowLoopbackFallback) {
            val loopbackNic = runCatching {
                NetworkInterface.getByInetAddress(InetAddress.getLoopbackAddress())
            }.getOrNull()
            val joinedSpecific = loopbackNic != null && runCatching {
                multicastSocket.joinGroup(groupSocketAddr, loopbackNic)
                updatedJoined += loopbackNic
            }.isSuccess
            if (!joinedSpecific) {
                @Suppress("DEPRECATION")
                runCatching { multicastSocket.joinGroup(resolvedGroup) }
            }
        }

        joinedInterfaces = updatedJoined
        broadcastTargets = updatedBroadcasts
        interfaceSnapshotKey = newSnapshotKey

        if (!initialOpen) {
            logger?.info(
                component = "JvmMulticastTransport",
                message = "Interfaces UDP atualizadas (multicast=${updatedJoined.map { it.name }}, " +
                    "broadcast=${updatedBroadcasts.mapNotNull { it.hostAddress }}).",
            )
        }
        return true
    }

    override suspend fun send(bytes: ByteArray) {
        require(bytes.size <= maxDatagramBytes) {
            "Datagrama FSAP excede limite maximo de $maxDatagramBytes bytes (tamanho=${bytes.size})."
        }
        val activeSocket = socket ?: throw IllegalStateException("Transporte multicast nao esta aberto.")
        val targetGroup = groupAddress ?: throw IllegalStateException("Endereco multicast nao resolvido.")
        if (!openFlag) throw IllegalStateException("Transporte multicast encerrado.")

        sendMutex.withLock {
            withContext(Dispatchers.IO) {
                val targetsJoined = joinedInterfaces
                val targetsBroadcast = broadcastTargets
                if (targetsJoined.isEmpty() && targetsBroadcast.isEmpty()) {
                    if (allowLoopbackFallback) {
                        val packet = DatagramPacket(bytes, bytes.size, targetGroup, activePort)
                        activeSocket.send(packet)
                    }
                    return@withContext
                }

                var lastError: Throwable? = null
                var sentCount = 0

                if (targetsJoined.isNotEmpty()) {
                    val multicastPacket = DatagramPacket(bytes, bytes.size, targetGroup, activePort)
                    for (netIf in targetsJoined) {
                        try {
                            activeSocket.networkInterface = netIf
                            activeSocket.send(multicastPacket)
                            sentCount++
                        } catch (ex: Throwable) {
                            lastError = ex
                            logger?.warn(
                                component = "JvmMulticastTransport",
                                message = "Falha ao enviar datagrama multicast pela interface ${netIf.name}: ${ex.message}",
                            )
                        }
                    }
                } else if (allowLoopbackFallback) {
                    try {
                        val loopbackPacket = DatagramPacket(bytes, bytes.size, targetGroup, activePort)
                        activeSocket.send(loopbackPacket)
                        sentCount++
                    } catch (ex: Throwable) {
                        lastError = ex
                        logger?.warn(
                            component = "JvmMulticastTransport",
                            message = "Falha ao enviar datagrama multicast loopback: ${ex.message}",
                        )
                    }
                }

                // Envio complementar em broadcast de sub-rede para SoftAP/Hotspot Android ou Windows
                // onde quadros multicast 239.255.x.x podem ser filtrados pelo driver.
                for (bcastAddr in targetsBroadcast) {
                    try {
                        val broadcastPacket = DatagramPacket(bytes, bytes.size, bcastAddr, activePort)
                        activeSocket.send(broadcastPacket)
                        sentCount++
                    } catch (ex: Throwable) {
                        lastError = ex
                        logger?.warn(
                            component = "JvmMulticastTransport",
                            message = "Falha ao enviar datagrama broadcast para ${bcastAddr.hostAddress}: ${ex.message}",
                        )
                    }
                }

                if (sentCount == 0 && lastError != null) {
                    throw lastError
                }
            }
        }
    }

    override suspend fun receive(): UdpDatagram? {
        val activeSocket = socket ?: return null
        if (!openFlag) return null

        return withContext(Dispatchers.IO) {
            val buffer = ByteArray(maxDatagramBytes)
            val packet = DatagramPacket(buffer, buffer.size)
            while (isActive && openFlag && !activeSocket.isClosed) {
                try {
                    activeSocket.receive(packet)
                    if (!openFlag) return@withContext null
                    return@withContext UdpDatagram(
                        bytes = buffer.copyOf(packet.length),
                        sourceIp = packet.address?.hostAddress ?: "",
                        sourcePort = packet.port,
                    )
                } catch (_: SocketTimeoutException) {
                    if (!openFlag || activeSocket.isClosed) {
                        return@withContext null
                    }
                    currentCoroutineContext().ensureActive()
                    continue
                } catch (ex: SocketException) {
                    if (!openFlag || activeSocket.isClosed) {
                        return@withContext null
                    } else {
                        throw ex
                    }
                }
            }
            if (!openFlag || activeSocket.isClosed) {
                null
            } else {
                currentCoroutineContext().ensureActive()
                null
            }
        }
    }

    override fun close() {
        openFlag = false
        val currentSocket = socket

        socket = null
        groupAddress = null
        joinedInterfaces = emptyList()
        broadcastTargets = emptyList()
        interfaceSnapshotKey = emptyList()

        // Fecha o socket imediatamente para desbloquear qualquer receive() ativo sem
        // bloquear em leaveGroup() sobre Winsock/DatagramSocketAdaptor no Windows.
        if (currentSocket != null && !currentSocket.isClosed) {
            runCatching { currentSocket.close() }
        }
    }

    private companion object {
        const val RECEIVE_POLL_TIMEOUT_MS = 250
    }
}
