package dev.wifilinker.core

interface Transport : AutoCloseable {
    var onReceive: ((bytes: ByteArray, address: String) -> Unit)?
    fun send(bytes: ByteArray, address: String)
    override fun close()
}
