package br.edu.fileshare.desktop.runtime

import br.edu.fileshare.core.id.PlatformUuidGenerator
import br.edu.fileshare.core.logging.FsapLogger
import br.edu.fileshare.core.time.Clock
import br.edu.fileshare.core.time.SystemClock
import br.edu.fileshare.desktop.di.DesktopServerContainer
import br.edu.fileshare.desktop.server.detectDesktopPlatform
import br.edu.fileshare.desktop.storage.DesktopFilePicker
import br.edu.fileshare.desktop.storage.DesktopNioFileSink
import br.edu.fileshare.network.client.FsapHttpClient
import br.edu.fileshare.network.discovery.DiscoveredPeer
import br.edu.fileshare.network.discovery.DiscoveryCoordinator
import br.edu.fileshare.network.discovery.HotspotFallbackCoordinator
import br.edu.fileshare.network.discovery.ManualConnectResult
import br.edu.fileshare.network.discovery.ManualPeerConnector
import br.edu.fileshare.network.discovery.JvmMulticastTransport
import br.edu.fileshare.network.discovery.JvmNetworkInterfaceProvider
import br.edu.fileshare.network.discovery.PeerRegistry
import br.edu.fileshare.network.server.FsapHttpServer
import br.edu.fileshare.network.server.FsapHttpServerConfig
import br.edu.fileshare.network.server.InteractiveTransferApprovalCoordinator
import br.edu.fileshare.network.server.ServerTransferSessionManager
import br.edu.fileshare.network.server.TransferTokenManager
import br.edu.fileshare.network.server.routes.FsapTransferServerServices
import br.edu.fileshare.network.transfer.TransferCoordinator
import br.edu.fileshare.protocol.FsapConstants
import br.edu.fileshare.protocol.model.DeviceIdentity
import br.edu.fileshare.protocol.model.DeviceType
import br.edu.fileshare.security.tls.FsapTlsCapabilities
import br.edu.fileshare.security.tls.PlatformTlsBundle
import br.edu.fileshare.security.tls.PlatformTlsProvider
import br.edu.fileshare.storage.FileSource
import br.edu.fileshare.storage.StoredFileDescriptor
import br.edu.fileshare.ui.viewmodel.FileShareRuntimePort
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress
import java.nio.file.Files
import java.nio.file.Path

/**
 * Runtime unificado do Cliente Desktop com UI + Servidor FSAP local (`TASK-DCLI-001`).
 */
