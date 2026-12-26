package app.kultr.android.connect

import android.content.Context
import android.util.Log
import app.kultr.core.connect.DirectConnection
import app.kultr.core.connect.DirectConnections
import app.kultr.core.connect.DirectEvents
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.Executors

/**
 * WebRTC for music that goes straight from one device to the other: data
 * channels only, no camera and no microphone.
 *
 * Its callbacks come on a thread that WebRTC needs for everything else too,
 * so a call into it from there would wait for itself. Everything but sending
 * is done on [queue] instead.
 */
class WebRtc(private val context: Context) : DirectConnections {
    private val queue = Executors.newSingleThreadExecutor { Thread(it, "webrtc-calls").apply { isDaemon = true } }

    /** Loaded with the first connection: most people never need it. */
    private val factory: PeerConnectionFactory by lazy {
        PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(context).createInitializationOptions())
        PeerConnectionFactory.builder().createPeerConnectionFactory()
    }

    override fun offer(events: DirectEvents): DirectConnection = Connection(events, offer = null)
    override fun answer(offer: String, events: DirectEvents): DirectConnection = Connection(events, offer)

    private inner class Connection(private val events: DirectEvents, offer: String?) : DirectConnection {
        private val peer: PeerConnection

        /** Guards [channel] against being thrown away while it sends. */
        private val lock = Any()
        private var channel: DataChannel? = null
        private var closed = false

        /** The end was reported already. */
        private var told = false

        @Volatile
        override var isOpen = false
            private set

        /** This end's description, once WebRTC has it; and all addresses in it. */
        private val described = CompletableDeferred<Boolean>()
        private val gathered = CompletableDeferred<Unit>()

        init {
            val started = try {
                factory
            } catch (err: Throwable) {
                // No WebRTC for this phone's processor.
                Log.w(TAG, "No WebRTC", err)
                throw IOException("No WebRTC")
            }
            val servers = listOf(PeerConnection.IceServer.builder(STUN).createIceServer())
            peer = started.createPeerConnection(servers, observer()) ?: throw IOException("No connection")
            queue.execute {
                if (closed) return@execute
                if (offer == null) {
                    use(peer.createDataChannel("music", DataChannel.Init()))
                    peer.createOffer(step(::describeAs), MediaConstraints())
                } else {
                    val theirs = SessionDescription(SessionDescription.Type.OFFER, offer)
                    peer.setRemoteDescription(step { peer.createAnswer(step(::describeAs), MediaConstraints()) }, theirs)
                }
            }
        }

        private fun describeAs(mine: SessionDescription?) {
            if (mine != null) peer.setLocalDescription(step { described.complete(true) }, mine)
        }

        /** What comes after a step of the agreement, or its end when that didn't work. */
        private fun step(next: (SessionDescription?) -> Unit) = object : SdpObserver {
            override fun onCreateSuccess(made: SessionDescription?) = then { next(made) }
            override fun onSetSuccess() = then { next(null) }
            override fun onCreateFailure(why: String?) = failed(why)
            override fun onSetFailure(why: String?) = failed(why)

            private fun failed(why: String?) {
                Log.i(TAG, "No agreement: $why")
                described.complete(false)
            }
        }

        private fun then(next: () -> Unit) = queue.execute { if (!closed) next() }

        private fun observer() = object : PeerConnection.Observer {
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {
                if (state == PeerConnection.IceGatheringState.COMPLETE) gathered.complete(Unit)
            }

            override fun onConnectionChange(state: PeerConnection.PeerConnectionState?) {
                if (state == PeerConnection.PeerConnectionState.FAILED || state == PeerConnection.PeerConnectionState.CLOSED) ended()
            }

            override fun onDataChannel(theirs: DataChannel) = then { use(theirs) }
            override fun onSignalingChange(state: PeerConnection.SignalingState?) = Unit
            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) = Unit
            override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
            override fun onIceCandidate(candidate: IceCandidate?) = Unit
            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) = Unit
            override fun onAddStream(stream: MediaStream?) = Unit
            override fun onRemoveStream(stream: MediaStream?) = Unit
            override fun onRenegotiationNeeded() = Unit
        }

        private fun use(made: DataChannel) {
            synchronized(lock) { channel = made }
            made.registerObserver(object : DataChannel.Observer {
                override fun onBufferedAmountChange(before: Long) = Unit
                override fun onStateChange() = then { look(made) }
                override fun onMessage(message: DataChannel.Buffer) {
                    val bytes = ByteArray(message.data.remaining()).also(message.data::get)
                    if (message.binary) events.onBytes(bytes) else events.onText(String(bytes))
                }
            })
            // The other end's may be open already.
            look(made)
        }

        private fun look(made: DataChannel) {
            when (made.state()) {
                DataChannel.State.OPEN -> if (!isOpen) {
                    isOpen = true
                    events.onOpen()
                }
                DataChannel.State.CLOSING, DataChannel.State.CLOSED -> ended()
                else -> Unit
            }
        }

        private fun ended() {
            isOpen = false
            described.complete(false)
            queue.execute {
                if (told || closed) return@execute
                told = true
                events.onClosed()
            }
        }

        override suspend fun describe(): String? {
            if (!described.await()) return null
            // One message instead of many small ones; a server that doesn't answer isn't waited for.
            withTimeoutOrNull(GATHER_MS) { gathered.await() }
            val text = CompletableDeferred<String?>()
            queue.execute { text.complete(if (closed) null else peer.localDescription?.description) }
            return text.await()
        }

        override fun answered(answer: String) = then {
            peer.setRemoteDescription(step { }, SessionDescription(SessionDescription.Type.ANSWER, answer))
        }

        override val waiting: Long get() = synchronized(lock) { channel?.takeIf { isOpen }?.bufferedAmount() ?: 0 }

        override fun send(text: String) = send(text.toByteArray(), binary = false)
        override fun send(bytes: ByteArray) = send(bytes, binary = true)

        private fun send(bytes: ByteArray, binary: Boolean) {
            synchronized(lock) { channel?.takeIf { isOpen }?.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), binary)) }
        }

        override fun close() {
            isOpen = false
            described.complete(false)
            queue.execute {
                if (closed) return@execute
                closed = true
                synchronized(lock) {
                    channel?.unregisterObserver()
                    channel?.close()
                    channel?.dispose()
                    channel = null
                }
                // Closes it first.
                peer.dispose()
            }
        }
    }

    private companion object {
        const val TAG = "Kultr"
        const val GATHER_MS = 2_500L

        /** Tells a device its address on the internet; nothing else goes there. */
        const val STUN = "stun:stun.cloudflare.com:3478"
    }
}
