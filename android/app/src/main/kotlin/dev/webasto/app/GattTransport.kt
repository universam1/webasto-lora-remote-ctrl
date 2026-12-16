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

    // Bulk transfer test (BULK characteristic). The defaults are for transports without it.

    // The negotiated ATT MTU of the link (23 until known).
    val mtu: Int get() = 23

    // The MTU the next connect() asks for; 0 = no request.
    fun requestMtuOnConnect(mtu: Int) {}

    // Write without response; returns once the stack took the frame (onCharacteristicWrite), so the next one may follow.
    suspend fun writeNoResponse(uuid: String, bytes: ByteArray): Unit = throw LinkException("Nicht unterstützt")

    // Connection priority high or balanced.
    suspend fun setHighPriority(high: Boolean) {}

    // Ends the link and frees the handle; safe to call when not connected. connect() may be called again afterwards.
    suspend fun disconnect()
}