class DesktopAppRuntime(
    private val container: DesktopServerContainer = DesktopServerContainer(),
    override val initialAlias: String = defaultDesktopAlias(),
    override val initialPort: Int = FsapConstants.DEFAULT_HTTP_PORT,
    val downloadDirectory: Path = defaultDownloadsDir(),
    private val defaultDirectory: Path = defaultDownloadsDir(),
) : FileShareRuntimePort {

    val logger: FsapLogger = container.logger
    val clock: Clock = container.clock
    val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val normalizedDefaultDirectory: Path = defaultDirectory.toAbsolutePath().normalize()

    @Volatile
    var currentDownloadDirectory: Path = downloadDirectory.toAbsolutePath().normalize()
        private set

    private val _saveDirectoryLabel = MutableStateFlow(currentDownloadDirectory.toString())
    override val externalSaveDirectoryLabel: StateFlow<String> = _saveDirectoryLabel.asStateFlow()

    private val _isCustomSaveDirectory = MutableStateFlow(currentDownloadDirectory != normalizedDefaultDirectory)
    override val isCustomSaveDirectory: StateFlow<Boolean> = _isCustomSaveDirectory.asStateFlow()

    override val localDeviceId: String = PlatformUuidGenerator.nextUuidV4()
    override val saveDirectoryLabel: String
        get() = _saveDirectoryLabel.value

    val peerRegistry = PeerRegistry(
        clock = clock,
        logger = logger,
    )
    override val peers: StateFlow<List<DiscoveredPeer>> = peerRegistry.peers

    val networkInterfaceProvider = JvmNetworkInterfaceProvider()

    private val _receivedFiles = MutableStateFlow<List<StoredFileDescriptor>>(emptyList())
    override val receivedFiles: StateFlow<List<StoredFileDescriptor>> = _receivedFiles.asStateFlow()

    private val _localAddresses = MutableStateFlow(networkInterfaceProvider.listLocalIpv4Addresses())
    override val localAddresses: StateFlow<List<String>> = _localAddresses.asStateFlow()

    private val _tlsEnabled = MutableStateFlow(false)
    override val tlsEnabled: StateFlow<Boolean> = _tlsEnabled.asStateFlow()

    private val _localTlsFingerprint = MutableStateFlow<String?>(null)
    override val localTlsFingerprint: StateFlow<String?> = _localTlsFingerprint.asStateFlow()

    private var currentTlsBundle: PlatformTlsBundle? = null

    val approvalCoordinator = InteractiveTransferApprovalCoordinator()

    val fileSink = DesktopNioFileSink(
        targetDirectory = downloadDirectory,
        onCommitted = { stored ->
            _receivedFiles.update { current -> listOf(stored) + current }
        },
    )

    @Volatile
    private var activeIdentity = buildIdentity(initialAlias, initialPort)
    private val tokenManager = TransferTokenManager(clock = clock, logger = logger)
    val sessionManager: ServerTransferSessionManager = createSessionManager()

    val httpClient = FsapHttpClient(
        localIdentity = activeIdentity,
        logger = logger,
        clock = clock,
        localIdentityProvider = { activeIdentity },
    )

    var manualConnector = createManualConnector(activeIdentity)
        private set

    private var gatewayProbeConnector: ManualPeerConnector? = null
    @Volatile
    private var hotspotFallback: HotspotFallbackCoordinator? = null
    @Volatile
    private var gatewayProbeJob: Job? = null

    val transferCoordinator = TransferCoordinator(
        httpClient = httpClient,
        parentScope = scope,
        serverSessionManager = sessionManager,
        logger = logger,
        clock = clock,
        peerRegistry = peerRegistry,
    )

    private val lifecycleMutex = Mutex()
    private var httpServer: FsapHttpServer? = null
    private var discoveryCoordinator: DiscoveryCoordinator? = null

    init {
        loadExistingReceivedFiles()
    }

    override suspend fun startNode(alias: String, port: Int): Result<Int> =
        startNode(alias = alias, port = port, tlsEnabled = false)

    override suspend fun startNode(alias: String, port: Int, tlsEnabled: Boolean): Result<Int> =
        withContext(Dispatchers.IO) {
            lifecycleMutex.withLock {
                runCatching {
                    stopActiveServices(reason = "NODE_RESTART")

                    val detectedAddresses = networkInterfaceProvider.listLocalIpv4Addresses()
                    val tlsBundle = if (tlsEnabled) {
                        PlatformTlsProvider.generateSelfSignedBundle(
                            deviceId = localDeviceId,
                            alias = alias,
                            extraIpAddresses = detectedAddresses,
                        )
                    } else {
                        null
                    }
                    currentTlsBundle = tlsBundle
                    _tlsEnabled.value = tlsBundle != null
                    _localTlsFingerprint.value = tlsBundle?.certificateInfo?.sha256Fingerprint

                    activeIdentity = buildIdentity(
                        alias = alias,
                        port = port,
                        tlsSha256Fingerprint = tlsBundle?.certificateInfo?.sha256Fingerprint,
                    )
                    httpClient.updateLocalIdentity(activeIdentity)

                    val server = FsapHttpServer(
                        config = FsapHttpServerConfig(
                            identity = activeIdentity,
                            host = "0.0.0.0",
                            port = port,
                            tlsBundle = tlsBundle,
                            onPeerIdentifyReceived = { callerIdentity, remoteAddress ->
                                hotspotFallback?.handleIncomingIdentify(
                                    scope = scope,
                                    callerIdentity = callerIdentity,
                                    remoteAddress = remoteAddress,
                                    httpServerUsesTls = _tlsEnabled.value,
                                )
                            },
                        ),
                        logger = logger,
                        clock = clock,
                        transferServices = FsapTransferServerServices(
                            sessionManager = sessionManager,
                            fileSink = fileSink,
                            approvalHandler = approvalCoordinator,
                        ),
                    )
                    val boundPort = server.start()
                    activeIdentity = activeIdentity.copy(httpPort = boundPort)
                    httpClient.updateLocalIdentity(activeIdentity)
                    manualConnector.close()
                    manualConnector = createManualConnector(activeIdentity)
                    gatewayProbeConnector?.close()
                    val probeConnector = createGatewayProbeConnector(activeIdentity)
                    gatewayProbeConnector = probeConnector
                    hotspotFallback = HotspotFallbackCoordinator(
                        localDeviceId = localDeviceId,
                        localAddressesProvider = { _localAddresses.value },
                        gatewayCandidatesProvider = { networkInterfaceProvider.listGatewayCandidates() },
                        peerRegistry = peerRegistry,
                        probeConnector = probeConnector,
                        clock = clock,
                        logger = logger,
                    )
                    httpServer = server
                    _localAddresses.value = detectedAddresses

                    val coordinator = DiscoveryCoordinator(
                        transport = JvmMulticastTransport(
                            interfaceProvider = networkInterfaceProvider,
                            logger = logger,
                        ),
                        peerRegistry = peerRegistry,
                        localIdentityProvider = { activeIdentity },
                        scope = scope,
                        clock = clock,
                        onInterfacesChanged = {
                            _localAddresses.value = networkInterfaceProvider.listLocalIpv4Addresses()
                            triggerGatewayProbeAsync(force = true)
                        },
                        onPeriodicTick = {
                            _localAddresses.value = networkInterfaceProvider.listLocalIpv4Addresses()
                            hotspotFallback?.probeGateways(force = false)
                        },
                        onManualRefresh = {
                            _localAddresses.value = networkInterfaceProvider.listLocalIpv4Addresses()
                            hotspotFallback?.probeGateways(force = true)
                        },
                        logger = logger,
                    )
                    coordinator.startBestEffort()
                    discoveryCoordinator = coordinator
                    triggerGatewayProbeAsync(force = true)
                    boundPort
                }
            }
        }

    override suspend fun stopNode() {
        withContext(Dispatchers.IO) {
            lifecycleMutex.withLock {
                stopActiveServices(reason = "USER_STOPPED")
            }
        }
    }

    override suspend fun pickFilesToSend(): List<FileSource> = DesktopFilePicker.pickMultipleFiles()

    override suspend fun pickSaveDirectory(): String? {
        val picked = DesktopFilePicker.pickDestinationDirectory(
            initialDirectory = currentDownloadDirectory,
        ) ?: return null
        return withContext(Dispatchers.IO) {
            updateSaveDirectory(picked)
        }
    }

    override suspend fun resetSaveDirectory(): String = withContext(Dispatchers.IO) {
        updateSaveDirectory(normalizedDefaultDirectory)
    }

    fun updateSaveDirectory(newDirectory: Path): String {
        val resolved = fileSink.setTargetDirectory(newDirectory)
        currentDownloadDirectory = resolved
        val label = resolved.toString()
        _saveDirectoryLabel.value = label
        _isCustomSaveDirectory.value = resolved != normalizedDefaultDirectory
        loadExistingReceivedFiles(resolved)
        return label
    }

    override suspend fun sendFiles(peer: DiscoveredPeer, sources: List<FileSource>): Result<String> {
        val transferId = PlatformUuidGenerator.nextUuidV4()
        transferCoordinator.launchSendFiles(
            peer = peer,
            sources = sources,
            transferId = transferId,
        )
        return Result.success(transferId)
    }

    override suspend fun refreshDiscovery(): Result<Unit> = withContext(Dispatchers.IO) {
        _localAddresses.value = networkInterfaceProvider.listLocalIpv4Addresses()
        val coordinator = discoveryCoordinator
        if (coordinator != null) {
            coordinator.refresh()
        } else {
            runCatching {
                hotspotFallback?.probeGateways(force = true)
                Unit
            }
        }
    }

    suspend fun connectByManualIp(
        ipAddress: String,
        port: Int,
        useTls: Boolean = false,
        expectedTlsFingerprintSha256: String? = null,
    ): ManualConnectResult = manualConnector.connectByManualIp(
        ipAddress = ipAddress,
        port = port,
        useTls = useTls,
        expectedTlsFingerprintSha256 = expectedTlsFingerprintSha256,
    )

    fun lookupPeerTlsFingerprint(deviceId: String): String? =
        peerRegistry.peers.value
            .firstOrNull { it.identity.deviceId == deviceId }
            ?.identity
            ?.capabilities
            ?.let(FsapTlsCapabilities::extractSha256Fingerprint)

    private val isClosed = java.util.concurrent.atomic.AtomicBoolean(false)

    fun close() {
        if (!isClosed.compareAndSet(false, true)) return
        runBlocking {
            withTimeoutOrNull(FsapConstants.T_SHUTDOWN_GRACE_MS) {
                stopActiveServices(reason = "USER_SHUTDOWN")
                runCatching { transferCoordinator.close() }
                runCatching { sessionManager.close() }
            }
        }
        manualConnector.close()
        gatewayProbeConnector?.close()
        gatewayProbeConnector = null
        hotspotFallback = null
        httpClient.close()
        scope.cancel("Aplicacao Desktop encerrada.")
    }

    private fun triggerGatewayProbeAsync(force: Boolean) {
        val currentHotspot = hotspotFallback ?: return
        if (!force && gatewayProbeJob?.isActive == true) return
        if (force) {
            gatewayProbeJob?.cancel()
        }
        gatewayProbeJob = scope.launch(Dispatchers.IO) {
            currentHotspot.probeGateways(force = force)
        }
    }

    private suspend fun stopActiveServices(reason: String) {
        discoveryCoordinator?.let { coordinator ->
            runCatching { coordinator.stop(reason = reason) }
        }
        discoveryCoordinator = null
        gatewayProbeJob?.cancel()
        gatewayProbeJob = null
        hotspotFallback = null
        gatewayProbeConnector?.close()
        gatewayProbeConnector = null
        httpServer?.let { srv ->
            runCatching {
                srv.stop(
                    gracePeriodMillis = FsapConstants.T_SHUTDOWN_GRACE_MS,
                    timeoutMillis = FsapConstants.T_SHUTDOWN_GRACE_MS,
                )
            }
        }
        httpServer = null
        if (reason != "NODE_RESTART") {
            currentTlsBundle = null
            _localTlsFingerprint.value = null
        }
    }

    private fun buildIdentity(
        alias: String,
        port: Int,
        tlsSha256Fingerprint: String? = null,
    ): DeviceIdentity = DeviceIdentity(
        deviceId = localDeviceId,
        alias = alias.take(FsapConstants.MAX_ALIAS_LENGTH).ifBlank { defaultDesktopAlias() },
        deviceType = DeviceType.DESKTOP,
        platform = detectDesktopPlatform(),
        protocolVersion = FsapConstants.PROTOCOL_VERSION,
        httpPort = port,
        capabilities = FsapTlsCapabilities.withTlsCapabilities(emptyList(), tlsSha256Fingerprint),
    )

    private fun createSessionManager(): ServerTransferSessionManager = ServerTransferSessionManager(
        tokenManager = tokenManager,
        fileSink = fileSink,
        scope = scope,
        logger = logger,
        clock = clock,
    )

    private fun createManualConnector(identity: DeviceIdentity): ManualPeerConnector = ManualPeerConnector(
        localIdentity = identity,
        peerRegistry = peerRegistry,
        logger = logger,
        clock = clock,
    )

    private fun createGatewayProbeConnector(identity: DeviceIdentity): ManualPeerConnector = ManualPeerConnector(
        localIdentity = identity,
        peerRegistry = peerRegistry,
        logger = logger,
        clock = clock,
        connectTimeoutMs = HotspotFallbackCoordinator.DEFAULT_PROBE_TIMEOUT_MS,
    )

    private fun loadExistingReceivedFiles(directory: Path = currentDownloadDirectory) {
        runCatching {
            val dir = directory.toAbsolutePath().normalize()
            if (!Files.isDirectory(dir)) {
                _receivedFiles.value = emptyList()
                return
            }
            val existing = Files.list(dir).use { stream ->
                stream.filter { Files.isRegularFile(it) }
                    .map { path ->
                        StoredFileDescriptor(
                            finalName = path.fileName.toString(),
                            locationUri = path.toUri().toString(),
                            sizeBytes = Files.size(path),
                            sha256 = "local",
                        )
                    }
                    .toList()
            }
            _receivedFiles.value = existing
        }
    }

    companion object {
        fun defaultDesktopAlias(): String {
            val host = runCatching { InetAddress.getLocalHost().hostName }.getOrNull()
                ?.takeIf { it.isNotBlank() && it != "localhost" }
            return (host ?: System.getProperty("user.name") ?: "FileShare-Desktop")
                .take(FsapConstants.MAX_ALIAS_LENGTH)
        }

        fun defaultDownloadsDir(): Path {
            val home = Path.of(System.getProperty("user.home", "."))
            return home.resolve("Downloads").resolve("Kshare").toAbsolutePath().normalize()
        }

        fun enumerateLocalIpv4Addresses(): List<String> =
            JvmNetworkInterfaceProvider().listLocalIpv4Addresses()
    }
}
