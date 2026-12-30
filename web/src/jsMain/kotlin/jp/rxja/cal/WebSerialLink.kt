package jp.rxja.cal

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.khronos.webgl.Int8Array
import org.khronos.webgl.Uint8Array
import kotlin.js.Promise
import kotlin.js.json

private suspend fun promise(p: dynamic): dynamic = p.unsafeCast<Promise<Any?>>().await()

class WebSerialLink private constructor(private val port: dynamic) : SerialLink {
    private val reader = port.readable.getReader()
    private val writer = port.writable.getWriter()
    private val incoming = Channel<ByteArray>(Channel.UNLIMITED)
    private var rest = ByteArray(0)
    private val scope = MainScope()

    init {
        scope.launch {
            try {
                while (true) {
                    val result = promise(reader.read())
                    if (result.done == true) break
                    val v = result.value.unsafeCast<Uint8Array>()
                    incoming.send(Int8Array(v.buffer, v.byteOffset, v.length).unsafeCast<ByteArray>())
                }
            } catch (e: Throwable) {
                incoming.close(e)
            }
        }
    }

    override suspend fun write(data: ByteArray) {
        val a = data.unsafeCast<Int8Array>()
        promise(writer.write(Uint8Array(a.buffer, a.byteOffset, a.length)))
    }

    override suspend fun read(buffer: ByteArray): Int {
        if (rest.isEmpty()) rest = withTimeoutOrNull(200) { incoming.receive() } ?: return 0
        val n = minOf(rest.size, buffer.size)
        rest.copyInto(buffer, 0, 0, n)
        rest = rest.copyOfRange(n, rest.size)
        return n
    }

    override fun close() {}

    suspend fun shutdown() {
        try {
            promise(reader.cancel())
            reader.releaseLock()
            writer.releaseLock()
            promise(port.close())
        } finally {
            scope.cancel()
        }
    }

    companion object {
        /** Must be called from a click. */
        suspend fun open(): WebSerialLink {
            val serial = js("navigator.serial")
            if (serial == null) throw RadioException("このブラウザーは Web Serial に対応していません")
            val port = promise(serial.requestPort())
            promise(port.open(json("baudRate" to 38400)))
            try {
                promise(port.setSignals(json("dataTerminalReady" to true, "requestToSend" to true)))
            } catch (ignored: Throwable) {
            }
            return WebSerialLink(port)
        }
    }
}
