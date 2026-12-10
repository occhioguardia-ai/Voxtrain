package it.voxtrain.app

import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.PrintWriter
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Lobby LAN locale: un telefono ospita e fino a tre telefoni si collegano
 * alla stessa rete Wi-Fi. Il trasporto resta confinato alla rete locale.
 */
object LanLobby {
    private const val PORT = 47620
    private data class Peer(val socket: Socket, val writer: PrintWriter, val name: String)
    @Volatile private var server: ServerSocket? = null
    @Volatile private var clientSocket: Socket? = null
    private val peers = CopyOnWriteArrayList<Peer>()
    private val playerNames = CopyOnWriteArrayList<String>()

    fun startHost(hostName: String, onState: (String, List<String>) -> Unit): String {
        close()
        return try {
            val ss = ServerSocket(PORT)
            server = ss
            playerNames.add(hostName.ifBlank { "Host" })
            Thread {
                try {
                    while (!ss.isClosed && peers.size < 3) {
                        val socket = ss.accept()
                        socket.soTimeout = 15000
                        val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
                        val hello = reader.readLine().orEmpty()
                        if (!hello.startsWith("JOIN|")) {
                            socket.close()
                            continue
                        }
                        val name = hello.substringAfter("|").take(24).ifBlank { "Ospite" }
                        val peer = Peer(socket, PrintWriter(socket.getOutputStream(), true), name)
                        peers.add(peer)
                        playerNames.add(name)
                        socket.soTimeout = 0
                        broadcastPlayers()
                        onState("Connesso: $name", playerNames.toList())
                        Thread {
                            try {
                                while (reader.readLine() != null) { /* keep connection alive */ }
                            } catch (_: Exception) {
                            } finally {
                                peers.remove(peer)
                                playerNames.remove(name)
                                try { socket.close() } catch (_: Exception) {}
                                broadcastPlayers()
                                onState("Un giocatore si è disconnesso", playerNames.toList())
                            }
                        }.start()
                    }
                    onState("Stanza piena: massimo 4 giocatori", playerNames.toList())
                } catch (e: Exception) {
                    if (!ss.isClosed) onState("Errore stanza: ${e.message ?: "connessione"}", playerNames.toList())
                }
            }.start()
            localIpv4()
        } catch (e: Exception) {
            onState("Impossibile creare la stanza: ${e.message ?: "Wi-Fi non disponibile"}", emptyList())
            ""
        }
    }

    fun join(host: String, playerName: String, onState: (String, List<String>) -> Unit) {
        Thread {
            try {
                val socket = Socket(host, PORT)
                clientSocket = socket
                socket.keepAlive = true
                val writer = PrintWriter(socket.getOutputStream(), true)
                writer.println("JOIN|${playerName.ifBlank { "Giocatore" }.take(24)}")
                val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
                onState("Collegato alla stanza Wi-Fi", emptyList())
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.startsWith("PLAYERS|")) {
                        val names = line.substringAfter("|").split(";").filter { it.isNotBlank() }
                        onState("Connesso alla partita", names)
                    }
                }
                onState("Connessione interrotta", emptyList())
                socket.close()
                if (clientSocket === socket) clientSocket = null
            } catch (e: Exception) {
                onState("Connessione non riuscita: controlla IP e rete Wi-Fi", emptyList())
            }
        }.start()
    }

    private fun broadcastPlayers() {
        val message = "PLAYERS|" + playerNames.joinToString(";")
        peers.forEach { peer ->
            try { peer.writer.println(message) } catch (_: Exception) {}
        }
    }

    private fun localIpv4(): String {
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val network = interfaces.nextElement()
                if (!network.isUp || network.isLoopback) continue
                val addresses = network.inetAddresses
                while (addresses.hasMoreElements()) {
                    val address = addresses.nextElement()
                    if (address is Inet4Address && !address.isLoopbackAddress && address.isSiteLocalAddress) {
                        return address.hostAddress ?: ""
                    }
                }
            }
        } catch (_: Exception) {}
        return ""
    }

    fun close() {
        try { server?.close() } catch (_: Exception) {}
        server = null
        try { clientSocket?.close() } catch (_: Exception) {}
        clientSocket = null
        peers.forEach { try { it.socket.close() } catch (_: Exception) {} }
        peers.clear()
        playerNames.clear()
    }
}
