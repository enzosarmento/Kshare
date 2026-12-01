package br.edu.fileshare.network.discovery

import br.edu.fileshare.core.logging.InMemoryFsapLogger
import br.edu.fileshare.protocol.model.DeviceIdentity
import br.edu.fileshare.protocol.model.DeviceType
import br.edu.fileshare.protocol.model.PlatformType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.net.Inet4Address
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import kotlin.system.measureTimeMillis
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JvmMulticastTransportTest {

    @Test
    fun `enumerador de interfaces executa sem falhas e retorna apenas IPs RFC 1918`() {
        val provider = JvmNetworkInterfaceProvider()
        val interfaces = provider.listLanInterfaces()
        interfaces.forEach { info ->
            assertFalse(NetworkInterfaceFilter.isExcludedInterfaceName(info.name, info.displayName))
            assertTrue(NetworkInterfaceFilter.isRfc1918Ipv4(info.ipv4Address))
        }
    }

    @Test
    fun `rejeita datagrama maior que 1024 bytes e executa loopback UDP com fechamento limpo`() = runBlocking {
        val transportA = JvmMulticastTransport(
            port = 0,
            enableLoopback = true,
            allowLoopbackFallback = true,
        )
        transportA.open()
        assertTrue(transportA.isOpen)
        val sharedPort = transportA.boundPort
        assertTrue(sharedPort > 0)

        val transportB = JvmMulticastTransport(
            port = sharedPort,
            enableLoopback = true,
            allowLoopbackFallback = true,
        )
        try {
            transportB.open()
            assertTrue(transportB.isOpen)

            assertFailsWith<IllegalArgumentException> {
                transportA.send(ByteArray(DiscoveryDefaults.MAX_DATAGRAM_BYTES + 1))
            }

            val payload = "FSAP-LOOPBACK-TEST".toByteArray(StandardCharsets.UTF_8)
            val receiverDeferred = async {
                withTimeout(5_000L) {
                    var received: UdpDatagram? = null
                    while (received == null) {
                        val candidate = transportB.receive() ?: break
                        if (candidate.bytes.contentEquals(payload)) {
                            received = candidate
                        }
                    }
                    received
                }
            }

            transportA.send(payload)
            val datagram = assertNotNull(receiverDeferred.await())
            assertTrue(datagram.sourceIp.isNotBlank())
            assertEquals(sharedPort, datagram.sourcePort)
        } finally {
            transportB.close()
            transportA.close()
        }

        assertFalse(transportA.isOpen)
        assertFalse(transportB.isOpen)
        assertNull(transportA.receive())
    }

    @Test
    fun `calcula broadcast de sub-rede, primeiro host gateway e leitura de rota default Linux filtrando 4G e VPN`() {
        val clientAddr = Inet4Address.getByName("192.168.43.150") as Inet4Address
        val hostApAddr = Inet4Address.getByName("192.168.43.1") as Inet4Address

        assertEquals(
            "192.168.43.255",
            JvmNetworkInterfaceProvider.resolveSubnetBroadcast(clientAddr, null)?.hostAddress,
        )
        assertEquals(
            "192.168.43.1",
            JvmNetworkInterfaceProvider.computeSubnetGatewayCandidate(clientAddr, 24),
        )
        assertNull(
            JvmNetworkInterfaceProvider.computeSubnetGatewayCandidate(hostApAddr, 24),
        )

        val tempRoute = Files.createTempFile("proc-net-route-", ".txt")
        try {
            // 012BA8C0 em little-endian = 192.168.43.1 ; 0100000A = 10.0.0.1
            Files.writeString(
                tempRoute,
                "Iface\tDestination\tGateway\tFlags\tRefCnt\tUse\tMetric\tMask\n" +
                    "rmnet_data0\t00000000\t0100000A\t0003\t0\t0\t0\t00000000\n" +
                    "tun0\t00000000\t0100000A\t0003\t0\t0\t0\t00000000\n" +
                    "wlan0\t00000000\t012BA8C0\t0003\t0\t0\t600\t00000000\n" +
                    "wlan0\t002BA8C0\t00000000\t0001\t0\t0\t600\t00FFFFFF\n",
            )
            val gateways = JvmNetworkInterfaceProvider.readLinuxDefaultGateways(
                procRoutePath = tempRoute.toString(),
                excludedPrefixes = listOf("rmnet"),
            )
            assertEquals(listOf("192.168.43.1"), gateways)
        } finally {
            Files.deleteIfExists(tempRoute)
        }
    }

    @Test
    fun `receive silencioso respeita cancelamento via withTimeout e DiscoveryCoordinator stop nao trava sem trafego`() =
        runBlocking {
            val silentTransport = JvmMulticastTransport(
                port = 0,
                enableLoopback = false,
                allowLoopbackFallback = false,
            )
            try {
                silentTransport.open()
                assertTrue(silentTransport.isOpen)

                val timeoutElapsedMs = measureTimeMillis {
                    assertFailsWith<TimeoutCancellationException> {
                        withTimeout(350L) {
                            silentTransport.receive()
                        }
                    }
                }
                assertTrue(
                    timeoutElapsedMs < 2_000L,
                    "withTimeout sobre receive() silencioso demorou ${timeoutElapsedMs}ms.",
                )
                assertTrue(silentTransport.isOpen)
            } finally {
                silentTransport.close()
            }
            assertFalse(silentTransport.isOpen)
            assertNull(silentTransport.receive())

            val logger = InMemoryFsapLogger()
            val coordinatorScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val coordinatorTransport = JvmMulticastTransport(
                port = 0,
                enableLoopback = false,
                allowLoopbackFallback = false,
                logger = logger,
            )
            val peerRegistry = PeerRegistry(logger = logger)
            val identity = DeviceIdentity(
                deviceId = "550e8400-e29b-41d4-a716-446655440999",
                alias = "No-Silencioso",
                deviceType = DeviceType.DESKTOP,
                platform = PlatformType.WINDOWS,
                httpPort = 53317,
            )
            val coordinator = DiscoveryCoordinator(
                transport = coordinatorTransport,
                peerRegistry = peerRegistry,
                localIdentityProvider = { identity },
                scope = coordinatorScope,
                announceIntervalMs = 5_000L,
                logger = logger,
            )

            try {
                coordinator.start()
                delay(50L)
                val stopElapsedMs = measureTimeMillis {
                    withTimeout(2_000L) {
                        coordinator.stop(reason = "REGRESSION_SILENT_STOP")
                    }
                }
                assertTrue(
                    stopElapsedMs < 2_000L,
                    "DiscoveryCoordinator.stop() em socket silencioso levou ${stopElapsedMs}ms.",
                )
                assertFalse(coordinator.isRunning)
                assertFalse(coordinatorTransport.isOpen)
            } finally {
                runCatching { withTimeout(1_000L) { coordinator.stop("TEST_CLEANUP") } }
                runCatching { coordinatorTransport.close() }
                coordinatorScope.cancel()
            }
        }
}

