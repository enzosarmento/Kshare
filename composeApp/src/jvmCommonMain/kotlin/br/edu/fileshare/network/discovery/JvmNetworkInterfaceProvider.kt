package br.edu.fileshare.network.discovery

import java.io.File
import java.net.Inet4Address
import java.net.InterfaceAddress
import java.net.NetworkInterface

/**
 * Representa uma interface de rede JVM pronta para `joinGroup` multicast, broadcast de sub-rede e anuncio LAN/Hotspot.
 */
data class SelectedLanInterface(
    val networkInterface: NetworkInterface,
    val ipv4Address: Inet4Address,
    val info: LanInterfaceInfo,
    val broadcastAddress: Inet4Address? = null,
    val supportsMulticast: Boolean = true,
)

/**
 * Provedor JVM/Android de interfaces de rede LAN/Hotspot com filtragem anti-Docker/VPN/Loopback (`TASK-DISC-001`).
 */
class JvmNetworkInterfaceProvider(
    private val extraExcludedPrefixes: List<String> = emptyList(),
    private val prioritizedPrefixes: List<String> = DEFAULT_PRIORITY_PREFIXES,
) : NetworkInterfaceProvider {

    fun selectDiscoverableInterfaces(): List<SelectedLanInterface> {
        val enumeration = runCatching { NetworkInterface.getNetworkInterfaces() }.getOrNull()
            ?: return emptyList()

        val selected = mutableListOf<SelectedLanInterface>()
        while (enumeration.hasMoreElements()) {
            val netIf = enumeration.nextElement()
            val name = netIf.name ?: ""
            val displayName = netIf.displayName ?: name
            if (isExtraExcluded(name, displayName)) continue

            val ipv4Entries = collectIpv4InterfaceAddresses(netIf)
            if (ipv4Entries.isEmpty()) continue

            val chosenIp = NetworkInterfaceFilter.selectValidHostIp(
                name = name,
                displayName = displayName,
                isUp = runCatching { netIf.isUp }.getOrDefault(false),
                isLoopback = runCatching { netIf.isLoopback }.getOrDefault(true),
                isVirtual = runCatching { netIf.isVirtual }.getOrDefault(true),
                ipv4Addresses = ipv4Entries.mapNotNull { it.ipv4.hostAddress },
            ) ?: continue

            val chosenEntry = ipv4Entries.firstOrNull { it.ipv4.hostAddress == chosenIp } ?: continue
            val supportsMulticast = runCatching { netIf.supportsMulticast() }.getOrDefault(false)
            val broadcastAddr = resolveSubnetBroadcast(chosenEntry.ipv4, chosenEntry.ifaceAddr)
            val gatewayCandidate = computeSubnetGatewayCandidate(
                localAddress = chosenEntry.ipv4,
                prefixLength = chosenEntry.ifaceAddr?.networkPrefixLength?.toInt() ?: DEFAULT_PREFIX_LEN,
            )

            selected += SelectedLanInterface(
                networkInterface = netIf,
                ipv4Address = chosenEntry.ipv4,
                info = LanInterfaceInfo(
                    name = name.ifBlank { chosenIp },
                    displayName = displayName.ifBlank { chosenIp },
                    ipv4Address = chosenIp,
                    supportsMulticast = supportsMulticast,
                    broadcastAddress = broadcastAddr?.hostAddress,
                    subnetGatewayCandidate = gatewayCandidate,
                ),
                broadcastAddress = broadcastAddr,
                supportsMulticast = supportsMulticast,
            )
        }

        return selected.sortedWith(
            compareBy<SelectedLanInterface>(
                { priorityRank(it.info.name) },
                { !it.supportsMulticast },
                { it.info.name },
            ),
        )
    }

    fun selectJoinableInterfaces(): List<SelectedLanInterface> =
        selectDiscoverableInterfaces().filter { it.supportsMulticast }

    override fun listLanInterfaces(): List<LanInterfaceInfo> =
        selectDiscoverableInterfaces().map { it.info }

    /**
     * Retorna possiveis enderecos IPv4 do gateway/host de Hotspot na sub-rede local (excluindo IPs proprios).
     */
    fun listGatewayCandidates(extraGateways: List<String> = emptyList()): List<String> {
        val discoverable = selectDiscoverableInterfaces()
        val ownIps = discoverable.mapTo(linkedSetOf()) { it.info.ipv4Address }
        val candidates = linkedSetOf<String>()

        for (raw in extraGateways + readLinuxDefaultGateways(excludedPrefixes = extraExcludedPrefixes)) {
            val trimmed = raw.trim()
            if (trimmed.isNotEmpty() && trimmed !in ownIps && NetworkInterfaceFilter.isRfc1918Ipv4(trimmed)) {
                candidates += trimmed
            }
        }
        for (nic in discoverable) {
            val gw = nic.info.subnetGatewayCandidate ?: continue
            if (gw !in ownIps && NetworkInterfaceFilter.isRfc1918Ipv4(gw)) {
                candidates += gw
            }
        }
        return candidates.toList()
    }

    private fun isExtraExcluded(name: String, displayName: String): Boolean {
        if (extraExcludedPrefixes.isEmpty()) return false
        val lowerName = name.trim().lowercase()
        val lowerDisplay = displayName.trim().lowercase()
        return extraExcludedPrefixes.any { prefix ->
            val p = prefix.lowercase()
            lowerName.startsWith(p) || lowerDisplay.startsWith(p)
        }
    }

    private fun priorityRank(name: String): Int {
        val lowerName = name.trim().lowercase()
        val idx = prioritizedPrefixes.indexOfFirst { lowerName.startsWith(it.lowercase()) }
        return if (idx >= 0) idx else prioritizedPrefixes.size
    }

    private data class Ipv4Entry(
        val ipv4: Inet4Address,
        val ifaceAddr: InterfaceAddress?,
    )

    private fun collectIpv4InterfaceAddresses(netIf: NetworkInterface): List<Ipv4Entry> {
        val byIp = LinkedHashMap<String, InterfaceAddress>()
        runCatching { netIf.interfaceAddresses }.getOrNull()?.forEach { ia ->
            val host = (ia.address as? Inet4Address)?.hostAddress
            if (host != null) {
                byIp[host] = ia
            }
        }
        val entries = mutableListOf<Ipv4Entry>()
        val enumAddrs = netIf.inetAddresses
        while (enumAddrs.hasMoreElements()) {
            val addr = enumAddrs.nextElement()
            if (addr is Inet4Address) {
                val host = addr.hostAddress
                entries += Ipv4Entry(ipv4 = addr, ifaceAddr = host?.let { byIp[it] })
            }
        }
        return entries
    }

    companion object {
        private const val DEFAULT_PREFIX_LEN = 24
        val DEFAULT_PRIORITY_PREFIXES: List<String> = listOf(
            "wlan",
            "swlan",
            "ap",
            "softap",
            "eth",
            "en",
            "wl",
            "rndis",
            "usb",
            "ncm",
        )

        internal fun resolveSubnetBroadcast(
            localAddress: Inet4Address,
            ifaceAddr: InterfaceAddress?,
        ): Inet4Address? {
            val systemBroadcast = ifaceAddr?.broadcast as? Inet4Address
            if (systemBroadcast != null && !systemBroadcast.isAnyLocalAddress && !systemBroadcast.isLoopbackAddress) {
                return systemBroadcast
            }
            val prefixLength = ifaceAddr?.networkPrefixLength?.toInt() ?: DEFAULT_PREFIX_LEN
            if (prefixLength !in 8..30) return null
            val ipInt = bytesToInt(localAddress.address)
            val mask = (-1 shl (32 - prefixLength))
            val broadcastInt = ipInt or mask.inv()
            return runCatching {
                Inet4Address.getByAddress(intToBytes(broadcastInt)) as? Inet4Address
            }.getOrNull()
        }

        internal fun computeSubnetGatewayCandidate(
            localAddress: Inet4Address,
            prefixLength: Int = DEFAULT_PREFIX_LEN,
        ): String? {
            if (prefixLength !in 16..30) return null
            val ipInt = bytesToInt(localAddress.address)
            val mask = (-1 shl (32 - prefixLength))
            val firstHostInt = (ipInt and mask) or 1
            if (firstHostInt == ipInt) return null
            val bytes = intToBytes(firstHostInt)
            val candidate = "${bytes[0].toInt() and 0xFF}.${bytes[1].toInt() and 0xFF}." +
                "${bytes[2].toInt() and 0xFF}.${bytes[3].toInt() and 0xFF}"
            return candidate.takeIf { NetworkInterfaceFilter.isRfc1918Ipv4(it) }
        }

        internal fun readLinuxDefaultGateways(
            procRoutePath: String = "/proc/net/route",
            excludedPrefixes: List<String> = emptyList(),
        ): List<String> =
            runCatching {
                val file = File(procRoutePath)
                if (!file.isFile || !file.canRead()) return emptyList()
                val gateways = linkedSetOf<String>()
                file.useLines { lines ->
                    lines.drop(1).forEach { rawLine ->
                        val cols = rawLine.trim().split(Regex("\\s+"))
                        if (cols.size >= 4) {
                            val iface = cols[0]
                            val dest = cols[1]
                            val gwHex = cols[2]
                            val flags = cols[3].toIntOrNull(16) ?: 0
                            val lowerIface = iface.trim().lowercase()
                            val extraExcluded = excludedPrefixes.any { lowerIface.startsWith(it.lowercase()) }
                            // Destino 00000000 com flag RTF_GATEWAY (0x2)
                            if (dest == "00000000" &&
                                (flags and 0x2) != 0 &&
                                !extraExcluded &&
                                !NetworkInterfaceFilter.isExcludedInterfaceName(iface, iface)
                            ) {
                                parseLittleEndianHexIpv4(gwHex)?.let { ip ->
                                    if (NetworkInterfaceFilter.isRfc1918Ipv4(ip)) {
                                        gateways += ip
                                    }
                                }
                            }
                        }
                    }
                }
                gateways.toList()
            }.getOrElse { emptyList() }

        internal fun parseLittleEndianHexIpv4(hex: String): String? {
            val clean = hex.trim()
            if (clean.length != 8) return null
            val value = clean.toLongOrNull(16) ?: return null
            val b0 = (value and 0xFF).toInt()
            val b1 = ((value ushr 8) and 0xFF).toInt()
            val b2 = ((value ushr 16) and 0xFF).toInt()
            val b3 = ((value ushr 24) and 0xFF).toInt()
            return "$b0.$b1.$b2.$b3"
        }

        private fun bytesToInt(bytes: ByteArray): Int =
            ((bytes[0].toInt() and 0xFF) shl 24) or
                ((bytes[1].toInt() and 0xFF) shl 16) or
                ((bytes[2].toInt() and 0xFF) shl 8) or
                (bytes[3].toInt() and 0xFF)

        private fun intToBytes(value: Int): ByteArray = byteArrayOf(
            ((value ushr 24) and 0xFF).toByte(),
            ((value ushr 16) and 0xFF).toByte(),
            ((value ushr 8) and 0xFF).toByte(),
            (value and 0xFF).toByte(),
        )
    }
}

