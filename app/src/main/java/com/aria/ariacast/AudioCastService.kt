package com.aria.ariacast

import android.annotation.SuppressLint
import android.app.Activity
import android.app.ForegroundServiceStartNotAllowedException
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMetadata
import android.media.projection.MediaProjection
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.media.VolumeProvider
import android.media.projection.MediaProjectionManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import android.support.v4.media.session.MediaSessionCompat
import com.aria.ariacast.volume.CastRouteSession
import com.aria.ariacast.volume.CastRouteState
import com.aria.ariacast.volume.LocalVolumeFallback
import com.aria.ariacast.volume.VolumeKeyPolicy
import io.ktor.client.*
import io.ktor.client.engine.okhttp.*
import io.ktor.client.plugins.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.plugins.logging.*
import io.ktor.client.plugins.websocket.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.websocket.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.Json
import org.json.JSONArray
import org.json.JSONObject
import com.aria.ariacast.airplay.AirPlayAuthRequiredException
import com.aria.ariacast.airplay.AirPlayBusyException
import com.aria.ariacast.airplay.AirPlaySenderIdentity
import com.aria.ariacast.airplay.AirPlaySessionListener
import com.aria.ariacast.airplay.AirPlayStreamer
import com.aria.ariacast.airplay.AirPlayTimingUnsupportedException
import com.aria.ariacast.airplay.AirPlayVolume
import com.aria.ariacast.airplay.DacpServer
import com.aria.ariacast.airplay.PtpMaster
import com.aria.ariacast.airplay2.AirPlay2Client
import com.aria.ariacast.airplay2.HapCredentials
import com.aria.ariacast.cast.CastClient
import com.aria.ariacast.cast.CastListener
import com.aria.ariacast.cast.CastMetadata
import com.aria.ariacast.raop.AudioResampler
import com.aria.ariacast.raop.RaopClient
import com.aria.ariacast.companion.CompanionHub
import com.aria.ariacast.pipeline.AudioSource
import com.aria.ariacast.pipeline.FgsTypes
import com.aria.ariacast.pipeline.MicrophoneSource
import com.aria.ariacast.pipeline.ProjectionCaptureSource
import com.aria.ariacast.pipeline.SourceKind
import com.aria.ariacast.pipeline.SpeakerDsp
import com.aria.ariacast.pipeline.SpeakerSound
import com.aria.ariacast.dlna.Dlna
import com.aria.ariacast.quirks.DeviceIdentity
import com.aria.ariacast.quirks.DeviceQuirks
import com.aria.ariacast.quirks.FeedbackLedger
import com.aria.ariacast.quirks.SpeakerFeedback
import com.aria.ariacast.ui.AppVisibility
import com.aria.ariacast.ui.SpeakerFeedbackActivity
import com.aria.ariacast.quirks.SpeakerConfig
import com.aria.ariacast.receiver.ReceiverHub
import com.aria.ariacast.sendspin.SendspinHub
import com.aria.ariacast.pipeline.PcmFormat
import com.aria.ariacast.vban.VbanProtocol
import com.aria.ariacast.vban.VbanStreamer
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.Locale
import kotlin.math.pow

data class CastDestination(
    val name: String,
    val host: String,
    val port: Int,
    val platform: String? = null,
    var delayMs: Int = 0,
    val extra: String? = null
)

class AudioCastService : Service() {

    private val job = SupervisorJob()
    private val scope = CoroutineScope(Dispatchers.IO + job)
    private var sessionJob: Job? = null

    private lateinit var mediaProjectionManager: MediaProjectionManager
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var videoCodec: MediaCodec? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var mediaSession: MediaSession? = null
    
    private lateinit var sharedPreferences: SharedPreferences
    private lateinit var securePreferences: SharedPreferences
    private lateinit var audioManager: AudioManager
    private var originalVolume: Int = 0
    
    private val _activeDestinations = MutableStateFlow<List<CastDestination>>(emptyList())
    val activeDestinations: StateFlow<List<CastDestination>> = _activeDestinations.asStateFlow()
    
    // These are all mutated from independent Dispatchers.IO coroutines (one per cast
    // destination, plus the metadata refresh timer and volume commands running
    // concurrently), so a plain HashMap/HashSet here is a real ConcurrentModificationException
    // risk - e.g. hitting Stop while a metadata push is in flight. synchronizedMap/Set
    // (rather than ConcurrentHashMap) for consistency with the iteration snapshots below.
    private val controlSessions = java.util.Collections.synchronizedMap(mutableMapOf<String, DefaultClientWebSocketSession>())
    // Connected AirPlay 1/2 sessions and Google Cast sessions, keyed by receiver host.
    private val airplayStreamers = java.util.Collections.synchronizedMap(mutableMapOf<String, AirPlayStreamer>())
    private val castClients = java.util.Collections.synchronizedMap(mutableMapOf<String, CastClient>())
    private val lastSentMetadata = java.util.Collections.synchronizedMap(mutableMapOf<String, String>())
    private val lastSentArtwork = java.util.Collections.synchronizedMap(mutableMapOf<String, Int>())
    @Volatile private var ptpMaster: PtpMaster? = null
    private var dacpServer: DacpServer? = null
    private var dacpRegistration: NsdManager.RegistrationListener? = null
    private var volumeProvider: VolumeProvider? = null
    /** MediaRouter2 routing session for the cast target (Android 11+), see [CastRouteSession]. */
    private var castRouteSession: Any? = null
    private var routingControllerId: String? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    /** What the source app last showed, mirrored onto AriaCast's session by [reassertVolumeSession]. */
    private var mirroredMetadata: MediaMetadata? = null
    private var mirroredSourceState: PlaybackState? = null
    private var pendingReassertReason: String? = null
    private val reassertRunnable = Runnable { performReassert() }
    private val localVolumeFallback = LocalVolumeFallback(FALLBACK_PARK_LEVEL)
    private var localVolumeReceiver: BroadcastReceiver? = null
    private var volumeBeforeMute = -1
    @Volatile private var lastPlayingState: Boolean? = null
    
    private val dacpId by lazy { 
        sharedPreferences.getString("dacp_id", null) ?: run {
            val id = UUID.randomUUID().toString().replace("-", "").take(16).uppercase()
            sharedPreferences.edit().putString("dacp_id", id).apply()
            id
        }
    }
    private val activeRemote by lazy {
        sharedPreferences.getString("active_remote", null) ?: run {
            val id = (10000000..99999999).random().toString()
            sharedPreferences.edit().putString("active_remote", id).apply()
            id
        }
    }
    private val airplayDeviceId by lazy {
        sharedPreferences.getString("airplay_device_id", null) ?: run {
            val id = (1..6).joinToString(":") { "%02X".format((0..255).random()) }
            sharedPreferences.edit().putString("airplay_device_id", id).apply()
            id
        }
    }

