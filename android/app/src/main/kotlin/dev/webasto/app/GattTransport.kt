package dev.webasto.app

// The GATT operations the session needs, with no Android types, so the session logic runs on the JVM.
// UUIDs are lower case strings (webasto.protocol.Proto). Every suspend call throws LinkException on failure.
interface GattTransport {
    // Set before connect(); called from any thread.
    interface Listener {
        fun onNotification(uuid: String, bytes: ByteArray)

        // The link is gone (also after our own disconnect). Called at most once per connect().
        fun onDisconnected(reason: String)
    }

    var listener: Listener?

    // Link up, MTU negotiated, services discovered.
    suspend fun connect()

    fun hasCharacteristic(uuid: String): Boolean

    // Plain read (the Info version byte).
    suspend fun read(uuid: String): ByteArray

    // Write with response.
    suspend fun write(uuid: String, bytes: ByteArray)

    suspend fun subscribe(uuid: String)

    suspend fun unsubscribe(uuid: String)

    // Ends the link and frees the handle; safe to call when not connected. connect() may be called again afterwards.
    suspend fun disconnect()
}