    // The long-term identity AirPlay receivers pair with. The Ed25519 seed is a secret
    // (whoever holds it can impersonate this phone to receivers paired with it), so it
    // lives in the non-backed-up secure prefs alongside receiver passwords/pairings.
    private val airPlayIdentity by lazy {
        val seedHex = securePreferences.getString(KEY_PAIRING_SEED, null)?.takeIf { it.length == 64 } ?: run {
            val seed = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }
            val hex = seed.joinToString("") { "%02x".format(it) }
            securePreferences.edit().putString(KEY_PAIRING_SEED, hex).apply()
            hex
        }
        val pairingId = securePreferences.getString(KEY_PAIRING_ID, null) ?: run {
            val id = UUID.randomUUID().toString().uppercase()
            securePreferences.edit().putString(KEY_PAIRING_ID, id).apply()
            id
        }
        AirPlaySenderIdentity(
            deviceId = airplayDeviceId,
            dacpId = dacpId,
            activeRemote = activeRemote,
            name = getString(R.string.app_name),
            model = Build.MODEL ?: "Android",
            pairingSeed = ByteArray(32) { seedHex.substring(it * 2, it * 2 + 2).toInt(16).toByte() },
            pairingId = pairingId
        )
    }

    val serverHost: String? get() = _activeDestinations.value.firstOrNull()?.host
    val serverName: String? get() = if (_activeDestinations.value.size > 1) "Multiroom Group" else _activeDestinations.value.firstOrNull()?.name
    val serverPort: Int get() = _activeDestinations.value.firstOrNull()?.port ?: 0
    val serverPlatform: String? get() = _activeDestinations.value.firstOrNull()?.platform

    private var currentArtworkBytes: ByteArray? = null
    private var lastBitrateTime = 0L
    private var lastSentFramesForBitrate = 0L
    private var currentBitrateString = "0 kbps"

    private val client by lazy {
        HttpClient(OkHttp) {
            engine {
                config {
                    connectTimeout(15, TimeUnit.SECONDS)
                    readTimeout(15, TimeUnit.SECONDS)
                    writeTimeout(15, TimeUnit.SECONDS)
                    val dispatcher = okhttp3.Dispatcher()
                    dispatcher.maxRequests = 64
                    dispatcher.maxRequestsPerHost = 16
                    dispatcher(dispatcher)
                }
            }
            install(WebSockets) {
                pingInterval = 5000
                maxFrameSize = Long.MAX_VALUE
            }
            install(HttpTimeout) {
                requestTimeoutMillis = 10000
                connectTimeoutMillis = 10000
            }
            install(Logging) {
                logger = object : Logger {
                    override fun log(message: String) {
                        Log.i(TAG, "Ktor: $message")
                    }
                }
                level = LogLevel.INFO
            }
            install(ContentNegotiation) {
                json(Json {
                    ignoreUnknownKeys = true
                    isLenient = true
                })
            }
        }
    }

    private val _state = MutableStateFlow<CastState>(CastState.OFF)
    val state: StateFlow<CastState> = _state.asStateFlow()

    private val _stats = MutableStateFlow(CastingStats())
    val stats: StateFlow<CastingStats> = _stats.asStateFlow()

    private val _sourceKind = MutableStateFlow<SourceKind?>(null)
    /** Which source is feeding the audio bus, or null when not casting. */
    val sourceKind: StateFlow<SourceKind?> = _sourceKind.asStateFlow()

    private val _sourceSilent = MutableStateFlow<Boolean?>(null)
    /** True while the source produces only silence (used by the connection doctor). */
    val sourceSilent: StateFlow<Boolean?> = _sourceSilent.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    /** Human-readable reason for the last ERROR state. */
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private var mutedForSource = false

    /** Fade-in at the start of a cast and the sleep timer's fade-out, ahead of every sink. */
    private val masterGain = com.aria.ariacast.pipeline.MasterGain()
    private var sleepTimerJob: Job? = null

    private val _sleepTimerRemainingMs = MutableStateFlow<Long?>(null)
    /** Time left on the sleep timer, or null when none is set. */
    val sleepTimerRemainingMs: StateFlow<Long?> = _sleepTimerRemainingMs.asStateFlow()

    /** Stops the cast after [minutes], fading the sound out over the last 30 seconds. */
    fun setSleepTimer(minutes: Int) {
        if (minutes <= 0) { cancelSleepTimer(); return }
        if (_state.value != CastState.CASTING && _state.value != CastState.CONNECTING) return
        sleepTimerJob?.cancel()
        masterGain.startTimer(minutes * 60_000L)
        _sleepTimerRemainingMs.value = masterGain.remainingMs()
        sleepTimerJob = scope.launch {
            while (isActive) {
                val left = masterGain.remainingMs() ?: break
                _sleepTimerRemainingMs.value = left
                if (left == 0L) {
                    PacketLogger.log(PacketDirection.IN, PacketType.CONTROL, "Sleep timer ended: stopping the cast")
                    withContext(Dispatchers.Main) { stopCasting() }
                    break
                }
                delay(minOf(left, 1_000L))
            }
        }
    }

    fun cancelSleepTimer() {
        sleepTimerJob?.cancel()
        sleepTimerJob = null
        masterGain.cancelTimer()
        _sleepTimerRemainingMs.value = null
    }

    private val _metadata = MutableStateFlow<TrackMetadata?>(null)
    val metadata: StateFlow<TrackMetadata?> = _metadata.asStateFlow()

    /** A receiver needs a PIN (shown on its screen) or a password from the user. */
    data class PairingRequest(val host: String, val name: String, val kind: AirPlayAuthRequiredException.Kind)

    private val _pairingPinRequest = MutableStateFlow<PairingRequest?>(null)
    val pairingPinRequest: StateFlow<PairingRequest?> = _pairingPinRequest.asStateFlow()

    @Volatile private var activePinDeferred: CompletableDeferred<String?>? = null
    // Several receivers in a group may each need a code; ask for them one at a time.
    private val pairingPromptMutex = Mutex()

    private val _controlCommands = MutableSharedFlow<MediaCommand>(extraBufferCapacity = 10)
    val controlCommands: SharedFlow<MediaCommand> = _controlCommands.asSharedFlow()

    private val _seekRequests = MutableSharedFlow<Long>(extraBufferCapacity = 10)
    /** Positions (ms) a receiver or the UI asked to seek to; applied to the app playing on this device. */
    val seekRequests: SharedFlow<Long> = _seekRequests.asSharedFlow()

    private val _canSeek = MutableStateFlow(false)
    /** Whether the app playing on this device accepts seeking (not e.g. a live stream). */
    val canSeek: StateFlow<Boolean> = _canSeek.asStateFlow()

    private val _audioBufferFlow = MutableSharedFlow<ByteArray>(
        replay = 0,
        extraBufferCapacity = 500,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val audioBufferFlow: SharedFlow<ByteArray> = _audioBufferFlow.asSharedFlow()

    private val metadataChannel = Channel<TrackMetadata>(Channel.CONFLATED)

    private val binder = AudioCastBinder()

    inner class AudioCastBinder : Binder() {
        fun getService(): AudioCastService = this@AudioCastService
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        mediaProjectionManager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        sharedPreferences = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        securePreferences = getSharedPreferences(SECURE_PREFS_NAME, MODE_PRIVATE)
        audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
        _volumePercent.value = receiverVolumePercent()
        com.aria.ariacast.webremote.WebRemote.service = this
        // Keep the home-screen widget in step with the cast state.
        scope.launch {
            kotlinx.coroutines.flow.combine(_state, _activeDestinations) { st, d -> st to d }.collect { (st, d) ->
                com.aria.ariacast.automation.WidgetStatus.update(this@AudioCastService, st == CastState.CASTING,
                    d.takeIf { it.isNotEmpty() }?.joinToString(", ") { it.name })
            }
        }
        
        startMetadataWorker()
        startArtworkServer()
    }

    private fun startMetadataWorker() {
        scope.launch {
            for (metadata in metadataChannel) {
                _metadata.value = metadata
                performMetadataUpdate(metadata)
            }
        }
    }

    private fun CoroutineScope.startMetadataRefreshLoop() {
        launch {
            while (isActive) {
                delay(10000)
                _metadata.value?.let { currentMetadata ->
                    performMetadataUpdate(currentMetadata)
                }
            }
        }
    }

    /**
     * Serves the current artwork at http://<phone>:[ARTWORK_PORT]/artwork.jpg for receivers that
     * fetch it by URL (AriaCast, DLNA, Google Cast, ...). It lives as long as the service: it used
     * to be closed by every [cleanupSession] (which also runs at the start of each cast) and only
     * restarted for DLNA/Google Cast, so every other receiver got an artwork URL nobody answered.
     */
    @Synchronized
    private fun startArtworkServer() {
        if (artworkServerJob?.isActive == true) return
        try { artworkServerSocket?.close() } catch (e: Exception) {}
        artworkServerJob = scope.launch(Dispatchers.IO) {
            try {
                val serverSocket = ServerSocket()
                serverSocket.reuseAddress = true
                serverSocket.bind(java.net.InetSocketAddress(ARTWORK_PORT))
                artworkServerSocket = serverSocket
                while (isActive) {
                    // A closed socket would otherwise spin here forever and keep the job "active".
                    val clientSocket = try { serverSocket.accept() } catch (e: Exception) { if (serverSocket.isClosed) break else null } ?: continue
                    launch {
                        try {
                            clientSocket.soTimeout = 10000
                            val request = clientSocket.getInputStream().bufferedReader().readLine()
                            Log.d(TAG, "Artwork request: $request")
                            val output = clientSocket.getOutputStream()
                            val bytes = currentArtworkBytes
                            if (bytes != null) {
                                output.write("HTTP/1.1 200 OK\r\n".toByteArray())
                                output.write("Content-Type: ${artworkMimeType(bytes)}\r\n".toByteArray())
                                output.write("Content-Length: ${bytes.size}\r\n".toByteArray())
                                output.write("Cache-Control: no-cache\r\n".toByteArray())
                                output.write("Connection: close\r\n\r\n".toByteArray())
                                output.write(bytes)
                            } else {
                                output.write("HTTP/1.1 404 Not Found\r\n".toByteArray())
                                output.write("Connection: close\r\n\r\n".toByteArray())
                            }
                            output.flush()
                        } catch (e: Exception) {
                        } finally {
                            try { clientSocket.close() } catch (e: Exception) {}
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Could not start artwork server: ${e.message}")
            }
        }
    }

    private fun artworkMimeType(bytes: ByteArray): String =
        if (bytes.size > 3 && bytes[0] == 0x89.toByte() && bytes[1] == 'P'.code.toByte()) "image/png" else "image/jpeg"

    /** URL of the current artwork; the version query changes with the image so receivers don't show a cached one. */
    private fun artworkUrl(myIp: String, art: ByteArray): String =
        "http://$myIp:$ARTWORK_PORT/artwork.jpg?v=${art.contentHashCode().toUInt()}"

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                cleanupSession()

                val mediaProjectionToken = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_MEDIA_PROJECTION_TOKEN, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_MEDIA_PROJECTION_TOKEN)
                }

                val destinations = parseDestinations(intent)
                if (mediaProjectionToken != null && destinations.isNotEmpty()) {
                    startCasting(projectionSourceFactory(mediaProjectionToken), FgsTypes.MEDIA_PROJECTION, destinations)
                }
                return START_STICKY
            }
            ACTION_START_SOURCE -> {
                // Sources that need no screen-capture consent: microphone / line-in,
                // the AriaCompanion USB loopback, and audio this device is receiving.
                cleanupSession()
                val kind = SourceKind.fromId(intent.getStringExtra(EXTRA_SOURCE))
                val factory = kind?.let { sourceFactoryFor(it, intent) }
                val destinations = parseDestinations(intent)
                if (factory != null && destinations.isNotEmpty()) {
                    val fgsType = when (kind) {
                        SourceKind.MICROPHONE -> FgsTypes.MICROPHONE
                        SourceKind.COMPANION_USB -> FgsTypes.CONNECTED_DEVICE
                        else -> FgsTypes.MEDIA_PLAYBACK
                    }
                    startCasting(factory, fgsType, destinations)
                }
                return START_STICKY
            }
            ACTION_STOP -> {
                stopCasting()
                return START_NOT_STICKY
            }
        }
        return START_NOT_STICKY
    }

    private fun parseDestinations(intent: Intent): List<CastDestination> {
        val destinations = mutableListOf<CastDestination>()
        val serversJson = intent.getStringExtra(EXTRA_SERVERS_JSON)
        if (serversJson != null) {
            val array = JSONArray(serversJson)
            for (i in 0 until array.length()) {
                val obj = array.getJSONObject(i)
                destinations.add(CastDestination(
                    name = obj.getString("name"),
                    host = obj.getString("host"),
                    port = obj.getInt("port"),
                    platform = obj.optString("platform", null),
                    extra = obj.optString("extra", null)
                ))
            }
        } else {
            val host = intent.getStringExtra(EXTRA_SERVER_HOST)
            val port = intent.getIntExtra(EXTRA_SERVER_PORT, 0)
            val name = intent.getStringExtra(EXTRA_SERVER_NAME)
            val platform = intent.getStringExtra(EXTRA_SERVER_PLATFORM)
            val extra = intent.getStringExtra(EXTRA_SERVER_EXTRA)
            if (host != null && port != 0 && name != null) {
                destinations.add(CastDestination(name, host, port, platform, extra = extra))
            } else if (platform == "DLNA" && host != null && name != null) {
                destinations.add(CastDestination(name, host, 0, platform, extra = extra))
            }
        }
        return destinations
    }

    /** Builds the [AudioSource] for a start request; runs after the service is in the foreground. */
    private fun interface SourceFactory {
        fun create(): AudioSource?
    }

    private fun projectionSourceFactory(mediaProjectionToken: Intent) = SourceFactory {
        // MediaProjection token is single-use on Android 14+; obtain it exactly once.
        val projection = mediaProjectionManager.getMediaProjection(Activity.RESULT_OK, mediaProjectionToken)
        if (projection == null) {
            PacketLogger.log(PacketDirection.IN, PacketType.HANDSHAKE, "MediaProjection permission was not granted")
            null
        } else {
            mediaProjection = projection
            projection.registerCallback(mediaProjectionCallback, null)
            ProjectionCaptureSource(projection, sharedPreferences.getBoolean(KEY_CAPTURE_GAMES, true))
        }
    }

    private fun sourceFactoryFor(kind: SourceKind, intent: Intent): SourceFactory? = when (kind) {
        SourceKind.MICROPHONE -> SourceFactory {
            val inputId = intent.getIntExtra(EXTRA_INPUT_DEVICE_ID, -1).takeIf { it >= 0 }
            MicrophoneSource(this, inputId)
        }
        SourceKind.COMPANION_USB -> SourceFactory { CompanionHub.get(this).createSource() }
        SourceKind.RECEIVER -> SourceFactory { ReceiverHub.get(this).createBridgeSource() }
        SourceKind.SYSTEM_CAPTURE -> null // needs a MediaProjection token, see ACTION_START
    }

    private var currentSource: AudioSource? = null

    @SuppressLint("MissingPermission")
    private fun startCasting(
        sourceFactory: SourceFactory,
        foregroundType: Int,
        destinations: List<CastDestination>,
    ) {
        sessionJob?.cancel()

        _activeDestinations.value = destinations.map(::withSavedDelay)
        _state.value = CastState.CONNECTING
        sessionJob = SupervisorJob()
        val sessionScope = CoroutineScope(Dispatchers.IO + sessionJob!!)

        if (destinations.size == 1) {
            with(sharedPreferences.edit()) {
                putString(KEY_LAST_SERVER_HOST, destinations[0].host)
                putInt(KEY_LAST_SERVER_PORT, destinations[0].port)
                putString(KEY_LAST_SERVER_NAME, destinations[0].name)
                putString(KEY_LAST_SERVER_PLATFORM, destinations[0].platform)
                apply()
            }
        }

        if (!enterForeground(foregroundType)) {
            _state.value = CastState.ERROR
            return
        }

        acquireWakeLock()
        // Only intercept volume keys for protocols with remote volume control
        if (destinations.any { it.platform in listOf("AirPlay", "AirPlay2", "AriaCast", "DLNA", "Google Cast") }) {
            startVolumeSession()
        }
        if (destinations.any { it.platform == "AirPlay" || it.platform == "AirPlay2" }) {
            startDacpServer()
        }
        if (destinations.any { it.platform == "AirPlay2" }) {
            // Only succeeds where the privileged PTP ports can be bound (rooted devices);
            // otherwise AirPlay 2 uses NTP timing, falling back to AirPlay 1.
            ptpMaster = PtpMaster.tryCreate()
        }

        val source = sourceFactory.create()
        if (source == null) {
            stopVolumeSession()
            releaseWakeLock()
            sessionJob?.cancel()
            sessionJob = null
            _state.value = CastState.ERROR
            return
        }
        currentSource = source
        cancelSleepTimer()
        masterGain.beginSession()
        _sourceKind.value = source.kind
        if (source.muteLocalPlayback) {
            // Playback capture happens before the volume is applied, so muting the phone
            // avoids hearing everything twice without silencing the capture.
            originalVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, FALLBACK_PARK_LEVEL, 0)
            mutedForSource = true
            if (mediaSession != null) startLocalVolumeFallback()
        }

        sessionScope.launch {
            val failure = source.open()
            if (failure != null) {
                Log.e(TAG, "Source ${source.kind} failed to open: $failure")
                PacketLogger.log(PacketDirection.IN, PacketType.AUDIO, failure)
                _lastError.value = failure
                _state.value = CastState.ERROR
                return@launch
            }

            val videoEnabled = sharedPreferences.getBoolean(SettingsActivity.KEY_VIDEO_ENABLED, false)

            if (destinations.any { it.platform == "DLNA" || it.platform == "Google Cast" }) {
                startDlnaHttpServer()
                startArtworkServer()
            }

            launch {
                try {
                    var lastFrameWasSilent: Boolean? = null
                    source.run { frame ->
                        val isSilent = frame.all { it == 0.toByte() }
                        if (isSilent != lastFrameWasSilent) {
                            lastFrameWasSilent = isSilent
                            _sourceSilent.value = isSilent
                            PacketLogger.log(
                                PacketDirection.IN, PacketType.AUDIO,
                                if (isSilent) "Source is silent — no audio signal detected (check DRM/FLAG_SECURE source, or that something is actually playing)"
                                else "Source is producing a real audio signal"
                            )
                        }
                        masterGain.process(frame)
                        _audioBufferFlow.emit(frame)
                    }
                    PacketLogger.log(PacketDirection.IN, PacketType.AUDIO, "Source ${source.kind.id} ended")
                    // The source finished on its own (e.g. AriaCompanion unplugged): stop casting.
                    withContext(Dispatchers.Main) { stopCasting() }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "Audio source loop failed", e)
                    PacketLogger.log(PacketDirection.IN, PacketType.AUDIO, "Audio source loop crashed: ${e.message}")
                }
            }

            destinations.forEach { dest -> launchDestination(this, dest, videoEnabled && destinations.size == 1) }
            
            startMetadataRefreshLoop()
            _metadata.value?.let { sendMetadata(it) }
        }
    }

    private suspend fun askAboutSpeakerLater(dest: CastDestination) {
        val ledger = FeedbackLedger.of(sharedPreferences)
        val key = SpeakerFeedback.key(dest.platform, dest.name)
        // Either a minute passes, or the cast fails first: then the question is whether to report it.
        val failedEarly = withTimeoutOrNull(SpeakerFeedback.ASK_AFTER_MS) { _state.first { it == CastState.ERROR }; true } == true
        if (failedEarly) {
            if (SpeakerFeedback.shouldAskAfterFailure(_activeDestinations.value.size, ledger.asked(key), dest.platform)) {
                ledger.markAsked(key, System.currentTimeMillis())
                askAboutSpeaker(dest, failed = true)
            }
            return
        }
        val stillInCast = _activeDestinations.value.any { destKey(it) == destKey(dest) }
        if (!SpeakerFeedback.shouldAsk(_state.value == CastState.CASTING, stillInCast, ledger.asked(key), dest.platform)) return
        ledger.markAsked(key, System.currentTimeMillis())
        askAboutSpeaker(dest)
    }

    /** A dialog if the app is on screen, a notification with the two answers if not. */
    private fun askAboutSpeaker(dest: CastDestination, failed: Boolean = false) {
        val castState = listOfNotNull(_state.value.name, _lastError.value?.let { "last error: $it" }).joinToString(", ")
        fun open(answer: String? = null) = Intent(this, SpeakerFeedbackActivity::class.java)
            .putExtra(SpeakerFeedbackActivity.EXTRA_CAST_STATE, castState)
            .putExtra(SpeakerFeedbackActivity.EXTRA_PLATFORM, dest.platform)
            .putExtra(SpeakerFeedbackActivity.EXTRA_NAME, dest.name)
            .putExtra(SpeakerFeedbackActivity.EXTRA_HOST, dest.host)
            .putExtra(SpeakerFeedbackActivity.EXTRA_EXTRA, dest.extra)
            .apply { answer?.let { putExtra(SpeakerFeedbackActivity.EXTRA_ANSWER, it) } }
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (AppVisibility.visible) {
            startActivity(open(if (failed) SpeakerFeedbackActivity.ANSWER_FAILED else null))
            return
        }
        fun pending(code: Int, answer: String?) =
            PendingIntent.getActivity(this, code, open(answer), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(NotificationChannel(FEEDBACK_CHANNEL_ID, getString(R.string.feedback_channel), NotificationManager.IMPORTANCE_LOW))
        manager.notify(
            SpeakerFeedbackActivity.NOTIFICATION_ID,
            NotificationCompat.Builder(this, FEEDBACK_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_tile_icon)
                .setContentTitle(getString(if (failed) R.string.feedback_failed_title else R.string.feedback_title, dest.name))
                .setContentText(getString(if (failed) R.string.feedback_notification_failed else R.string.feedback_notification))
                .setContentIntent(pending(FEEDBACK_REQUEST_OPEN, if (failed) SpeakerFeedbackActivity.ANSWER_FAILED else null))
                .apply {
                    if (!failed) {
                        addAction(0, getString(R.string.feedback_works), pending(FEEDBACK_REQUEST_WORKS, SpeakerFeedbackActivity.ANSWER_WORKS))
                        addAction(0, getString(R.string.feedback_problem), pending(FEEDBACK_REQUEST_PROBLEM, SpeakerFeedbackActivity.ANSWER_PROBLEM))
                    }
                }
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .build()
        )
    }

    /** One job per destination, so speakers can be added or removed while casting. */
    private val destinationJobs = java.util.concurrent.ConcurrentHashMap<String, Job>()
    private fun destKey(d: CastDestination) = "${d.platform}|${d.host}|${d.port}"

    private fun launchDestination(scope: CoroutineScope, dest: CastDestination, withVideo: Boolean) {
        val started = SystemClock.elapsedRealtime()
        PacketLogger.log(PacketDirection.OUT, PacketType.HANDSHAKE,
            "Session start: ${DeviceIdentity.of(dest.platform, dest.name, dest.extra).reportLine()}, address=${dest.host}:${dest.port}", device = dest.host)
        DeviceQuirks.matching(DeviceIdentity.of(dest.platform, dest.name, dest.extra)).takeIf { it.isNotEmpty() }?.let { known ->
            val config = configFor(dest)
            PacketLogger.log(PacketDirection.OUT, PacketType.HANDSHAKE,
                "Known speaker: ${known.joinToString { it.id }}${if (config == SpeakerConfig()) "" else ", settings from the list: $config"}", device = dest.host)
        }
        val job = scope.launch(DeviceContext.element(dest.host)) {
            when (dest.platform) {
                "DLNA" -> startDlnaSession(dest)
                "Google Cast" -> startGoogleCastSession(dest)
                "AirPlay" -> startAirPlaySession(dest, airplay2 = false)
                "AirPlay2" -> startAirPlaySession(dest, airplay2 = true)
                "Snapcast" -> startSnapcastSession(dest)
                VbanProtocol.PLATFORM -> startVbanSession(dest)
                SendspinHub.PLATFORM -> startSendspinSourceSession()
                else -> {
                    launch { startControlSession(dest) }
                    if (withVideo) launch { startVideoSession(dest) }
                    launch { startAudioSession(dest) }
                    launch { startStatsSession(dest) }
                }
            }
        }
        // After a minute of playing, ask once whether the speaker works (see SpeakerFeedback).
        if (SpeakerFeedback.isAskable(dest.platform)) scope.launch { askAboutSpeakerLater(dest) }
        job.invokeOnCompletion { cause ->
            val how = when (cause) {
                null -> "finished"
                is CancellationException -> "stopped"
                else -> "failed: ${cause.message ?: cause.javaClass.simpleName}"
            }
            PacketLogger.log(PacketDirection.IN, PacketType.HANDSHAKE,
                "Session end: ${dest.name} after ${(SystemClock.elapsedRealtime() - started) / 1000} s ($how)", device = dest.host)
        }
        destinationJobs[destKey(dest)] = job
    }

    /**
     * Adds a speaker to the running cast without restarting the source (so no new
     * screen-capture prompt): room handoff and growing a group on the fly.
     */
    fun addDestination(dest: CastDestination) {
        val job = sessionJob ?: return
        if (_activeDestinations.value.any { destKey(it) == destKey(dest) }) return
        val scope = CoroutineScope(Dispatchers.IO + job)
        if ((dest.platform == "DLNA" || dest.platform == "Google Cast") && dlnaHttpServerJob?.isActive != true) {
            startDlnaHttpServer(); startArtworkServer()
        }
        if ((dest.platform == "AirPlay" || dest.platform == "AirPlay2") && dacpServer == null) startDacpServer()
        val withDelay = withSavedDelay(dest)
        _activeDestinations.value = _activeDestinations.value + withDelay
        launchDestination(scope, withDelay, withVideo = false)
        PacketLogger.log(PacketDirection.OUT, PacketType.HANDSHAKE, "Added ${dest.name} to the cast", device = dest.host)
        _metadata.value?.let { sendMetadata(it) }
        updateNotification()
    }

    /** Removes one speaker from the running cast; the others keep playing. */
    fun removeDestination(dest: CastDestination) {
        val remaining = _activeDestinations.value.filter { destKey(it) != destKey(dest) }
        if (remaining.isEmpty()) { stopCasting(); return }
        val teardown = stopRemoteSessions(listOf(dest))
        scope.launch {
            withTimeoutOrNull(3000) { teardown.joinAll() }
            destinationJobs.remove(destKey(dest))?.cancel()
            synchronized(airplayStreamers) { airplayStreamers.remove(dest.host) }?.let { runCatching { it.close() } }
            synchronized(castClients) { castClients.remove(dest.host) }?.let { runCatching { it.close() } }
            controlSessions.remove(dest.host)
        }
        _activeDestinations.value = remaining
        PacketLogger.log(PacketDirection.OUT, PacketType.HANDSHAKE, "Removed ${dest.name} from the cast", device = dest.host)
        updateNotification()
    }

    private var dlnaHttpServerJob: Job? = null
    private var artworkServerJob: Job? = null
    private var streamServerSocket: ServerSocket? = null
    private var artworkServerSocket: ServerSocket? = null

    private fun startDlnaHttpServer() {
        dlnaHttpServerJob?.cancel()
        try { streamServerSocket?.close() } catch (e: Exception) {}
        dlnaHttpServerJob = scope.launch(Dispatchers.IO) {
            try {
                val serverSocket = ServerSocket()
                serverSocket.reuseAddress = true
                serverSocket.bind(java.net.InetSocketAddress(STREAM_PORT))
                streamServerSocket = serverSocket
                Log.i(TAG, "Stream server started on port $STREAM_PORT")
                while (isActive) {
                    val clientSocket = try { serverSocket.accept() } catch (e: Exception) { null } ?: continue
                    launch {
                        val peer = clientSocket.inetAddress?.hostAddress
                        var streamStarted = 0L
                        var streamedBytes = 0L
                        var streamEnd = "cast stopped"
                        try {
                            clientSocket.setTcpNoDelay(true)
                            clientSocket.soTimeout = 30000
                            val input = clientSocket.getInputStream().bufferedReader()
                            val output = clientSocket.getOutputStream()
                            
                            val requestLine = input.readLine() ?: return@launch
                            Log.d(TAG, "Stream request: $requestLine")
                            
                            val headers = mutableMapOf<String, String>()
                            var line: String?
                            while (input.readLine().also { line = it } != null && line!!.isNotEmpty()) {
                                Log.d(TAG, "  Header: $line")
                                val parts = line!!.split(": ", limit = 2)
                                if (parts.size == 2) {
                                    headers[parts[0].lowercase()] = parts[1]
                                }
                            }

                            val ua = headers["user-agent"] ?: ""
                            val isApple = ua.contains("Apple", ignoreCase = true) || 
                                           ua.contains("Darwin", ignoreCase = true) ||
                                           ua.contains("libmpv", ignoreCase = true)
                            
                            val listed = _activeDestinations.value.firstOrNull { it.host == peer }?.let(::configFor)?.dlnaContentType
                            val contentType = listed ?: if (isApple) "audio/x-wav" else "audio/wav"
                            PacketLogger.log(PacketDirection.IN, PacketType.HANDSHAKE,
                                "Stream request from $peer: $requestLine, user-agent=\"${ua.take(80)}\"${headers["range"]?.let { ", range=$it" } ?: ""}, answering $contentType", device = peer)

                            val responseHeaders = StringBuilder()
                            responseHeaders.append("HTTP/1.1 200 OK\r\n")
                            responseHeaders.append("Content-Type: $contentType\r\n")
                            responseHeaders.append("Server: AirTunes/220.68\r\n")
                            responseHeaders.append("Connection: close\r\n")
                            responseHeaders.append("Cache-Control: no-cache, no-store, must-revalidate\r\n")
                            responseHeaders.append("Pragma: no-cache\r\n")
                            responseHeaders.append("Expires: 0\r\n")
                            responseHeaders.append("ICY-NAME: AriaCast Stream\r\n")
                            responseHeaders.append("ICY-METADATA: 0\r\n")
                            responseHeaders.append("Access-Control-Allow-Origin: *\r\n")
                            responseHeaders.append("\r\n")
                            
                            output.write(responseHeaders.toString().toByteArray())

                            if (requestLine.startsWith("HEAD")) {
                                output.flush()
                                PacketLogger.log(PacketDirection.OUT, PacketType.HANDSHAKE, "Answered a HEAD request from $peer", device = peer)
                                return@launch
                            }

                            // Send WAV header once at the start of the 200 OK response
                            val header = ByteBuffer.allocate(44).apply {
                                order(ByteOrder.LITTLE_ENDIAN)
                                put("RIFF".toByteArray())
                                putInt(-1) 
                                put("WAVE".toByteArray())
                                put("fmt ".toByteArray())
                                putInt(16)
                                putShort(1.toShort())
                                putShort(2.toShort()) 
                                putInt(SAMPLE_RATE)
                                putInt(SAMPLE_RATE * 4) 
                                putShort(4.toShort()) 
                                putShort(16.toShort()) 
                                put("data".toByteArray())
                                putInt(-1)
                            }
                            output.write(header.array())

                            val dsp = dspFor(peer ?: "")
                            streamStarted = SystemClock.elapsedRealtime()
                            PacketLogger.log(PacketDirection.OUT, PacketType.AUDIO, "Streaming to $peer", device = peer)
                            audioBufferFlow.collect { raw ->
                                val buffer = dsp.process(raw)
                                try {
                                    output.write(buffer)
                                    output.flush()
                                    streamedBytes += buffer.size
                                } catch (e: Exception) {
                                    streamEnd = "write failed: ${e.message ?: e.javaClass.simpleName}"
                                    throw CancellationException("Client disconnected")
                                }
                            }
                        } catch (e: Exception) {
                            Log.d(TAG, "Streaming session ended: ${e.message}")
                        } finally {
                            if (streamStarted != 0L) {
                                PacketLogger.log(PacketDirection.IN, PacketType.AUDIO,
                                    "Stream to $peer ended after ${(SystemClock.elapsedRealtime() - streamStarted) / 1000} s, ${streamedBytes / 1024} KB sent ($streamEnd)", device = peer)
                            }
                            try { clientSocket.close() } catch (e: Exception) {}
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Streaming Server error: ${e.message}")
            } finally {
                Log.i(TAG, "Stream server stopped")
            }
        }
    }

    /**
     * Posts one SOAP action to a renderer and logs what came back: the HTTP status, how long it
     * took and the UPnP error if it sent one. Network errors are logged and rethrown; an HTTP
     * error status is only logged, as it always was.
     */
    private suspend fun dlnaSoap(dest: CastDestination, url: String, service: String, action: String, body: String): HttpResponse {
        val started = SystemClock.elapsedRealtime()
        try {
            val response = client.post(url) {
                header("SoapAction", "\"urn:schemas-upnp-org:service:$service:1#$action\"")
                contentType(ContentType.parse("text/xml; charset=utf-8"))
                setBody(body)
            }
            val ms = SystemClock.elapsedRealtime() - started
            val fault = if (response.status.isSuccess()) null else runCatching { Dlna.soapFault(response.bodyAsText()) }.getOrNull()
            PacketLogger.log(PacketDirection.OUT, PacketType.CONTROL,
                "DLNA $action -> ${response.status.value} in $ms ms${fault?.let { " ($it)" } ?: ""}", device = dest.host)
            return response
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            PacketLogger.log(PacketDirection.IN, PacketType.CONTROL,
                "DLNA $action failed after ${SystemClock.elapsedRealtime() - started} ms: ${e.message ?: e.javaClass.simpleName}", device = dest.host)
            throw e
        }
    }

    private fun soapEnvelope(service: String, action: String, args: String) =
        "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body>" +
            "<u:$action xmlns:u=\"urn:schemas-upnp-org:service:$service:1\">$args</u:$action></s:Body></s:Envelope>"

    /**
     * Asks the renderer what it is doing, a moment after Play and then every few seconds, and logs
     * every change. "Play was accepted" and "it is playing" are different facts, and renderers
     * that stall (paused at 0:00, stopped after a track) only show it here.
     */
    private suspend fun watchDlnaTransport(dest: CastDestination, controlUrl: String) {
        var last: String? = null
        var failures = 0
        delay(DLNA_FIRST_CHECK_MS)
        while (currentCoroutineContext().isActive) {
            try {
                val text = dlnaStateCheck(controlUrl)
                val state = Dlna.transportState(text) ?: "unknown"
                if (state != last) {
                    PacketLogger.log(PacketDirection.IN, PacketType.CONTROL,
                        "DLNA transport state: $state${last?.let { " (was $it)" } ?: ""}", device = dest.host)
                    last = state
                }
                failures = 0
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failures++
                if (failures == 1 || failures == DLNA_CHECK_GIVE_UP) {
                    PacketLogger.log(PacketDirection.IN, PacketType.CONTROL,
                        "DLNA state check failed ($failures in a row): ${e.message ?: e.javaClass.simpleName}", device = dest.host)
                }
                if (failures >= DLNA_CHECK_GIVE_UP) return
            }
            delay(DLNA_CHECK_EVERY_MS)
        }
    }

    private suspend fun dlnaStateCheck(controlUrl: String): String =
        client.post(controlUrl) {
            header("SoapAction", "\"urn:schemas-upnp-org:service:AVTransport:1#GetTransportInfo\"")
            contentType(ContentType.parse("text/xml; charset=utf-8"))
            setBody(soapEnvelope("AVTransport", "GetTransportInfo", "<InstanceID>0</InstanceID>"))
        }.bodyAsText()

    private suspend fun startDlnaSession(dest: CastDestination) {
        val (controlUrl, _) = getDlnaControlUrls(dest.extra)
        if (controlUrl == null) return
        val myIp = getLocalIpAddress() ?: return
        val streamUrl = "http://$myIp:$STREAM_PORT/stream.wav"

        try {
            if (configFor(dest).dlnaSkipInitialStop == true) {
                PacketLogger.log(PacketDirection.OUT, PacketType.CONTROL, "DLNA Stop skipped (setting from the list)", device = dest.host)
            } else {
                try {
                    dlnaSoap(dest, controlUrl, "AVTransport", "Stop", soapEnvelope("AVTransport", "Stop", "<InstanceID>0</InstanceID>"))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {}
            }

            val metadataXml = createDidlMetadata(streamUrl, _metadata.value)

            val setUriBody = """<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body><u:SetAVTransportURI xmlns:u="urn:schemas-upnp-org:service:AVTransport:1"><InstanceID>0</InstanceID><CurrentURI>${escapeXml(streamUrl)}</CurrentURI><CurrentURIMetaData>${escapeXml(metadataXml)}</CurrentURIMetaData></u:SetAVTransportURI></s:Body></s:Envelope>"""

            dlnaSoap(dest, controlUrl, "AVTransport", "SetAVTransportURI", setUriBody)

            val playBody = """<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body><u:Play xmlns:u="urn:schemas-upnp-org:service:AVTransport:1"><InstanceID>0</InstanceID><Speed>1</Speed></u:Play></s:Body></s:Envelope>"""

            dlnaSoap(dest, controlUrl, "AVTransport", "Play", playBody)

            _state.value = CastState.CASTING
            updateNotification()
            watchDlnaTransport(dest, controlUrl)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "DLNA session failed for ${dest.name}: ${e.message}")
            PacketLogger.log(PacketDirection.IN, PacketType.HANDSHAKE, "DLNA session failed: ${e.message ?: e.javaClass.simpleName}", device = dest.host)
            _state.value = CastState.ERROR
        }
    }

    /**
     * Google Cast via the CastV2 protocol: launches the Default Media Receiver and
     * has it play the live WAV stream from our HTTP server. Volume and play/pause
     * changes made on the device (Home app, speaker buttons) are reflected back.
     */
    private suspend fun startGoogleCastSession(dest: CastDestination) = withContext(Dispatchers.IO) {
        val myIp = getLocalIpAddress() ?: run {
            _state.value = CastState.ERROR
            return@withContext
        }
        val streamUrl = "http://$myIp:$STREAM_PORT/stream.wav"
        var failures = 0
        while (isActive) {
            val ended = CompletableDeferred<String>()
            val client = CastClient(dest.host, if (dest.port > 0) dest.port else 8009, object : CastListener {
                override fun onVolume(level: Double, muted: Boolean) {
                    reflectReceiverVolume(if (muted) 0 else (level * 100).toInt())
                }
                override fun onRemoteCommand(command: String) = dispatchRemoteCommand(command)
                override fun onDisconnected(reason: String) { ended.complete(reason) }
            })
            try {
                _state.value = CastState.CONNECTING
                client.connect()
                // A custom receiver (cast-receiver/) if the user registered one, else Google's default.
                client.launch(sharedPreferences.getString(KEY_CAST_RECEIVER_APP_ID, null)
                    ?.trim()?.uppercase()?.takeIf { it.matches(Regex("[0-9A-F]{8}")) } ?: CastClient.DEFAULT_MEDIA_RECEIVER)
                client.load(streamUrl, "audio/wav", castMetadata(_metadata.value))
                PacketLogger.log(PacketDirection.OUT, PacketType.HANDSHAKE, "Google Cast: ${dest.name} playing $streamUrl", device = dest.host)
            } catch (e: CancellationException) {
                client.close()
                throw e
            } catch (e: Exception) {
                client.close()
                Log.e(TAG, "Google Cast session failed for ${dest.name}: ${e.message}")
                PacketLogger.log(PacketDirection.IN, PacketType.HANDSHAKE, "Google Cast ${dest.name} failed: ${e.message ?: e.javaClass.simpleName}", device = dest.host)
                if (++failures >= 3) {
                    _state.value = CastState.ERROR
                    return@withContext
                }
                delay(RECONNECT_INITIAL_BACKOFF * 2.0.pow(failures.toDouble()).toLong())
                continue
            }
            failures = 0
            castClients[dest.host] = client
            lastSentMetadata.remove(dest.host)
            _state.value = CastState.CASTING
            updateNotification()
            try {
                val reason = ended.await()
                Log.w(TAG, "Google Cast ${dest.name} ended: $reason")
                PacketLogger.log(PacketDirection.IN, PacketType.HANDSHAKE, "Google Cast ${dest.name} ended: $reason", device = dest.host)
                if (reason == "receiver app stopped" || reason == "receiver app closed") {
                    // The user switched the device to something else - don't fight them for it.
                    _state.value = CastState.ERROR
                    return@withContext
                }
            } finally {
                castClients.remove(dest.host, client)
                withContext(NonCancellable) {
                    client.stop()
                    client.close()
                }
            }
            delay(RECONNECT_INITIAL_BACKOFF * 2)
        }
    }

    private fun castMetadata(metadata: TrackMetadata?): CastMetadata {
        val myIp = getLocalIpAddress()
        val art = currentArtworkBytes
        val imageUrl = when {
            art != null && myIp != null -> artworkUrl(myIp, art)
            else -> metadata?.artworkUrl?.takeIf { it.startsWith("http") }
        }
        return CastMetadata(metadata?.title, metadata?.artist, metadata?.album, imageUrl)
    }

    /**
     * AirPlay 1 (RAOP) and AirPlay 2 sessions: connects (prompting for a PIN or
     * password when the receiver asks), then streams the capture resampled to
     * 44.1 kHz until stopped, reconnecting if the receiver drops us.
     */
    private suspend fun startAirPlaySession(dest: CastDestination, airplay2: Boolean) = withContext(Dispatchers.IO) {
        val txt = ExtraFields.parse(dest.extra)
        var failures = 0
        while (isActive) {
            val ended = CompletableDeferred<String>()
            val listener = object : AirPlaySessionListener {
                override fun onRemoteVolume(db: Double) = reflectReceiverVolume(AirPlayVolume.dbToPercent(db))
                override fun onRemoteCommand(command: String) = dispatchRemoteCommand(command)
                override fun onDisconnected(reason: String) { ended.complete(reason) }
            }
            _state.value = CastState.CONNECTING
            val streamer = try {
                connectAirPlay(dest, airplay2, txt, listener)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val label = if (airplay2) "AirPlay 2" else "AirPlay"
                Log.e(TAG, "$label session failed for ${dest.name}: ${e.message}")
                PacketLogger.log(PacketDirection.IN, PacketType.HANDSHAKE, "$label ${dest.name} failed: ${e.message ?: e.javaClass.simpleName}", device = dest.host)
                if (e is AirPlayBusyException || e is AirPlayAuthRequiredException || ++failures >= 3) {
                    _state.value = CastState.ERROR
                    return@withContext
                }
                delay(RECONNECT_INITIAL_BACKOFF * 2.0.pow(failures.toDouble()).toLong())
                continue
            }
            if (streamer == null) { // the user dismissed the PIN/password prompt
                _state.value = CastState.ERROR
                return@withContext
            }
            failures = 0
            streamer.extraDelayMs = _activeDestinations.value.find { it.host == dest.host }?.delayMs ?: dest.delayMs
            airplayStreamers[dest.host] = streamer
            lastSentMetadata.remove(dest.host)
            lastSentArtwork.remove(dest.host)
            PacketLogger.log(PacketDirection.OUT, PacketType.HANDSHAKE, "${dest.name}: streaming (${streamer.javaClass.simpleName})", device = dest.host)
            _state.value = CastState.CASTING
            updateNotification()
            _metadata.value?.let { pushAirPlayMetadata(dest.host, streamer, it) }

            val resampler = AudioResampler(channels = 2) // 48 kHz capture -> 44.1 kHz AirPlay
            try {
                val reason = coroutineScope {
                    val feeder = launch {
                        val dsp = dspFor(dest.host)
                        audioBufferFlow.collect { chunk -> streamer.writePcm(resampler.resample(dsp.process(chunk))) }
                    }
                    // "Streaming" alone doesn't say whether the receiver is playing: log what it
                    // has asked for (timing requests, resends) once it has had time to start.
                    val health = launch {
                        var elapsed = 0L
                        for (at in longArrayOf(5_000, 30_000)) {
                            delay(at - elapsed); elapsed = at
                            PacketLogger.log(PacketDirection.OUT, PacketType.STATS, "${dest.name} after ${at / 1000}s: ${streamer.statsSummary()}", device = dest.host)
                        }
                    }
                    val r = ended.await()
                    feeder.cancel()
                    health.cancel()
                    r
                }
                Log.w(TAG, "AirPlay ${dest.name} dropped: $reason (${streamer.statsSummary()})")
                PacketLogger.log(PacketDirection.IN, PacketType.HANDSHAKE, "${dest.name} dropped the session: $reason - reconnecting", device = dest.host)
            } finally {
                airplayStreamers.remove(dest.host, streamer)
                withContext(NonCancellable) {
                    streamer.teardown()
                    streamer.close()
                }
            }
            delay(RECONNECT_INITIAL_BACKOFF * 2)
        }
    }

    /** Returns a streaming session, or null if the user cancelled a PIN/password prompt. */
    private suspend fun connectAirPlay(
        dest: CastDestination,
        airplay2: Boolean,
        txt: Map<String, String>,
        listener: AirPlaySessionListener
    ): AirPlayStreamer? {
        val volumeDb = AirPlayVolume.percentToDb(receiverVolumePercent())
        val identity = airPlayIdentity
        var password = securePreferences.getString(KEY_AIRPLAY_PASSWORD_PREFIX + dest.host, null)
        var pin: String? = null
        val pairingKey = KEY_HAP_PAIRING_PREFIX + (txt["id"] ?: dest.host)

        repeat(4) {
            try {
                if (airplay2) {
                    val client = AirPlay2Client(
                        host = dest.host,
                        port = if (dest.port > 0) dest.port else 7000,
                        identity = identity,
                        txt = txt,
                        credentials = HapCredentials.deserialize(securePreferences.getString(pairingKey, null)),
                        pin = pin,
                        password = password,
                        initialVolumeDb = volumeDb,
                        ptpMaster = ptpMaster,
                        listener = listener,
                        onPaired = { creds -> securePreferences.edit().putString(pairingKey, creds.serialize()).apply() },
                        onCredentialsRejected = { securePreferences.edit().remove(pairingKey).apply() }
                    )
                    try {
                        client.connect()
                        return client
                    } catch (e: AirPlayTimingUnsupportedException) {
                        // e.g. shairport-sync in AirPlay 2 mode, which needs PTP (privileged ports
                        // on Android). Every AirPlay 2 receiver also speaks AirPlay 1 on the same port.
                        Log.i(TAG, "${dest.name}: ${e.message}; falling back to AirPlay 1")
                        PacketLogger.log(PacketDirection.IN, PacketType.HANDSHAKE, "${dest.name}: AirPlay 2 timing unsupported, using AirPlay 1", device = dest.host)
                        val raop = RaopClient(
                            host = dest.host,
                            port = if (dest.port > 0) dest.port else 7000,
                            identity = identity,
                            txt = mapOf("md" to "0,1,2", "et" to "0,1", "cn" to "0,1"),
                            password = password,
                            initialVolumeDb = volumeDb,
                            listener = listener
                        )
                        raop.connect()
                        return raop
                    }
                } else {
                    val client = RaopClient(
                        host = dest.host,
                        port = dest.port,
                        identity = identity,
                        txt = txt,
                        receiverMac = txt["id"],
                        password = password,
                        legacyPaired = securePreferences.getBoolean(KEY_RAOP_LEGACY_PREFIX + dest.host, false),
                        initialVolumeDb = volumeDb,
                        listener = listener
                    )
                    client.connect()
                    return client
                }
            } catch (e: AirPlayAuthRequiredException) {
                Log.i(TAG, "${dest.name} needs ${e.kind}: ${e.message}")
                if (e.kind == AirPlayAuthRequiredException.Kind.PIN && !airplay2) {
                    securePreferences.edit().remove(KEY_RAOP_LEGACY_PREFIX + dest.host).apply()
                    try {
                        RaopClient(dest.host, dest.port, identity).requestPinDisplay()
                    } catch (e2: Exception) {
                        Log.w(TAG, "pair-pin-start failed: ${e2.message}")
                    }
                }
                val secret = requestSecret(dest, e.kind) ?: return null
                when (e.kind) {
                    AirPlayAuthRequiredException.Kind.PASSWORD -> {
                        password = secret
                        securePreferences.edit().putString(KEY_AIRPLAY_PASSWORD_PREFIX + dest.host, secret).apply()
                    }
                    AirPlayAuthRequiredException.Kind.PIN -> if (airplay2) {
                        pin = secret
                    } else {
                        RaopClient(dest.host, dest.port, identity).pairWithPin(secret)
                        securePreferences.edit().putBoolean(KEY_RAOP_LEGACY_PREFIX + dest.host, true).apply()
                    }
                }
            }
        }
        throw AirPlayAuthRequiredException(AirPlayAuthRequiredException.Kind.PASSWORD, dest.host, "authentication kept failing")
    }

    /** Shows the PIN/password dialog and waits for the user's answer (null = cancelled). */
    private suspend fun requestSecret(dest: CastDestination, kind: AirPlayAuthRequiredException.Kind): String? =
        pairingPromptMutex.withLock {
            val deferred = CompletableDeferred<String?>()
            activePinDeferred = deferred
            _pairingPinRequest.value = PairingRequest(dest.host, dest.name, kind)
            try {
                withTimeoutOrNull(PAIRING_PROMPT_TIMEOUT_MS) { deferred.await() }?.takeIf { it.isNotEmpty() }
            } finally {
                _pairingPinRequest.value = null
                activePinDeferred = null
            }
        }

    private fun pushAirPlayMetadata(host: String, streamer: AirPlayStreamer, metadata: TrackMetadata) {
        val key = "${metadata.title}|${metadata.artist}|${metadata.album}"
        val art = currentArtworkBytes
        val artHash = art?.contentHashCode() ?: 0
        if (lastSentMetadata[host] != key) {
            lastSentMetadata[host] = key
            streamer.setMetadata(metadata.title, metadata.artist, metadata.album, metadata.durationMs)
            lastSentArtwork.remove(host) // receivers tie artwork to the current item
        }
        if (art != null && art.isNotEmpty() && lastSentArtwork[host] != artHash) {
            lastSentArtwork[host] = artHash
            streamer.setArtwork(art, if (art.size > 3 && art[0] == 0x89.toByte() && art[1] == 'P'.code.toByte()) "image/png" else "image/jpeg")
        }
        val duration = metadata.durationMs
        val position = metadata.positionMs
        if (duration != null && position != null && duration > 0) streamer.setProgress(position, duration)
    }

    /** Maps remote-control command names (DACP, AirPlay 2 events, Cast) to the phone's player. */
    private fun dispatchRemoteCommand(command: String) {
        val cmd = when (command.lowercase(Locale.US)) {
            "play", "playresume" -> MediaCommand.PLAY
            "pause" -> MediaCommand.PAUSE
            "playpause", "toggleplaypause", "toggle" -> MediaCommand.TOGGLE
            "nextitem", "nexttrack", "next" -> MediaCommand.NEXT
            "previtem", "previoustrack", "previous" -> MediaCommand.PREVIOUS
            // A receiver's "stop" (Music Assistant sends it for pause on a live input) must not
            // stop() the phone's music app, which drops its queue: pause it instead.
            "stop" -> MediaCommand.PAUSE
            else -> MediaCommand.entries.find { it.name.equals(command, ignoreCase = true) }
                ?.let { if (it == MediaCommand.STOP) MediaCommand.PAUSE else it }
        } ?: return
        PacketLogger.log(PacketDirection.IN, PacketType.CONTROL, "Remote command from receiver: $command")
        scope.launch { _controlCommands.emit(cmd) }
    }

    private fun startDacpServer() {
        if (dacpServer != null) return
        val server = DacpServer(activeRemote) { cmd ->
            when (cmd) {
                DacpServer.Command.Play -> dispatchRemoteCommand("play")
                DacpServer.Command.Pause -> dispatchRemoteCommand("pause")
                DacpServer.Command.PlayPause -> dispatchRemoteCommand("playpause")
                DacpServer.Command.Stop -> dispatchRemoteCommand("stop")
                DacpServer.Command.Next -> dispatchRemoteCommand("nextitem")
                DacpServer.Command.Previous -> dispatchRemoteCommand("previtem")
                DacpServer.Command.VolumeUp -> adjustReceiverVolumeSteps(+1)
                DacpServer.Command.VolumeDown -> adjustReceiverVolumeSteps(-1)
                DacpServer.Command.MuteToggle -> toggleReceiverMute()
                is DacpServer.Command.SetVolume -> {
                    val percent = if (cmd.isPercent) cmd.value.toInt() else AirPlayVolume.dbToPercent(cmd.value)
                    setReceiverVolumePercent(percent.coerceIn(0, 100))
                }
                DacpServer.Command.ShuffleToggle, DacpServer.Command.RepeatAdvance -> {}
            }
        }
        val port = try { server.start() } catch (e: Exception) {
            Log.w(TAG, "DACP server failed to start: ${e.message}")
            return
        }
        dacpServer = server
        try {
            val nsd = getSystemService(NSD_SERVICE) as NsdManager
            val info = NsdServiceInfo().apply {
                serviceName = DacpServer.serviceName(dacpId)
                serviceType = DacpServer.SERVICE_TYPE
                setPort(port)
                DacpServer.txtRecords(dacpId).forEach { (k, v) -> setAttribute(k, v) }
            }
            val registration = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(si: NsdServiceInfo) { Log.d(TAG, "DACP advertised as ${si.serviceName}") }
                override fun onRegistrationFailed(si: NsdServiceInfo, errorCode: Int) { Log.w(TAG, "DACP registration failed: $errorCode") }
                override fun onServiceUnregistered(si: NsdServiceInfo) {}
                override fun onUnregistrationFailed(si: NsdServiceInfo, errorCode: Int) {}
            }
            nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, registration)
            dacpRegistration = registration
        } catch (e: Exception) {
            Log.w(TAG, "DACP mDNS registration failed: ${e.message}")
        }
    }

    private fun stopDacpServer() {
        dacpRegistration?.let { reg ->
            try { (getSystemService(NSD_SERVICE) as NsdManager).unregisterService(reg) } catch (_: Exception) {}
        }
        dacpRegistration = null
        dacpServer?.stop()
        dacpServer = null
    }

    /**
     * "Casting" to a Sendspin server's input: this device offers its audio as a source@v1
     * stream; the server (e.g. Music Assistant) decides when to pull it.
     */
    private suspend fun startSendspinSourceSession() {
        val hub = SendspinHub.get(this)
        hub.setSourceSignal(true)
        _state.value = CastState.CASTING
        updateNotification()
        try {
            coroutineScope {
                launch { hub.status.map { it.sourceStreaming to it.serverName }.distinctUntilChanged().collect { updateNotification() } }
                _audioBufferFlow.collect { hub.pushSourceFrame(it) }
            }
        } finally {
            hub.setSourceSignal(false)
        }
    }

    /**
     * VBAN: plain UDP to the receiver, no handshake, so there is nothing to tear down and
     * no volume or metadata channel. The stream name must match the receiver's incoming
     * stream (usually "Stream1").
     */
    private suspend fun startVbanSession(dest: CastDestination) = withContext(Dispatchers.IO) {
        val streamName = VbanProtocol.sanitizeStreamName(ExtraFields.get(dest.extra, VbanProtocol.EXTRA_STREAM))
        val port = dest.port.takeIf { it in 1..65535 } ?: VbanProtocol.DEFAULT_PORT
        try {
            VbanStreamer(InetAddress.getByName(dest.host), port, streamName, PcmFormat.SAMPLE_RATE, PcmFormat.CHANNELS).use { streamer ->
                _state.value = CastState.CASTING
                updateNotification()
                PacketLogger.log(PacketDirection.OUT, PacketType.HANDSHAKE,
                    "VBAN stream '$streamName' to ${dest.name} (${dest.host}:$port), ${PcmFormat.SAMPLE_RATE} Hz stereo 16-bit PCM", device = dest.host)
                val dsp = dspFor(dest.host)
                audioBufferFlow.collect { streamer.send(dsp.process(it)) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "VBAN session failed for ${dest.name}: ${e.message}")
            PacketLogger.log(PacketDirection.OUT, PacketType.AUDIO, "VBAN to ${dest.name} failed: ${e.message}", device = dest.host)
            _state.value = CastState.ERROR
        }
    }

    private suspend fun startSnapcastSession(dest: CastDestination) = withContext(Dispatchers.IO) {
        var streamId: String? = null
        var rpcSocket: Socket? = null
        var audioSocket: Socket? = null
        var previousGroupStreams: Map<String, String>? = null // groupId → previous streamId
        var rpcOut: java.io.OutputStream? = null
        var rpcIn: java.io.BufferedReader? = null
        var rpcSeq = 0

        fun nextId() = ++rpcSeq

        suspend fun rpcCall(method: String, params: JSONObject? = null): JSONObject {
            val reqId = nextId()
            val req = JSONObject().apply {
                put("id", reqId)
                put("jsonrpc", "2.0")
                put("method", method)
                if (params != null) put("params", params)
            }.toString() + "\n"
            rpcOut!!.write(req.toByteArray())
            rpcOut!!.flush()
            // Read lines until we get a response matching our request ID
            // (snapserver sends async notifications on the same socket)
            while (true) {
                val line = rpcIn!!.readLine() ?: throw Exception("No response from snapserver")
                val json = JSONObject(line)
                // Match by request ID. Snapserver sends:
                // - responses with "id" matching our request
                // - error responses sometimes with "id": null
                // - async notifications with "method" (no "id")
                val respId = json.opt("id")
                if (respId is Int && respId == reqId) {
                    return json
                }
                // Accept null-id error responses as ours (they follow our request)
                if (json.has("error") && (respId == null || respId == JSONObject.NULL)) {
                    return json
                }
                Log.d(TAG, "Snapcast: skipped message: ${line.take(100)}")
            }
        }

        try {
            _state.value = CastState.CONNECTING

            // 1. Connect to Snapcast JSON-RPC control API (discovered via _snapcast-ctrl._tcp)
            rpcSocket = Socket()
            rpcSocket.connect(java.net.InetSocketAddress(dest.host, dest.port), 5000)
            rpcSocket.tcpNoDelay = true
            rpcOut = rpcSocket.getOutputStream()
            rpcIn = rpcSocket.getInputStream().bufferedReader()

            // 2. Create a TCP source stream
            // Request an explicit port (starting at 4953) so the URI includes it.
            // Retry with incremented port and name suffix on collision.
            val baseName = android.os.Build.MODEL ?: "Android"
            var audioPort = 4953
            var nameAttempt = 0
            var portAttempt = 0

            while (true) {
                val name = if (nameAttempt == 0) baseName else "$baseName (${nameAttempt + 1})"
                val port = audioPort + portAttempt

                val resp = rpcCall("Stream.AddStream", JSONObject().apply {
                    put("streamUri", "tcp://0.0.0.0:$port?name=$name&sampleformat=48000:16:2&mode=server")
                })

                if (!resp.has("error")) {
                    streamId = resp.getJSONObject("result").optString("id", name)
                    audioPort = port
                    break
                }

                val errData = resp.optJSONObject("error")?.optString("data", "") ?: ""
                if (errData.contains("already exists", ignoreCase = true)) {
                    nameAttempt++
                    Log.d(TAG, "Snapcast: name '$name' taken, trying next name")
                } else if (errData.contains("Address already in use", ignoreCase = true) || errData.contains("bind", ignoreCase = true)) {
                    portAttempt++
                    Log.d(TAG, "Snapcast: port $port in use, trying next port")
                } else {
                    nameAttempt++
                    portAttempt++
                    Log.d(TAG, "Snapcast: '$name' on port $port failed ($errData), trying next")
                }

                if (nameAttempt >= 5 || portAttempt >= 5) {
                    throw Exception("Snapcast: failed to create stream: $errData")
                }
            }

            Log.d(TAG, "Snapcast stream '$streamId' on port $audioPort")

            // Give snapserver time to bind the TCP source port
            delay(500)

            // 4. Connect to the TCP audio source port
            audioSocket = Socket()
            audioSocket.connect(java.net.InetSocketAddress(dest.host, audioPort), 5000)
            audioSocket.tcpNoDelay = true
            val audioOut = audioSocket.getOutputStream()

            _state.value = CastState.CASTING
            updateNotification()
            Log.d(TAG, "Snapcast streaming to ${dest.host}:$audioPort (stream: $streamId)")

            // 4. Save current group→stream assignments, then assign all groups to our stream
            try {
                val status = rpcCall("Server.GetStatus")
                val groups = status.getJSONObject("result")
                    .getJSONObject("server")
                    .getJSONArray("groups")

                val saved = mutableMapOf<String, String>()
                for (i in 0 until groups.length()) {
                    val group = groups.getJSONObject(i)
                    val groupId = group.getString("id")
                    saved[groupId] = group.getString("stream_id")

                    rpcCall("Group.SetStream", JSONObject().apply {
                        put("id", groupId)
                        put("stream_id", streamId)
                    })
                }
                previousGroupStreams = saved
                Log.d(TAG, "Snapcast: assigned ${groups.length()} group(s), saved previous assignments")
            } catch (e: Exception) {
                Log.w(TAG, "Snapcast: failed to assign groups: ${e.message}")
            }

            // 5. Stream audio
            try {
                val dsp = dspFor(dest.host)
                audioBufferFlow.collect { raw ->
                    audioOut.write(dsp.process(raw))
                }
            } finally {
                try { audioSocket.close() } catch (_: Exception) {}
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Snapcast session failed for ${dest.name}: ${e.message}")
            _state.value = CastState.ERROR
        } finally {
            // 6. Restore previous group assignments and remove our stream
            if (rpcSocket != null && !rpcSocket.isClosed) {
                try {
                    // Restore groups to their previous streams
                    previousGroupStreams?.forEach { (groupId, prevStreamId) ->
                        rpcCall("Group.SetStream", JSONObject().apply {
                            put("id", groupId)
                            put("stream_id", prevStreamId)
                        })
                    }
                    if (previousGroupStreams != null) {
                        Log.d(TAG, "Snapcast: restored previous group assignments")
                    }

                    // Remove our dynamic stream
                    if (streamId != null) {
                        rpcCall("Stream.RemoveStream", JSONObject().apply { put("id", streamId) })
                        Log.d(TAG, "Snapcast stream '$streamId' removed")
                    }
                } catch (_: Exception) {}
            }
            try { rpcSocket?.close() } catch (_: Exception) {}
            try { audioSocket?.close() } catch (_: Exception) {}
        }
    }

    private suspend fun startAudioSession(dest: CastDestination) {
        var sentFramesCount = 0L
        var reconnectAttempts = 0
        var connectedAt = 0L

        while (currentCoroutineContext().isActive) {
            try {
                client.webSocket(host = dest.host, port = dest.port, path = "/audio") audioSocket@{
                    reconnectAttempts = 0
                    connectedAt = SystemClock.elapsedRealtime()
                    PacketLogger.log(PacketDirection.OUT, PacketType.HANDSHAKE, "Audio socket connected to ${dest.name} (${dest.host}:${dest.port})", device = dest.host)

                    if (dest.platform != "AriaCast") {
                        val handshakeFrame = try {
                            withTimeout(3000L) { incoming.receive() }
                        } catch (e: Exception) {
                            Log.w(TAG, "Audio handshake timed out for ${dest.host}: ${e.message}")
                            PacketLogger.log(PacketDirection.IN, PacketType.HANDSHAKE, "Handshake timed out for ${dest.name}: ${e.message}", device = dest.host)
                            return@audioSocket
                        }

                        if (handshakeFrame !is Frame.Text) {
                            PacketLogger.log(PacketDirection.IN, PacketType.HANDSHAKE, "Unexpected handshake frame type from ${dest.name}", device = dest.host)
                            return@audioSocket
                        }
                        // The receiver's own words (sample rate, frame size) say what it expects of us.
                        PacketLogger.log(PacketDirection.IN, PacketType.HANDSHAKE, "Receiver handshake: ${handshakeFrame.readText().take(200)}", device = dest.host)
                    }

                    _state.value = CastState.CASTING
                    updateNotification()

                    val delayQueue = java.util.LinkedList<ByteArray>()
                    
                    val dsp = dspFor(dest.host)
                    audioBufferFlow.collect { raw: ByteArray ->
                        delayQueue.add(dsp.process(raw))
                        
                        val currentDelay = _activeDestinations.value.find { it.host == dest.host }?.delayMs ?: 0
                        val requiredFrames = currentDelay / 20 
                        
                        var sendCount = 0
                        while (delayQueue.size > requiredFrames && sendCount < 2) {
                            val frame = delayQueue.removeFirst()
                            sendAudioFrame(this@audioSocket, frame)
                            sentFramesCount++
                            sendCount++
                            
                            if (delayQueue.size == requiredFrames) break
                        }
                        
                        val now = System.currentTimeMillis()
                        if (now - lastBitrateTime >= 1000) {
                            val delta = sentFramesCount - lastSentFramesForBitrate
                            val bps = delta * FRAME_SIZE * 8
                            currentBitrateString = "${bps / 1000} kbps"
                            lastBitrateTime = now
                            lastSentFramesForBitrate = sentFramesCount
                        }
                        _stats.value = _stats.value.copy(sentFrames = sentFramesCount)
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.e(TAG, "Audio WS connection to ${dest.host}:${dest.port} failed: ${e.message}", e)
                val upFor = if (connectedAt != 0L) " after ${(SystemClock.elapsedRealtime() - connectedAt) / 1000} s, $sentFramesCount frames sent" else ""
                connectedAt = 0L
                PacketLogger.log(PacketDirection.IN, PacketType.HANDSHAKE, "Audio connection to ${dest.name} failed$upFor: ${e.message ?: e.javaClass.simpleName}", device = dest.host)
                reconnectAttempts++
                val delayTime = (RECONNECT_INITIAL_BACKOFF * 2.0.pow(reconnectAttempts.toDouble().coerceAtMost(5.0))).toLong()
                PacketLogger.log(PacketDirection.OUT, PacketType.HANDSHAKE, "Reconnecting to ${dest.name} in $delayTime ms (attempt $reconnectAttempts)", device = dest.host)
                delay(delayTime)
            }
        }
    }

    private fun sendAudioFrame(session: DefaultClientWebSocketSession, buffer: ByteArray) {
        val sent = session.outgoing.trySendBlocking(Frame.Binary(true, buffer))
        if (sent.isSuccess) {
            PacketLogger.log(PacketDirection.OUT, PacketType.AUDIO, "Audio frame sent", buffer.size)
        } else {
            _stats.value = _stats.value.copy(droppedFrames = _stats.value.droppedFrames + 1)
            Log.w(TAG, "Audio frame send failed (dropped)")
            PacketLogger.log(PacketDirection.OUT, PacketType.AUDIO, "Audio frame dropped (send failed)", buffer.size)
        }
    }

    private suspend fun startVideoSession(dest: CastDestination) {
        var reconnectAttempts = 0
        while (currentCoroutineContext().isActive) {
            try {
                client.webSocket(host = dest.host, port = dest.port, path = "/video") videoSocket@{
                    setupVideoCodec()
                    val bufferInfo = MediaCodec.BufferInfo()
                    while (isActive) {
                        val outputBufferId = videoCodec?.dequeueOutputBuffer(bufferInfo, 10000L) ?: -1
                        if (outputBufferId >= 0) {
                            val outputBuffer = videoCodec?.getOutputBuffer(outputBufferId)
                            if (outputBuffer != null) {
                                val outData = ByteArray(bufferInfo.size)
                                outputBuffer.get(outData)
                                outgoing.trySendBlocking(Frame.Binary(true, outData))
                            }
                            videoCodec?.releaseOutputBuffer(outputBufferId, false)
                        }
                    }
                    releaseVideoCodec()
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                releaseVideoCodec()
                reconnectAttempts++
                delay((RECONNECT_INITIAL_BACKOFF * 2.0.pow(reconnectAttempts.toDouble().coerceAtMost(5.0))).toLong())
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun setupVideoCodec() {
        try {
            val windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
            val metrics = DisplayMetrics()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val windowMetrics = windowManager.currentWindowMetrics
                metrics.densityDpi = windowMetrics.bounds.width()
            } else {
                windowManager.defaultDisplay.getRealMetrics(metrics)
            }
            
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, VIDEO_WIDTH, VIDEO_HEIGHT)
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            format.setInteger(MediaFormat.KEY_BIT_RATE, VIDEO_BITRATE)
            format.setInteger(MediaFormat.KEY_FRAME_RATE, VIDEO_FPS)
            format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, VIDEO_IFRAME_INTERVAL)

            videoCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            videoCodec?.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = videoCodec?.createInputSurface()
            videoCodec?.start()

            virtualDisplay = mediaProjection?.createVirtualDisplay(
                "AriaCastVideo", VIDEO_WIDTH, VIDEO_HEIGHT, metrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null
            )
        } catch (e: Exception) {}
    }

    private fun releaseVideoCodec() {
        virtualDisplay?.release()
        virtualDisplay = null
        try { videoCodec?.stop(); videoCodec?.release() } catch (e: Exception) {}
        videoCodec = null
    }

    private val _volumePercent = MutableStateFlow(50)
    /** Receiver volume 0-100, shared by every receiver in the session. */
    val volumePercent: StateFlow<Int> = _volumePercent.asStateFlow()

    private val _artwork = MutableStateFlow<ByteArray?>(null)
    /** Artwork of what this device is playing (from the media notification). */
    val artwork: StateFlow<ByteArray?> = _artwork.asStateFlow()

    /** Sets the receiver volume from the UI (0-100). */
    fun setVolume(percent: Int) {
        val p = percent.coerceIn(0, 100)
        volumeProvider?.currentVolume = percentToSteps(p)
        setReceiverVolumePercent(p)
    }

    /** Play/pause/next/previous for the app playing on this device, from AriaCast's own UI. */
    fun sendMediaCommand(command: MediaCommand) {
        scope.launch { _controlCommands.emit(command) }
    }

    /** Volume up/down from plugins/UI: one step on every receiver. */
    fun sendVolumeCommand(direction: String) {
        adjustReceiverVolumeSteps(if (direction == "up") +1 else -1)
    }

    /** Current receiver volume 0-100 (shared by every receiver in the session). */
    private fun receiverVolumePercent(): Int =
        sharedPreferences.getInt(KEY_RECEIVER_VOLUME, DEFAULT_RECEIVER_VOLUME).coerceIn(0, 100)

    private fun stepsToPercent(steps: Int) = (steps * 100 + VOLUME_STEPS / 2) / VOLUME_STEPS
    private fun percentToSteps(percent: Int) = (percent * VOLUME_STEPS + 50) / 100

    private fun adjustReceiverVolumeSteps(delta: Int) {
        val steps = (percentToSteps(receiverVolumePercent()) + delta).coerceIn(0, VOLUME_STEPS)
        volumeProvider?.currentVolume = steps
        setReceiverVolumePercent(stepsToPercent(steps))
    }

    private fun toggleReceiverMute() {
        val current = receiverVolumePercent()
        if (current > 0) {
            volumeBeforeMute = current
            setReceiverVolumePercent(0)
        } else {
            setReceiverVolumePercent(if (volumeBeforeMute > 0) volumeBeforeMute else DEFAULT_RECEIVER_VOLUME)
        }
        volumeProvider?.currentVolume = percentToSteps(receiverVolumePercent())
    }

    /**
     * Sets every receiver to [percent] (0 = mute). AirPlay maps it linearly onto
     * -30..0 dB like iTunes does, Google Cast takes 0..1, DLNA and AriaCast 0..100.
     */
    private fun setReceiverVolumePercent(percent: Int) {
        val p = percent.coerceIn(0, 100)
        sharedPreferences.edit().putInt(KEY_RECEIVER_VOLUME, p).apply()
        _volumePercent.value = p
        CastRouteState.setVolume(percentToSteps(p))
        val dB = AirPlayVolume.percentToDb(p)
        Log.d(TAG, "Setting receiver volume to $p% ($dB dB)")
        scope.launch {
            PacketLogger.log(PacketDirection.OUT, PacketType.CONTROL, "Volume set to $p%")
            val airplay = synchronized(airplayStreamers) { airplayStreamers.toMap() }
            airplay.forEach { (host, streamer) ->
                try { streamer.setVolume(dB) } catch (e: Exception) { logVolumeFailure(host, "AirPlay", p, e) }
            }

            val casts = synchronized(castClients) { castClients.toMap() }
            casts.forEach { (host, c) ->
                try {
                    if (p == 0) c.setMuted(true) else { if (c.muted) c.setMuted(false); c.setVolume(p / 100.0) }
                } catch (e: Exception) { logVolumeFailure(host, "Google Cast", p, e) }
            }

            val controlSnapshot = synchronized(controlSessions) { controlSessions.values.toList() }
            controlSnapshot.forEach { session ->
                try {
                    session.send(Frame.Text(JSONObject().apply {
                        put("command", "volume_set")
                        put("level", p)
                    }.toString()))
                } catch (_: Exception) {}
            }

            _activeDestinations.value.filter { it.platform == "DLNA" }.forEach { dest ->
                val (_, rcUrl) = getDlnaControlUrls(dest.extra)
                if (rcUrl != null) setDlnaVolume(dest.host, rcUrl, p)
            }
        }
    }

    /**
     * A receiver changed its own volume (its remote, buttons, Home app): mirror it
     * on the phone's volume slider without echoing it back to that receiver.
     */
    private fun reflectReceiverVolume(percent: Int) {
        val p = percent.coerceIn(0, 100)
        if (p == receiverVolumePercent()) return
        sharedPreferences.edit().putInt(KEY_RECEIVER_VOLUME, p).apply()
        _volumePercent.value = p
        volumeProvider?.currentVolume = percentToSteps(p)
        CastRouteState.setVolume(percentToSteps(p))
        PacketLogger.log(PacketDirection.IN, PacketType.CONTROL, "Receiver volume changed to $p%")
    }

    private fun logVolumeFailure(host: String, protocol: String, percent: Int, e: Exception) {
        PacketLogger.log(PacketDirection.OUT, PacketType.CONTROL,
            "$protocol volume $percent% failed: ${e.message ?: e.javaClass.simpleName}", device = host)
    }

    private suspend fun setDlnaVolume(host: String, rcUrl: String, percent: Int) {
        try {
            val body = """<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body><u:SetVolume xmlns:u="urn:schemas-upnp-org:service:RenderingControl:1"><InstanceID>0</InstanceID><Channel>Master</Channel><DesiredVolume>$percent</DesiredVolume></u:SetVolume></s:Body></s:Envelope>"""
            val response = client.post(rcUrl) {
                header("SoapAction", "\"urn:schemas-upnp-org:service:RenderingControl:1#SetVolume\"")
                contentType(ContentType.parse("text/xml; charset=utf-8"))
                setBody(body)
            }
            if (!response.status.isSuccess()) {
                PacketLogger.log(PacketDirection.OUT, PacketType.CONTROL,
                    "DLNA SetVolume($percent) -> ${response.status.value}${runCatching { Dlna.soapFault(response.bodyAsText()) }.getOrNull()?.let { " ($it)" } ?: ""}", device = host)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            PacketLogger.log(PacketDirection.OUT, PacketType.CONTROL, "DLNA SetVolume($percent) failed: ${e.message ?: e.javaClass.simpleName}", device = host)
        }
    }

    private val _speakerSounds = MutableStateFlow<Map<String, SpeakerSound>>(emptyMap())
    /** Sound settings per speaker host, saved across sessions. */
    val speakerSounds: StateFlow<Map<String, SpeakerSound>> = _speakerSounds.asStateFlow()

    private fun speakerKey(host: String, field: String) = "spk.$host.$field"

    /** The saved sound for [host]; read from storage once, then served from memory. */
    fun soundFor(host: String): SpeakerSound {
        _speakerSounds.value[host]?.let { return it }
        val loaded = SpeakerSound(
            bassDb = sharedPreferences.getInt(speakerKey(host, "bass"), 0),
            trebleDb = sharedPreferences.getInt(speakerKey(host, "treble"), 0),
            trimDb = sharedPreferences.getInt(speakerKey(host, "trim"), 0),
            leveling = sharedPreferences.getBoolean(speakerKey(host, "leveling"), false),
        ).clamped()
        _speakerSounds.update { it + (host to loaded) }
        return loaded
    }

    /** Applies the sound to the running stream at once and remembers it for next time. */
    fun setSpeakerSound(host: String, sound: SpeakerSound) {
        val s = sound.clamped()
        _speakerSounds.update { it + (host to s) }
        sharedPreferences.edit()
            .putInt(speakerKey(host, "bass"), s.bassDb)
            .putInt(speakerKey(host, "treble"), s.trebleDb)
            .putInt(speakerKey(host, "trim"), s.trimDb)
            .putBoolean(speakerKey(host, "leveling"), s.leveling)
            .apply()
    }

    /** One processor per consumer of the audio bus; it follows this speaker's live settings. */
    private fun dspFor(host: String) = SpeakerDsp { soundFor(host) }

    /** What the list of known speakers says this speaker needs, if anything. */
    private fun configFor(dest: CastDestination): SpeakerConfig =
        DeviceQuirks.configFor(DeviceIdentity.of(dest.platform, dest.name, dest.extra))

    /**
     * Gives [dest] the delay saved for its host, unless one was already set. A speaker the user
     * never adjusted starts from the delay the list suggests for it, if any.
     */
    private fun withSavedDelay(dest: CastDestination): CastDestination {
        if (dest.delayMs != 0) return dest
        val key = speakerKey(dest.host, "delay")
        val delay = if (sharedPreferences.contains(key)) sharedPreferences.getInt(key, 0) else configFor(dest).defaultDelayMs ?: 0
        return if (delay != 0) dest.copy(delayMs = delay) else dest
    }

    fun setDelay(host: String, delayMs: Int) {
        sharedPreferences.edit().putInt(speakerKey(host, "delay"), delayMs).apply()
        val current = _activeDestinations.value.toMutableList()
        val index = current.indexOfFirst { it.host == host }
        if (index != -1) {
            current[index] = current[index].copy(delayMs = delayMs)
            _activeDestinations.value = current
        }
        airplayStreamers[host]?.extraDelayMs = delayMs
    }

    fun getActiveDestinationsJson(): String {
        val array = JSONArray()
        _activeDestinations.value.forEach { dest ->
            array.put(JSONObject().apply {
                put("name", dest.name)
                put("host", dest.host)
                put("delayMs", dest.delayMs)
            })
        }
        return array.toString()
    }

    fun setArtwork(bytes: ByteArray?) {
        currentArtworkBytes = bytes
        _artwork.value = bytes
    }

    fun sendMetadata(metadata: TrackMetadata) {
        metadataChannel.trySend(metadata)
    }

    fun setCanSeek(canSeek: Boolean) {
        _canSeek.value = canSeek
    }

    /** Seeks the app playing on this device, from AriaCast's own UI. */
    fun seekTo(positionMs: Long) {
        scope.launch { _seekRequests.emit(positionMs.coerceAtLeast(0)) }
    }

    fun submitPairingPin(host: String, pin: String) {
        activePinDeferred?.complete(pin)
        activePinDeferred = null
    }

    fun resetPairingPinRequest() {
        activePinDeferred?.complete(null)
        activePinDeferred = null
        _pairingPinRequest.value = null
    }

    private suspend fun performMetadataUpdate(metadata: TrackMetadata) {
        val destinations = _activeDestinations.value
        if (destinations.isEmpty()) return

        var finalMetadata = metadata
        val art = currentArtworkBytes
        if (art != null) {
            val myIp = getLocalIpAddress()
            if (myIp != null) {
                startArtworkServer() // no-op while it runs; restarts it if it died
                finalMetadata = metadata.copy(artworkUrl = artworkUrl(myIp, art))
            }
        }

        val metadataKey = "${finalMetadata.title}-${finalMetadata.artist}"

        // Paused on the phone: AirPlay receivers would otherwise keep playing the ~2 s
        // they have buffered. FLUSH drops it so the pause takes effect immediately.
        val wasPlaying = lastPlayingState
        lastPlayingState = metadata.isPlaying
        if (wasPlaying == true && !metadata.isPlaying) {
            val streamers = synchronized(airplayStreamers) { airplayStreamers.values.toList() }
            streamers.forEach { try { it.flush() } catch (_: Exception) {} }
        }

        destinations.forEach { dest ->
            if (configFor(dest).sendMetadata == false) return@forEach
            try {
                if (dest.platform == VbanProtocol.PLATFORM) {
                    // VBAN AUDIO packets carry no metadata.
                } else if (dest.platform != "DLNA" && dest.platform != "Google Cast" && dest.platform != "AirPlay" && dest.platform != "AirPlay2") {
                    client.post {
                        url {
                            protocol = URLProtocol.HTTP
                            host = dest.host
                            port = dest.port
                            path("metadata")
                        }
                        contentType(ContentType.Application.Json)
                        setBody(mapOf("data" to finalMetadata))
                        timeout { requestTimeoutMillis = 5000 }
                    }
                    PacketLogger.log(PacketDirection.OUT, PacketType.METADATA, "Metadata sent to ${dest.name}", device = dest.host)
                } else if (dest.platform == "AirPlay" || dest.platform == "AirPlay2") {
                    airplayStreamers[dest.host]?.let { streamer ->
                        pushAirPlayMetadata(dest.host, streamer, finalMetadata)
                        PacketLogger.log(PacketDirection.OUT, PacketType.METADATA, "Metadata sent to ${dest.name} (AirPlay)", device = dest.host)
                    }
                } else if (dest.platform == "Google Cast") {
                    val cast = castClients[dest.host]
                    if (cast != null && lastSentMetadata[dest.host] != metadataKey + currentArtworkBytes?.contentHashCode()) {
                        lastSentMetadata[dest.host] = metadataKey + currentArtworkBytes?.contentHashCode()
                        cast.updateMetadata(castMetadata(metadata))
                        PacketLogger.log(PacketDirection.OUT, PacketType.METADATA, "Metadata sent to ${dest.name} (Google Cast)", device = dest.host)
                    }
                } else if (dest.platform == "DLNA") {
                    if (lastSentMetadata[dest.host] != metadataKey) {
                        updateDlnaMetadata(dest, finalMetadata)
                        lastSentMetadata[dest.host] = metadataKey
                    }
                }
            } catch (e: Exception) {}
        }
    }

    private suspend fun updateDlnaMetadata(dest: CastDestination, metadata: TrackMetadata) {
        val (avUrl, _) = getDlnaControlUrls(dest.extra)
        if (avUrl == null) return

        val myIp = getLocalIpAddress() ?: return
        val streamUrl = "http://$myIp:$STREAM_PORT/stream.wav"
        val metadataXml = createDidlMetadata(streamUrl, metadata)

        try {
            val body = """<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body><u:SetAVTransportURI xmlns:u="urn:schemas-upnp-org:service:AVTransport:1"><InstanceID>0</InstanceID><CurrentURI>${escapeXml(streamUrl)}</CurrentURI><CurrentURIMetaData>${escapeXml(metadataXml)}</CurrentURIMetaData></u:SetAVTransportURI></s:Body></s:Envelope>"""
            dlnaSoap(dest, avUrl, "AVTransport", "SetAVTransportURI", body)

            // SetAVTransportURI resets many renderers (e.g. WiiM) to a stopped state,
            // so playback must be restarted explicitly or it stays paused at 0:00.
            val playBody = """<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body><u:Play xmlns:u="urn:schemas-upnp-org:service:AVTransport:1"><InstanceID>0</InstanceID><Speed>1</Speed></u:Play></s:Body></s:Envelope>"""
            if (configFor(dest).dlnaPlayAfterSetUri != false) dlnaSoap(dest, avUrl, "AVTransport", "Play", playBody)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Failed to update DLNA metadata: ${e.message}")
        }
    }

    private fun getDlnaControlUrls(extra: String?): Pair<String?, String?> {
        if (extra == null) return null to null
        if (extra.startsWith("http")) return extra to null

        val fields = ExtraFields.parse(extra)
        return fields["av_control"] to fields["rc_control"]
    }

    private fun createDidlMetadata(streamUrl: String, metadata: TrackMetadata?): String {
        val title = metadata?.title ?: "AriaCast Live Stream"
        val artist = metadata?.artist ?: "AriaCast"
        val album = metadata?.album ?: ""
        val artwork = metadata?.artworkUrl ?: ""

        val artworkTag = if (artwork.isNotEmpty()) "<upnp:albumArtURI>${escapeXml(artwork)}</upnp:albumArtURI>" else ""
        
        return """<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/"><item id="0" parentID="-1" restricted="1"><dc:title>${escapeXml(title)}</dc:title><upnp:artist>${escapeXml(artist)}</upnp:artist><upnp:album>${escapeXml(album)}</upnp:album><upnp:class>object.item.audioItem.musicTrack</upnp:class>$artworkTag<res protocolInfo="http-get:*:audio/x-wav:*">${escapeXml(streamUrl)}</res></item></DIDL-Lite>"""
    }

    private fun escapeXml(str: String): String {
        return str.replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;")
    }

    private fun getLocalIpAddress(): String? {
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            val list = mutableListOf<InetAddress>()
            while (interfaces.hasMoreElements()) {
                val networkInterface = interfaces.nextElement()
                if (networkInterface.isLoopback || !networkInterface.isUp) continue
                
                val name = networkInterface.name.lowercase()
                if (name.contains("tun") || name.contains("ppp") || name.contains("tap") || name.contains("docker")) continue

                val addresses = networkInterface.inetAddresses
                while (addresses.hasMoreElements()) {
                    val address = addresses.nextElement()
                    if (address is java.net.Inet4Address) {
                        list.add(address)
                    }
                }
            }
            return list.find { it.hostAddress.startsWith("192.168.") }?.hostAddress
                ?: list.find { it.hostAddress.startsWith("10.") }?.hostAddress
                ?: list.find { it.hostAddress.startsWith("172.") }?.hostAddress
                ?: list.firstOrNull()?.hostAddress
        } catch (e: Exception) {}
        return null
    }

    private suspend fun startControlSession(dest: CastDestination) {
        while (currentCoroutineContext().isActive) {
            try {
                client.webSocket(host = dest.host, port = dest.port, path = "/control") {
                    controlSessions[dest.host] = this
                    PacketLogger.log(PacketDirection.OUT, PacketType.CONTROL, "Control socket connected to ${dest.name}", device = dest.host)
                    for (frame in incoming) {
                        if (frame is Frame.Text) {
                            val text = frame.readText()
                            try {
                                val json = JSONObject(text)
                                val action = json.getString("action")
                                if (action.equals("seek", ignoreCase = true)) {
                                    // {"action":"seek","position_ms":N}, e.g. from Music Assistant's AriaCast receiver.
                                    val key = if (json.has("position_ms")) "position_ms" else "value"
                                    if (json.has(key)) {
                                        val positionMs = json.getLong(key).coerceAtLeast(0)
                                        PacketLogger.log(PacketDirection.IN, PacketType.CONTROL, "Seek to ${positionMs / 1000} s from ${dest.name}", device = dest.host)
                                        _seekRequests.emit(positionMs)
                                    }
                                    continue
                                }
                                val command = MediaCommand.entries.find { it.name.equals(action, ignoreCase = true) }
                                if (command != null) {
                                    _controlCommands.emit(command)
                                }
                            } catch (e: Exception) {}
                        }
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.e(TAG, "Control WS connection to ${dest.host}:${dest.port} failed: ${e.message}", e)
                PacketLogger.log(PacketDirection.IN, PacketType.CONTROL, "Control connection to ${dest.name} failed: ${e.message ?: e.javaClass.simpleName}", device = dest.host)
                controlSessions.remove(dest.host)
                delay(RECONNECT_INITIAL_BACKOFF)
            }
        }
    }

    private suspend fun startStatsSession(dest: CastDestination) {
        var lastLoggedAt = 0L
        var lastUnderruns = -1
        var lastOverruns = -1
        while (currentCoroutineContext().isActive) {
            try {
                client.webSocket(host = dest.host, port = dest.port, path = "/stats") statsSocket@{
                    PacketLogger.log(PacketDirection.OUT, PacketType.STATS, "Stats socket connected to ${dest.name}", device = dest.host)
                    while(isActive) {
                        val frame = withTimeoutOrNull(STATS_TIMEOUT) { incoming.receive() }
                        if (frame is Frame.Text) {
                            val json = JSONObject(frame.readText())
                            _stats.value = _stats.value.copy(
                                bufferedFrames = json.optInt("bufferedFrames"),
                                receivedFrames = json.optInt("receivedFrames")
                            )
                            // Not every receiver reports underruns and overruns; -1 means it did not.
                            val underruns = json.optInt("underruns", -1)
                            val overruns = json.optInt("overruns", -1)
                            val now = SystemClock.elapsedRealtime()
                            if (now - lastLoggedAt >= RECEIVER_STATS_LOG_MS || underruns != lastUnderruns || overruns != lastOverruns) {
                                lastLoggedAt = now; lastUnderruns = underruns; lastOverruns = overruns
                                PacketLogger.log(PacketDirection.IN, PacketType.STATS,
                                    "Receiver stats: received=${json.optInt("receivedFrames")}, buffered=${json.optInt("bufferedFrames")}" +
                                        (if (underruns >= 0) ", underruns=$underruns" else "") + (if (overruns >= 0) ", overruns=$overruns" else ""),
                                    device = dest.host)
                            }
                            updateNotification()
                        } else if (frame == null) {
                            return@statsSocket
                        }
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.e(TAG, "Stats WS connection to ${dest.host}:${dest.port} failed: ${e.message}", e)
                PacketLogger.log(PacketDirection.IN, PacketType.STATS, "Stats connection to ${dest.name} failed: ${e.message ?: e.javaClass.simpleName}", device = dest.host)
                delay(RECONNECT_INITIAL_BACKOFF)
            }
        }
    }

    fun getStatsJson(): String {
        val s = _stats.value
        return JSONObject().apply {
            put("buffered_level", s.bufferedFrames)
            put("dropped_frames", s.droppedFrames)
            put("received_frames", s.receivedFrames)
            put("sent_frames", s.sentFrames)
            put("bitrate", currentBitrateString)
            put("state", _state.value.name)
            put("destinations_count", _activeDestinations.value.size)
            val streamers = synchronized(airplayStreamers) { airplayStreamers.toMap() }
            if (streamers.isNotEmpty()) {
                put("airplay", JSONObject().apply { streamers.forEach { (host, st) -> put(host, st.statsSummary()) } })
            }
        }.toString()
    }

    private val mediaProjectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            // Only call stop if it's not us stopping it
            if (mediaProjection != null) {
                stopCasting()
            }
        }
    }

    /**
     * Moves the service to the foreground with [type]. Types Android doesn't know yet are
     * dropped (the microphone type only exists from Android 11). Returns false if Android
     * refused, e.g. because the app was in the background.
     */
    private fun enterForeground(type: Int): Boolean {
        val effectiveType = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R && type == FgsTypes.MICROPHONE) 0 else type
        return try {
            startForeground(NOTIFICATION_ID, createNotification(), effectiveType)
            true
        } catch (e: Exception) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && e is ForegroundServiceStartNotAllowedException) {
                Log.e(TAG, "Foreground service start not allowed", e)
                PacketLogger.log(PacketDirection.IN, PacketType.HANDSHAKE, "Foreground service start not allowed: ${e.message}")
                _lastError.value = "Android did not allow AriaCast to start in the background"
                false
            } else throw e
        }
    }

    private fun stopCasting() {
        cleanupSession()
        @Suppress("DEPRECATION")
        stopForeground(true)
        stopSelf()
    }

    private fun cleanupSession() {
        cancelSleepTimer()
        val destinations = _activeDestinations.value.toList()
        val teardownJobs = stopRemoteSessions(destinations)
        releaseWakeLock()
        // The fallback observer goes first, so the restore below is never taken for a key press.
        stopLocalVolumeFallback()
        stopVolumeSession()

        // Restore volume only if we muted it and the user didn't change it during casting.
        // mutedForSource is cleared before the restore, so this runs exactly once.
        if (mutedForSource) {
            mutedForSource = false
            val currentVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
            if (currentVolume == FALLBACK_PARK_LEVEL) {
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, originalVolume, 0)
            }
            PacketLogger.log(PacketDirection.OUT, PacketType.CONTROL,
                "Phone volume restored to $originalVolume (was $currentVolume)")
        }
        
        currentSource?.release()
        currentSource = null
        _sourceKind.value = null
        _sourceSilent.value = null

        try {
            mediaProjection?.unregisterCallback(mediaProjectionCallback)
            mediaProjection?.stop()
        } catch (e: Exception) {}
        mediaProjection = null

        releaseVideoCodec()
        
        dlnaHttpServerJob?.cancel()
        dlnaHttpServerJob = null
        // The artwork server is left running: it belongs to the service, not the session.

        try { streamServerSocket?.close() } catch (e: Exception) {}
        streamServerSocket = null


        controlSessions.clear()
        // Close the sockets only after giving the TEARDOWN/stop sends launched by
        // stopRemoteSessions() above a bounded window to actually reach the receiver -
        // closing them immediately, as before, meant that async send almost always lost
        // the race and the receiver was left holding the session open until its own
        // timeout. Capture the raw socket/client references now (before this coroutine
        // runs) so a fast reconnect that reuses these maps in the meantime isn't affected.
        val streamersSnapshot = synchronized(airplayStreamers) { airplayStreamers.values.toList() }
        val castSnapshot = synchronized(castClients) { castClients.values.toList() }
        airplayStreamers.clear()
        castClients.clear()
        lastSentMetadata.clear()
        lastSentArtwork.clear()
        stopDacpServer()
        val ptp = ptpMaster
        ptpMaster = null
        scope.launch(Dispatchers.IO) {
            withTimeoutOrNull(3000) { teardownJobs.joinAll() }
            streamersSnapshot.forEach { try { it.close() } catch (e: Exception) {} }
            castSnapshot.forEach { try { it.close() } catch (e: Exception) {} }
            ptp?.stop()
        }
        _activeDestinations.value = emptyList()
        destinationJobs.clear()
        sessionJob?.cancel()
        sessionJob = null
        _state.value = CastState.OFF
        _stats.value = CastingStats()
    }

    private fun acquireWakeLock() {
        if (wakeLock == null) {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AriaCast::Casting")
        }
        wakeLock?.acquire()
        Log.d(TAG, "Wake lock acquired")
    }

    private fun releaseWakeLock() {
        wakeLock?.let {
            if (it.isHeld) {
                it.release()
                Log.d(TAG, "Wake lock released")
            }
        }
        wakeLock = null
    }

    /**
     * Starts a MediaSession with a remote VolumeProvider so the phone's hardware volume keys
     * control the receivers (issues #68/#70). Three things keep the keys coming here:
     *  - on Android 11+, a MediaRouter2 routing session for the cast target (needed on 12L-15
     *    devices that don't allow remote-session volume otherwise, see CastRouteProviderService);
     *  - [reassertVolumeSession], which takes the top of the session stack back each time the
     *    source app takes it (a track change, play after pause);
     *  - the local stream fallback ([startLocalVolumeFallback]) for keys that still land on
     *    the phone's own music stream.
     */
    private fun startVolumeSession() {
        val session = MediaSession(this, "AriaCast")

        // Claim media button priority so volume keys route to us, not the music app
        @Suppress("DEPRECATION")
        session.setFlags(
            MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or
            MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS
        )

        session.setPlaybackState(buildSessionState(PlaybackState.STATE_PLAYING))

        // This session exists for volume-key routing, but while the music app is paused the
        // system promotes it to media-button target too (headset keys, lock screen, quick
        // settings). Forward everything to the app that is actually playing; never stop the cast
        // (except for the explicit Stop custom action shown in the media controls).
        session.setCallback(object : MediaSession.Callback() {
            override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                @Suppress("DEPRECATION")
                val event = mediaButtonIntent.getParcelableExtra<android.view.KeyEvent>(Intent.EXTRA_KEY_EVENT)
                if (event?.action == android.view.KeyEvent.ACTION_DOWN && event.repeatCount == 0 &&
                    (event.keyCode == android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE || event.keyCode == android.view.KeyEvent.KEYCODE_HEADSETHOOK)) {
                    sendMediaCommand(MediaCommand.TOGGLE)
                    return true
                }
                return super.onMediaButtonEvent(mediaButtonIntent)
            }
            override fun onPlay() = sendMediaCommand(MediaCommand.PLAY)
            override fun onPause() = sendMediaCommand(MediaCommand.PAUSE)
            override fun onStop() = sendMediaCommand(MediaCommand.PAUSE)
            override fun onSkipToNext() = sendMediaCommand(MediaCommand.NEXT)
            override fun onSkipToPrevious() = sendMediaCommand(MediaCommand.PREVIOUS)
            override fun onCustomAction(action: String, extras: android.os.Bundle?) {
                // Posted: stopping releases this very session.
                if (action == CUSTOM_ACTION_STOP_CAST) mainHandler.post { stopCasting() }
            }
        })

        mediaSession = session
        installVolumeProvider(null)
        session.isActive = true

        val destinations = _activeDestinations.value
        val api = Build.VERSION.SDK_INT
        if (api >= Build.VERSION_CODES.R) {
            CastRouteState.volumeRequestListener = { steps -> onRouteVolumeRequest(steps) }
            CastRouteState.set(CastRouteState.Target(
                name = serverName ?: getString(R.string.app_name),
                group = destinations.size > 1,
                volume = percentToSteps(receiverVolumePercent()),
            ))
            castRouteSession = CastRouteSession(this) { id -> onRoutingController(id) }.also { it.start() }
        }
        // Android 12 (API 31) never gives the volume keys to a remote session, whatever the app
        // does: there only the in-app keys and the local stream fallback can work.
        val note = if (api == Build.VERSION_CODES.S) " - Android 12 never routes keys to remote sessions, fallback only" else ""
        logVolumeKeys("Volume session started (API $api, ${destinations.size} receiver(s))$note")
        updateNotification()
    }

    /** (Re)attaches a VolumeProvider; with [controlId] it is tied to the routing session (Android 11+). */
    private fun installVolumeProvider(controlId: String?) {
        val session = mediaSession ?: return
        // Receiver volume in VOLUME_STEPS steps (AirPlay: 1 dB per step over -30..0 dB,
        // step 0 = mute), starting from the current level.
        val initial = percentToSteps(receiverVolumePercent())
        val provider = if (controlId != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            object : VolumeProvider(VOLUME_CONTROL_ABSOLUTE, VOLUME_STEPS, initial, controlId) {
                override fun onSetVolumeTo(volume: Int) = onProviderSetVolume(this, volume)
                override fun onAdjustVolume(direction: Int) = onProviderAdjust(this, direction)
            }
        } else {
            object : VolumeProvider(VOLUME_CONTROL_ABSOLUTE, VOLUME_STEPS, initial) {
                override fun onSetVolumeTo(volume: Int) = onProviderSetVolume(this, volume)
                override fun onAdjustVolume(direction: Int) = onProviderAdjust(this, direction)
            }
        }
        volumeProvider = provider
        session.setPlaybackToRemote(provider)
    }

    private fun onProviderSetVolume(provider: VolumeProvider, volume: Int) {
        val v = volume.coerceIn(0, VOLUME_STEPS)
        localVolumeFallback.onProviderEvent(v - provider.currentVolume, SystemClock.elapsedRealtime())
        logVolumeKeys("VolumeProvider: set ${provider.currentVolume} -> $v/$VOLUME_STEPS")
        provider.currentVolume = v
        setReceiverVolumePercent(stepsToPercent(v))
    }

    private fun onProviderAdjust(provider: VolumeProvider, direction: Int) {
        if (direction == AudioManager.ADJUST_TOGGLE_MUTE) {
            logVolumeKeys("VolumeProvider: toggle mute")
            toggleReceiverMute(); return
        }
        localVolumeFallback.onProviderEvent(direction, SystemClock.elapsedRealtime())
        val v = (provider.currentVolume + direction).coerceIn(0, VOLUME_STEPS)
        logVolumeKeys("VolumeProvider: adjust ${if (direction > 0) "+" else ""}$direction -> $v/$VOLUME_STEPS")
        provider.currentVolume = v
        setReceiverVolumePercent(stepsToPercent(v))
    }

    /** The system volume UI moved the route/session slider (0..VOLUME_STEPS). */
    private fun onRouteVolumeRequest(steps: Int) {
        val provider = volumeProvider
        if (provider != null) onProviderSetVolume(provider, steps)
        else setReceiverVolumePercent(stepsToPercent(steps))
    }

    /** The routing session is ready ([id]) or gone (null): re-tie the VolumeProvider to it. */
    private fun onRoutingController(id: String?) {
        if (mediaSession == null || id == routingControllerId) return
        routingControllerId = id
        installVolumeProvider(id)
        if (id != null) {
            logVolumeKeys("VolumeProvider bound to routing session $id")
            reassertVolumeSession(null, null, "routing session ready")
        }
    }

    private fun buildSessionState(state: Int, positionMs: Long = 0L, speed: Float = 1f): PlaybackState =
        PlaybackState.Builder()
            .setState(state, positionMs, speed)
            .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or
                PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS)
            .addCustomAction(PlaybackState.CustomAction.Builder(
                CUSTOM_ACTION_STOP_CAST, getString(R.string.stop), R.drawable.ic_tile_icon).build())
            .build()

    /**
     * Called by MediaNotificationListener when the source app's session changes. Mirrors its
     * metadata and position onto AriaCast's session and, when [reason] is given (the source
     * just took the top of the session stack: a transition into PLAYING, a skip, a new
     * track), takes the top back with a real state transition, so the volume keys keep
     * reaching the receiver. A plain PLAYING -> PLAYING refresh would not move the session.
     * Calls within [REASSERT_DEBOUNCE_MS] are merged. Main thread or any thread.
     */
    fun reassertVolumeSession(metadata: MediaMetadata?, sourceState: PlaybackState?, reason: String?) {
        mainHandler.post {
            if (mediaSession == null) return@post
            if (metadata != null) mirroredMetadata = metadata
            if (sourceState != null) mirroredSourceState = sourceState
            if (reason != null) pendingReassertReason = reason
            mainHandler.removeCallbacks(reassertRunnable)
            mainHandler.postDelayed(reassertRunnable, REASSERT_DEBOUNCE_MS)
        }
    }

    private fun performReassert() {
        val session = mediaSession ?: return
        val reason = pendingReassertReason
        pendingReassertReason = null
        mirroredMetadata?.let {
            try { session.setMetadata(it) } catch (e: RuntimeException) { Log.w(TAG, "Could not mirror source metadata", e) }
        }

        // Always PLAYING, so the session stays active (and the keys keep coming) while the
        // source is paused; a paused source shows as speed 0 so the progress bar stands still.
        val src = mirroredSourceState
        val sourcePlaying = src?.state == PlaybackState.STATE_PLAYING
        val position = when {
            src == null -> 0L
            sourcePlaying -> src.position + ((SystemClock.elapsedRealtime() - src.lastPositionUpdateTime) * src.playbackSpeed).toLong()
            else -> src.position
        }.coerceAtLeast(0L)
        val speed = if (src == null) 1f else if (sourcePlaying) src.playbackSpeed else 0f

        if (reason != null) {
            // SKIPPING_TO_NEXT always moves a session to the top, and SKIPPING_TO_NEXT ->
            // PLAYING moves it again; the session is active the whole time.
            session.setPlaybackState(buildSessionState(VolumeKeyPolicy.REASSERT_VIA_STATE, position, 0f))
            session.setPlaybackState(buildSessionState(PlaybackState.STATE_PLAYING, position, speed))
            logVolumeKeys("Re-assert volume session: $reason")
        } else {
            session.setPlaybackState(buildSessionState(PlaybackState.STATE_PLAYING, position, speed))
        }
    }

    private fun stopVolumeSession() {
        mainHandler.removeCallbacks(reassertRunnable)
        pendingReassertReason = null
        mirroredMetadata = null
        mirroredSourceState = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            (castRouteSession as? CastRouteSession)?.stop()
            CastRouteState.volumeRequestListener = null
            CastRouteState.set(null)
        }
        castRouteSession = null
        routingControllerId = null
        val hadSession = mediaSession != null
        volumeProvider = null
        mediaSession?.isActive = false
        mediaSession?.release()
        mediaSession = null
        if (hadSession) logVolumeKeys("Volume session stopped - volume keys back to the phone")
    }

    /** True while the hardware volume keys belong to the receivers (used by MainActivity). */
    val routesVolumeKeys: Boolean get() = mediaSession != null

    /** A volume key pressed while AriaCast is on screen: one receiver step. */
    fun onForegroundVolumeKey(direction: Int) {
        logVolumeKeys("In-app volume key ${if (direction > 0) "up" else "down"}")
        adjustReceiverVolumeSteps(direction)
    }

    /**
     * Fallback for volume keys that reach the phone's own music stream anyway (another
     * session took the keys, or Android 12): while the phone is parked at
     * [FALLBACK_PARK_LEVEL] for system-audio capture, every change of that stream is turned
     * into receiver steps and the stream is put back, so local playback stays muted (#68).
     * A down key with the stream already at 0 changes nothing and cannot be seen here.
     */
    private fun startLocalVolumeFallback() {
        if (localVolumeReceiver != null) return
        localVolumeFallback.reset()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.getIntExtra(EXTRA_VOLUME_STREAM_TYPE, -1) != AudioManager.STREAM_MUSIC) return
                if (!mutedForSource || localVolumeReceiver !== this) return
                val current = intent.getIntExtra(EXTRA_VOLUME_STREAM_VALUE, -1)
                val previous = intent.getIntExtra(EXTRA_PREV_VOLUME_STREAM_VALUE, -1)
                if (current < 0 || previous < 0) return
                onLocalMusicVolumeChanged(previous, current)
            }
        }
        localVolumeReceiver = receiver
        ContextCompat.registerReceiver(this, receiver, IntentFilter(VOLUME_CHANGED_ACTION), ContextCompat.RECEIVER_NOT_EXPORTED)
        logVolumeKeys("Local volume fallback armed (phone parked at $FALLBACK_PARK_LEVEL)")
    }

    private fun onLocalMusicVolumeChanged(previous: Int, current: Int) {
        val decision = localVolumeFallback.onLocalVolumeChanged(previous, current, SystemClock.elapsedRealtime())
        when (decision) {
            is LocalVolumeFallback.Decision.Ignore -> return
            is LocalVolumeFallback.Decision.Duplicate ->
                logVolumeKeys("Fallback: phone volume $previous -> $current already counted by VolumeProvider, restoring")
            is LocalVolumeFallback.Decision.Apply -> {
                if (kotlin.math.abs(decision.delta) > FALLBACK_MAX_KEY_DELTA) {
                    // Too big for a key press: a slider drag or an output device change.
                    logVolumeKeys("Fallback: phone volume $previous -> $current (not a key press), restoring")
                } else {
                    logVolumeKeys("Fallback: volume key hit the phone ($previous -> $current), receiver ${if (decision.delta > 0) "+" else ""}${decision.delta}")
                    adjustReceiverVolumeSteps(decision.delta)
                }
            }
        }
        if (audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) != FALLBACK_PARK_LEVEL) {
            localVolumeFallback.willRestore()
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, FALLBACK_PARK_LEVEL, 0)
        }
    }

    private fun stopLocalVolumeFallback() {
        val receiver = localVolumeReceiver ?: return
        localVolumeReceiver = null
        try { unregisterReceiver(receiver) } catch (_: IllegalArgumentException) {}
        localVolumeFallback.reset()
        logVolumeKeys("Local volume fallback disarmed")
    }

    private fun logVolumeKeys(message: String) {
        Log.d(TAG, message)
        PacketLogger.log(PacketDirection.IN, PacketType.CONTROL, "Volume keys: $message")
    }

    private fun stopRemoteSessions(destinations: List<CastDestination>): List<Job> {
        return destinations.map { dest ->
            scope.launch {
                try {
                    when (dest.platform) {
                        "AirPlay", "AirPlay2" -> airplayStreamers[dest.host]?.teardown()
                        "Google Cast" -> castClients[dest.host]?.stop()
                        "DLNA" -> {
                            val (controlUrl, _) = getDlnaControlUrls(dest.extra)
                            if (controlUrl == null) return@launch
                            val stopBody = """<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body><u:Stop xmlns:u="urn:schemas-upnp-org:service:AVTransport:1"><InstanceID>0</InstanceID></u:Stop></s:Body></s:Envelope>"""
                            client.post(controlUrl) {
                                header("SoapAction", "\"urn:schemas-upnp-org:service:AVTransport:1#Stop\"")
                                contentType(ContentType.parse("text/xml; charset=utf-8"))
                                setBody(stopBody)
                            }
                        }
                    }
                } catch (e: Exception) {}
            }
        }
    }

    private fun updateNotification() {
        val notificationManager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.notify(NOTIFICATION_ID, createNotification())
    }

    private fun createNotification(): android.app.Notification {
        val channel = NotificationChannel(NOTIFICATION_CHANNEL_ID, getString(R.string.app_name), NotificationManager.IMPORTANCE_LOW)
        val notificationManager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.createNotificationChannel(channel)

        // Plain title and text, no custom layout: Android shows a silent (low importance)
        // notification in compact form with only these, so a custom view alone ends up blank.
        val destinations = _activeDestinations.value
        val single = destinations.singleOrNull()
        val title = when (state.value) {
            CastState.CASTING -> if (destinations.size > 1) getString(R.string.notification_casting_count, destinations.size)
                else getString(R.string.notification_casting_to, single?.name ?: getString(R.string.app_name))
            CastState.CONNECTING -> getString(R.string.connecting)
            CastState.ERROR -> getString(R.string.notification_error)
            else -> getString(R.string.not_casting)
        }
        // A Sendspin input only carries audio while the server pulls it.
        val text = if (state.value == CastState.CASTING && single?.platform == SendspinHub.PLATFORM) {
            val status = SendspinHub.get(this).status.value
            val server = status.serverName?.ifBlank { null } ?: "Music Assistant"
            getString(if (status.sourceStreaming) R.string.sendspin_source_streaming else R.string.notification_sendspin_ready, server)
        } else if (destinations.size > 1) destinations.joinToString(", ") { it.name } else null

        val stopIntent = Intent(this, AudioCastService::class.java).apply { action = ACTION_STOP }
        val stopPendingIntent = PendingIntent.getService(this, 0, stopIntent, PendingIntent.FLAG_IMMUTABLE)
        val openPendingIntent = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)

        return NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_tile_icon)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openPendingIntent)
            .addAction(0, getString(R.string.stop), stopPendingIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .apply {
                // Ties the volume session to this notification: a session with a media
                // notification is one Android treats as a real player. From Android 13 the
                // media controls take their buttons from the session's PlaybackState, which
                // is why Stop is also a custom action there (see startVolumeSession).
                mediaSession?.let { session ->
                    setStyle(androidx.media.app.NotificationCompat.MediaStyle()
                        .setMediaSession(MediaSessionCompat.Token.fromToken(session.sessionToken))
                        .setShowActionsInCompactView(0))
                }
            }
            .build()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (com.aria.ariacast.webremote.WebRemote.service === this) com.aria.ariacast.webremote.WebRemote.service = null
        artworkServerJob?.cancel()
        try { artworkServerSocket?.close() } catch (e: Exception) {}
        job.cancel()
    }

    companion object {
        private const val TAG = "AudioCastService"
        private const val NOTIFICATION_ID = 1
        private const val NOTIFICATION_CHANNEL_ID = "AudioCastChannel"
        private const val FEEDBACK_CHANNEL_ID = "SpeakerFeedback"
        private const val FEEDBACK_REQUEST_OPEN = 71
        private const val FEEDBACK_REQUEST_WORKS = 72
        private const val FEEDBACK_REQUEST_PROBLEM = 73
        const val ACTION_START = "com.aria.ariacast.ACTION_START"
        const val ACTION_START_SOURCE = "com.aria.ariacast.ACTION_START_SOURCE"
        const val EXTRA_SOURCE = "com.aria.ariacast.EXTRA_SOURCE"
        const val EXTRA_INPUT_DEVICE_ID = "com.aria.ariacast.EXTRA_INPUT_DEVICE_ID"
        const val KEY_CAPTURE_GAMES = "capture_games"
        const val KEY_CAST_RECEIVER_APP_ID = "cast_receiver_app_id"
        const val ACTION_STOP = "com.aria.ariacast.ACTION_STOP"
        const val EXTRA_MEDIA_PROJECTION_TOKEN = "com.aria.ariacast.EXTRA_MEDIA_PROJECTION_TOKEN"
        const val EXTRA_SERVER_HOST = "com.aria.ariacast.EXTRA_SERVER_HOST"
        const val EXTRA_SERVER_PORT = "com.aria.ariacast.EXTRA_SERVER_PORT"
        const val EXTRA_SERVER_NAME = "com.aria.ariacast.EXTRA_SERVER_NAME"
        const val EXTRA_SERVER_PLATFORM = "com.aria.ariacast.EXTRA_SERVER_PLATFORM"
        const val EXTRA_SERVER_EXTRA = "com.aria.ariacast.EXTRA_SERVER_EXTRA"
        const val EXTRA_SERVERS_JSON = "com.aria.ariacast.EXTRA_SERVERS_JSON"

        const val PREFS_NAME = "AriaCastPrefs"
        // AirPlay 2 pairing PINs live in a separate prefs file, excluded from Android
        // backup/device-transfer (see data_extraction_rules.xml / backup_rules.xml) -
        // they shouldn't end up in a cloud backup or a new device's transfer alongside
        // the rest of the app's ordinary settings.
        const val SECURE_PREFS_NAME = "AriaCastSecurePrefs"
        const val KEY_LAST_SERVER_HOST = "last_server_host"
        const val KEY_LAST_SERVER_PORT = "last_server_port"
        const val KEY_LAST_SERVER_NAME = "last_server_name"
        const val KEY_LAST_SERVER_PLATFORM = "last_server_platform"

        const val SAMPLE_RATE = 48000
        const val FRAME_SIZE = 3840

        // Secure-prefs keys for AirPlay secrets (excluded from backup, see SECURE_PREFS_NAME).
        const val KEY_AIRPLAY_PASSWORD_PREFIX = "airplay_password_"
        const val KEY_HAP_PAIRING_PREFIX = "airplay2_pairing_"
        const val KEY_RAOP_LEGACY_PREFIX = "airplay_legacy_paired_"
        private const val KEY_PAIRING_SEED = "airplay_pairing_seed"
        private const val KEY_PAIRING_ID = "airplay_pairing_id"
        private const val KEY_RECEIVER_VOLUME = "receiver_volume_percent"
        private const val DEFAULT_RECEIVER_VOLUME = 50
        private const val VOLUME_STEPS = 30
        private const val CUSTOM_ACTION_STOP_CAST = "com.aria.ariacast.STOP_CAST"
        private const val REASSERT_DEBOUNCE_MS = 100L
        /**
         * Level the phone's music stream is parked at during system-audio capture. 0 keeps
         * the phone silent, but a volume-down key at 0 changes nothing the fallback can see.
         * 1 would make down keys visible too, at the cost of the phone playing the music
         * along at its lowest step between key presses.
         */
        private const val FALLBACK_PARK_LEVEL = 0
        /** Larger single changes of the phone's stream are not key presses. */
        private const val FALLBACK_MAX_KEY_DELTA = 2
        // AudioManager.VOLUME_CHANGED_ACTION and its extras: hidden constants, stable since Android 4.
        private const val VOLUME_CHANGED_ACTION = "android.media.VOLUME_CHANGED_ACTION"
        private const val EXTRA_VOLUME_STREAM_TYPE = "android.media.EXTRA_VOLUME_STREAM_TYPE"
        private const val EXTRA_VOLUME_STREAM_VALUE = "android.media.EXTRA_VOLUME_STREAM_VALUE"
        private const val EXTRA_PREV_VOLUME_STREAM_VALUE = "android.media.EXTRA_PREV_VOLUME_STREAM_VALUE"
        private const val PAIRING_PROMPT_TIMEOUT_MS = 180_000L
        
        const val VIDEO_WIDTH = 1280
        const val VIDEO_HEIGHT = 720
        const val VIDEO_BITRATE = 3000000 
        const val VIDEO_FPS = 30
        const val VIDEO_IFRAME_INTERVAL = 2

        private const val RECONNECT_INITIAL_BACKOFF = 1000L

        /** First look at a DLNA renderer's state after Play, then how often to look again. */
        private const val DLNA_FIRST_CHECK_MS = 1500L
        private const val DLNA_CHECK_EVERY_MS = 10_000L
        private const val DLNA_CHECK_GIVE_UP = 5

        /** How often the receiver's own counters (buffer level, underruns) are written to the log. */
        private const val RECEIVER_STATS_LOG_MS = 30_000L
        private const val STATS_TIMEOUT = 10000L 
        private const val ARTWORK_PORT = 8090
        private const val STREAM_PORT = 8091
    }
}
