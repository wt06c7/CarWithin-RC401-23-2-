package com.example.carwithin

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.graphics.Bitmap
import android.net.wifi.p2p.WifiP2pDevice
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.net.Inet4Address
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.view.Surface
import com.example.carwithin.vendor.carlife.CarLifeLink
import com.example.carwithin.vendor.media.H264Decoder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.Executors

internal val carLifeFrameRates = listOf(20, 30, 60)
private const val DEFAULT_CARLIFE_FPS = 30

internal enum class CarLifeResolutionMode(val title: String, val note: String) {
    INSTRUMENT_NATIVE("仪表原生", "1:1 零缩放·最省性能·最流畅"),
    INSTRUMENT_PROPORTIONAL("车机等比高清", "默认·按当前仪表比例放大"),
    PHONE_PROPORTIONAL("手机等比横屏", "按手机屏幕比例自动适配"),
    HD_1080("1920×1080", "16:9 1080p"),
    HD_900("1600×900", "16:9 超清"),
    HD_720("1280×720", "16:9 偏大字"),
    SD_480("848×480", "原版小屏大字"),
}

private val DEFAULT_CARLIFE_RESOLUTION_MODE = CarLifeResolutionMode.INSTRUMENT_NATIVE

internal fun proportionalCanvasSize(
    sourceWidth: Int,
    sourceHeight: Int,
    forceLandscape: Boolean,
    maxLong: Int = 1920,
    maxShort: Int = 1080,
): Pair<Int, Int> {
    val rawW = sourceWidth.coerceAtLeast(1)
    val rawH = sourceHeight.coerceAtLeast(1)
    val (w, h) = if (forceLandscape && rawH > rawW) rawH to rawW else rawW to rawH
    val landscape = w >= h
    val limitW = if (landscape) maxLong else maxShort
    val limitH = if (landscape) maxShort else maxLong
    val scale = minOf(limitW.toDouble() / w, limitH.toDouble() / h)
    fun align8(value: Double, limit: Int): Int {
        val rounded = ((value / 8.0) + 0.5).toInt() * 8
        return rounded.coerceIn(320, limit and -8)
    }
    return align8(w * scale, limitW) to align8(h * scale, limitH)
}

internal fun resolveCarLifeCanvas(
    mode: CarLifeResolutionMode,
    model: InstrumentModel,
    phoneWidth: Int,
    phoneHeight: Int,
): Pair<Int, Int> {
    // RC401 固定用仪表原生尺寸：这个仪表在媒体协商里只认 784×512，
    // 而我们自己的画布必须和它一致，否则每帧都要缩放，白吃 CPU。
    model.profile?.let { profile ->
        if (model == InstrumentModel.ZONGSHEN_RC401) return profile.width() to profile.height()
    }
    return when (mode) {
    CarLifeResolutionMode.INSTRUMENT_NATIVE -> {
        val profile = model.profile
        if (profile != null) profile.width() to profile.height()
        else phoneWidth to phoneHeight
    }
    CarLifeResolutionMode.PHONE_PROPORTIONAL ->
        proportionalCanvasSize(phoneWidth, phoneHeight, forceLandscape = true)
    CarLifeResolutionMode.INSTRUMENT_PROPORTIONAL -> {
        val profile = model.profile
        if (profile != null) proportionalCanvasSize(profile.width(), profile.height(), forceLandscape = false)
        else proportionalCanvasSize(phoneWidth, phoneHeight, forceLandscape = true)
    }
    CarLifeResolutionMode.HD_1080 -> 1920 to 1080
    CarLifeResolutionMode.HD_900 -> 1600 to 900
    CarLifeResolutionMode.HD_720 -> 1280 to 720
    CarLifeResolutionMode.SD_480 -> InstrumentOutput.WIDTH to InstrumentOutput.HEIGHT
    }
}

internal fun browserCanvasSize(width: Int, height: Int): Pair<Int, Int>? {
    if (width !in 320..8192 || height !in 320..8192) return null
    val scale = minOf(1.0, 1920.0 / width, 1080.0 / height)
    val fittedWidth = (width * scale).toInt() and -2
    val fittedHeight = (height * scale).toInt() and -2
    return (fittedWidth to fittedHeight).takeIf { fittedWidth >= 320 && fittedHeight >= 320 }
}

internal data class ProjectionState(
    val source: String = "CarLife 未连接",
    val connection: String = "仪表未连接",
    val output: String = "投屏未开始",
    val peers: List<WifiP2pDevice> = emptyList(),
    val showAllP2pDevices: Boolean = false,
    val connected: Boolean = false,
    val connecting: Boolean = false,
    val carLifeRunning: Boolean = false,
    val pictureReady: Boolean = false,
    /** Kept here rather than in the activity, which the system may recreate while the user is in the car host. */
    val fullAmapPending: Boolean = false,
    val width: Int = InstrumentOutput.WIDTH,
    val height: Int = InstrumentOutput.HEIGHT,
    val outputRunning: Boolean = false,
    val testPattern: Boolean = false,
    /** 自绘画面：不经 CarLife，直接把 DashScreenSource 画出来的画面推给仪表。 */
    val dashScreen: Boolean = false,
    /** 屏幕镜像：把手机整屏（MediaProjection）按比例缩放后推给仪表。 */
    val mirrorScreen: Boolean = false,
    /** 实验：触摸改用 0x68001 MSG_TOUCH_ACTION。 */
    val touchAlt: Boolean = false,
    /** 实验：0x68001 的字段顺序，true = {x,y,action}。 */
    val touchAltActionLast: Boolean = false,
    /** 降延迟：RC401 关键帧间隔从「全 I 帧」改成每秒一个（默认开）。 */
    val lowLatency: Boolean = true,
    /** 启动 CarLife 后自动扫描手机热点上的 RC401，连上后自动投屏。 */
    val autoHotspotConnect: Boolean = true,
    val fps: Int = DEFAULT_CARLIFE_FPS,
    val resolutionMode: CarLifeResolutionMode = DEFAULT_CARLIFE_RESOLUTION_MODE,
    val resolvedCanvasWidth: Int = InstrumentOutput.WIDTH,
    val resolvedCanvasHeight: Int = InstrumentOutput.HEIGHT,
    val model: InstrumentModel = InstrumentModel.BROWSER,
    val logs: List<String> = emptyList(),
    val browserUrl: String? = null,
    val browserSound: Boolean = false,
    val browserScreens: List<String> = emptyList(),
    val vehicleLabel: String = "",
    val thinkerRideDevice: ThinkerRideBle.Device? = null,
    val easyConnBleDevice: EasyConnBleLink.Device? = null,
)

class ProjectionService : Service() {
    internal inner class LocalBinder : Binder() {
        val service get() = this@ProjectionService
    }

    private val main = Handler(Looper.getMainLooper())
    private val receiver = Executors.newSingleThreadExecutor()
    private val sender = Executors.newSingleThreadExecutor()
    private val mutableState = MutableStateFlow(ProjectionState())
    internal val state = mutableState.asStateFlow()
    private val preview = VideoPreview()
    private val batteryPrefs by lazy { getSharedPreferences("bms_connection", MODE_PRIVATE) }
    private val batteryEnabledState by lazy { MutableStateFlow(batteryPrefs.getBoolean("enabled", false)) }
    internal val batteryEnabled get() = batteryEnabledState.asStateFlow()
    private val batteryDeviceState by lazy {
        val id = batteryPrefs.getString("id", null)
        val name = batteryPrefs.getString("name", null)
        val remembered = if (id != null && name != null) {
            RememberedBattery(id, name, batteryPrefs.getString("protocol", null))
        } else {
            getSharedPreferences("xiaoha_battery", MODE_PRIVATE).getString("device", null)
                ?.let { RememberedBattery("xiaoha/$it", it, null) }
        }
        MutableStateFlow(remembered)
    }
    internal val rememberedBattery get() = batteryDeviceState.asStateFlow()

    private val stopBatteryDiscoveryTask = Runnable { stopBatteryDiscovery() }
    private var antRetryDelay = 2000L
    private val retryAntBattery = Runnable { reconnectRememberedAnt() }

    private fun reconnectRememberedAnt() {
        val device = batteryDeviceState.value ?: return
        if (batteryEnabledState.value && device.protocol == ReadOnlyBms.ANT.name) {
            bms.reconnectAnt(device.id, device.name)
        }
    }

    internal fun resumeAntBattery() {
        main.removeCallbacks(retryAntBattery)
        antRetryDelay = 2000L
        reconnectRememberedAnt()
    }

    private fun scheduleAntRetry() {
        if (!batteryEnabledState.value || batteryDeviceState.value?.protocol != ReadOnlyBms.ANT.name) return
        main.removeCallbacks(retryAntBattery)
        main.postDelayed(retryAntBattery, antRetryDelay)
        antRetryDelay = (antRetryDelay * 2).coerceAtMost(30000L)
    }

    internal fun findBatteryDevices() {
        if (!batteryEnabledState.value) return
        main.removeCallbacks(retryAntBattery)
        bms.stopScan()
        bms.start()
        xiaoha.start()
        main.removeCallbacks(stopBatteryDiscoveryTask)
        main.postDelayed(stopBatteryDiscoveryTask, 15000)
    }

    internal fun stopBatteryDiscovery() {
        main.removeCallbacks(stopBatteryDiscoveryTask)
        bms.stopScan()
        if (batteryDeviceState.value?.id?.startsWith("xiaoha/") != true) xiaoha.stop(clearResults = false)
    }

    internal fun setBatteryReading(enabled: Boolean) {
        batteryPrefs.edit().putBoolean("enabled", enabled).apply()
        batteryEnabledState.value = enabled
        batteryCard.setReadingEnabled(enabled, batteryDeviceState.value?.name)
        if (!enabled) {
            main.removeCallbacks(retryAntBattery)
            main.removeCallbacks(stopBatteryDiscoveryTask)
            bms.stopScan()
            bms.disconnect()
            xiaoha.stop()
        }
    }

    internal fun rememberBattery(device: BmsDevice) {
        rememberBattery(RememberedBattery(device.device.address, device.label, device.protocol.name))
        xiaoha.stop()
        batteryCard.read(device.label, null)
        bms.connect(device)
    }

    internal fun rememberXiaoha(identity: String) {
        rememberBattery(RememberedBattery("xiaoha/$identity", identity, null))
        bms.stopScan()
        bms.disconnect()
        batteryCard.read(identity, null)
        xiaoha.select(identity)
        xiaoha.start()
    }

    private fun rememberBattery(device: RememberedBattery) {
        main.removeCallbacks(retryAntBattery)
        antRetryDelay = 2000L
        batteryDeviceState.value = device
        batteryPrefs.edit().putString("id", device.id).putString("name", device.name)
            .putString("protocol", device.protocol).apply()
    }

    internal fun resumeRememberedBattery(): Boolean {
        val device = batteryDeviceState.value ?: return false
        if (!batteryEnabledState.value) return false
        if (device.protocol == ReadOnlyBms.ANT.name) resumeAntBattery()
        else if (device.protocol == null) xiaoha.start()
        else bms.start { candidate ->
            if (candidate.device.address == device.id && candidate.protocol.name == device.protocol) rememberBattery(candidate)
        }
        return true
    }
    internal val batteryCard by lazy { BatteryCard(this, preview::setBatteryCard) }
    internal val batteryHistory by lazy { BatteryRideHistory(this) }
    internal val xiaoha: XiaohaBattery by lazy {
        XiaohaBattery(this) {
            val source = xiaoha.state.value
            val id = source.selected?.let { id -> "xiaoha/$id" }.orEmpty()
            if (batteryEnabledState.value && batteryDeviceState.value?.id == id) {
                batteryCard.read("小哈", it)
                batteryHistory.read(id, it)
            }
        }
    }
    internal val bms: BmsBattery by lazy {
        BmsBattery(this, ::scheduleAntRetry) {
            if (it != null && batteryDeviceState.value?.protocol == ReadOnlyBms.ANT.name) {
                antRetryDelay = 2000L
            }
            val source = bms.state.value
            if (batteryEnabledState.value && batteryDeviceState.value?.id == source.address) {
                batteryCard.read(source.connected.orEmpty(), it)
                batteryHistory.read(source.address.orEmpty(), it)
            }
        }
    }
    private var previewSurface: Surface? = null
    private lateinit var p2p: P2pController
    internal lateinit var vehicleBle: NinebotVehicleBle
        private set
    internal val thinkerRideScanner by lazy { ThinkerRideBle.Scanner(this) }
    internal val easyConnBleScanner by lazy { EasyConnBleLink.Scanner(this) }
    private var easyConnBleLink: EasyConnBleLink? = null
    private var route: P2pController.Route? = null
    private var apRoute = false
    private var source: CarLifeSession? = null
    private var output: InstrumentOutput? = null
    private var browser: LanPreviewServer? = null
    @Volatile private var browserAvc: BrowserAvcFeed? = null
    private var browserUsesJpeg = false
    private var browserSizingViewer: String? = null
    private var foreground = false
    private var autoOutput = false
    private var ninebotRecoveryAttempts = 0
    private var needsVehicleNavigation = false
    private var vehicleNavigationReady = false
    private var canReconnectVehicleWifi = false
    private var pendingVehicleTarget: Target? = null
    private val settings by lazy { getSharedPreferences("projection", MODE_PRIVATE) }

    override fun onCreate() {
        super.onCreate()

        val savedName = settings.getString("model", null)
        val savedModel = if (savedName == "PHONE") InstrumentModel.BROWSER
            else InstrumentModel.entries.find { it.name == savedName }
        val savedResKey = settings.getString("carlife_resolution_mode", null)
        val savedResMode = CarLifeResolutionMode.entries.find { it.name == savedResKey } ?: DEFAULT_CARLIFE_RESOLUTION_MODE
        val initialModel = savedModel ?: state.value.model
        val (phoneW, phoneH) = phoneScreenSize()
        val (canvasW, canvasH) = resolveCarLifeCanvas(savedResMode, initialModel, phoneW, phoneH)
        mutableState.update {
            it.copy(fps = settings.getInt("fps", DEFAULT_CARLIFE_FPS).takeIf { fps -> fps in carLifeFrameRates } ?: DEFAULT_CARLIFE_FPS,
                resolutionMode = savedResMode,
                resolvedCanvasWidth = canvasW,
                resolvedCanvasHeight = canvasH,
                model = initialModel, browserScreens = savedBrowserScreens(),
                browserSound = settings.getBoolean("browser_sound", false),
                autoHotspotConnect = settings.getBoolean("auto_hotspot_connect", true),
                showAllP2pDevices = settings.getBoolean("show_all_p2p_devices", false),
                vehicleLabel = settings.getString("vehicle_label", "").orEmpty(),
                thinkerRideDevice = settings.getString("thinkerride_address", null)?.let { address ->
                    ThinkerRideBle.Device(address, settings.getString("thinkerride_name", "ThinkerRide") ?: "ThinkerRide")
                },
                easyConnBleDevice = settings.getString("easyconn_ble_address", null)?.let { address ->
                    EasyConnBleLink.Device(address, settings.getString("easyconn_ble_name", "EasyConn") ?: "EasyConn")
                })
        }
        vehicleBle = NinebotVehicleBle(this, ::record, ::vehicleNavigationChanged)
        vehicleBle.useSize(state.value.model)
        p2p = P2pController(this, object : P2pController.Listener {
            override fun log(message: String) = record(message)
            override fun peers(peers: List<WifiP2pDevice>) = mutableState.update { it.copy(peers = peers) }
            override fun route(next: P2pController.Route?) {
                if (apRoute || state.value.model.usesEasyConnBle || !state.value.model.isInstrument) return
                if (next != route) stopOutput()
                route = next
                mutableState.update { it.copy(
                    connected = next != null,
                    connecting = false,
                    connection = next?.let { "已连接 " + it.target().name() } ?: it.connection,
                    output = if (next == null && autoOutput) "等待连接仪表" else it.output,
                ) }
                if (next != null) {
                    val key = state.value.model.name
                    settings.edit().putString("target_name_" + key, next.target().name())
                        .putString("target_mac_" + key, next.target().mac()).apply()
                    if (needsVehicleNavigation && vehicleNavigationReady && pendingVehicleTarget == next.target()) {
                        bindVehicleTarget(next.target())
                    }
                    pendingVehicleTarget = null
                    if (autoOutput) startOutput(false)
                }
            }
            override fun connectionStatus(message: String, connecting: Boolean) {
                if (apRoute || state.value.model.usesEasyConnBle || !state.value.model.isInstrument) return
                mutableState.update { it.copy(connection = message, connecting = connecting) }
            }
        })
        val notifications = getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(NotificationChannel(CHANNEL, "投屏会话", NotificationManager.IMPORTANCE_LOW))
        batteryCard.setReadingEnabled(batteryEnabledState.value, batteryDeviceState.value?.name)
        if (batteryEnabledState.value && NinebotVehicleBle.permissions(true).all {
                checkSelfPermission(it) == android.content.pm.PackageManager.PERMISSION_GRANTED
            }) resumeRememberedBattery()
    }

    override fun onBind(intent: Intent): IBinder = LocalBinder()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            stopOutput()
            stopCarLife()
        }
        return START_NOT_STICKY
    }

    internal fun scan() {
        if (state.value.model.isInstrument && !apRoute) p2p.scan()
    }

    internal fun setShowAllP2pDevices(enabled: Boolean) {
        settings.edit().putBoolean("show_all_p2p_devices", enabled).apply()
        mutableState.update { it.copy(showAllP2pDevices = enabled) }
    }

    internal fun selectModel(model: InstrumentModel) {
        if (source != null || state.value.connecting || route != null || output != null) return
        if (state.value.model == model) return
        cancelHotspotAutoRetry()
        if (state.value.model.usesThinkerRide) thinkerRideScanner.stop()
        if (state.value.model.usesEasyConnBle) easyConnBleScanner.stop()
        val (canvasW, canvasH) = resolvedCanvasFor(state.value.resolutionMode, model)
        mutableState.update {
            it.copy(model = model, resolvedCanvasWidth = canvasW, resolvedCanvasHeight = canvasH,
                peers = emptyList(), connection = "仪表未连接", output = "投屏未开始")
        }
        vehicleBle.useSize(model)
        settings.edit().putString("model", model.name).apply()
    }

    internal fun scanThinkerRide() {
        if (state.value.model.usesThinkerRide && output == null) thinkerRideScanner.start()
    }

    internal fun selectThinkerRideDevice(device: ThinkerRideBle.Device) {
        if (!state.value.model.usesThinkerRide || output != null || device !in thinkerRideScanner.state.value.devices) return
        thinkerRideScanner.stop()
        settings.edit().putString("thinkerride_address", device.address).putString("thinkerride_name", device.name).apply()
        mutableState.update { it.copy(thinkerRideDevice = device) }
        if (autoOutput) prepareInstrument(canReconnectVehicleWifi)
    }

    internal fun scanEasyConnBle(includeAllNamed: Boolean = false) {
        if (state.value.model.usesEasyConnBle && !state.value.connecting && !state.value.connected) {
            easyConnBleScanner.start(includeAllNamed)
        }
    }

    internal fun connectEasyConnBle(device: EasyConnBleLink.Device) {
        if (!state.value.model.usesEasyConnBle || state.value.connecting || route != null) return
        easyConnBleScanner.stop()
        settings.edit()
            .putString("easyconn_ble_address", device.address)
            .putString("easyconn_ble_name", device.name)
            .apply()
        val phoneId = settings.getString("easyconn_ble_phone_id", null)
            ?: java.util.UUID.randomUUID().toString().also { id ->
                settings.edit().putString("easyconn_ble_phone_id", id).apply()
            }
        mutableState.update { it.copy(easyConnBleDevice = device, connecting = true, connected = false) }
        easyConnBleLink?.close()
        lateinit var link: EasyConnBleLink
        link = EasyConnBleLink(
            context = applicationContext,
            device = device,
            phoneId = phoneId,
            onStatus = { message, connecting ->
                if (easyConnBleLink === link) {
                    mutableState.update { it.copy(connection = message, connecting = connecting) }
                }
            },
            onLog = ::record,
            onRoute = { next ->
                if (easyConnBleLink !== link) return@EasyConnBleLink
                if (next != route) stopOutput()
                apRoute = false
                route = next
                mutableState.update {
                    it.copy(
                        connected = true,
                        connecting = false,
                        connection = "已连接 ${device.name} (${next.remote().hostAddress})",
                    )
                }
                if (autoOutput) startOutput(false)
            },
            onFailed = { reason ->
                if (easyConnBleLink !== link) return@EasyConnBleLink
                easyConnBleLink = null
                stopOutput()
                route = null
                mutableState.update {
                    it.copy(
                        connected = false,
                        connecting = false,
                        connection = reason,
                        output = if (autoOutput) "等待连接仪表" else it.output,
                    )
                }
            },
        )
        easyConnBleLink = link
        link.start()
    }

    internal fun connect(device: WifiP2pDevice) {
        val current = state.value
        if (!current.model.matchesP2p(device.deviceName, current.showAllP2pDevices)) return
        runCatching { Target(device.deviceName.orEmpty(), device.deviceAddress.orEmpty()) }
            .onSuccess {
                if (needsVehicleNavigation && vehicleNavigationReady) pendingVehicleTarget = it
                p2p.connect(it, false)
            }
            .onFailure { record("设备缺少完整名称或地址") }
    }

    internal fun disconnect() {
        cancelHotspotAutoRetry()
        hotspotAttempt++
        hotspotDiscovery?.shutdownNow()
        hotspotDiscovery = null
        if (state.value.connecting) {
            mutableState.update { it.copy(connecting = false, connection = "仪表未连接", output = "投屏未开始") }
        }
        val bleLink = easyConnBleLink
        if (bleLink != null) {
            easyConnBleLink = null
            bleLink.close()
            stopOutput()
            apRoute = false
            route = null
            mutableState.update { it.copy(connected = false, connecting = false, connection = "仪表未连接") }
            return
        }
        if (!apRoute) {
            p2p.disconnect()
            return
        }
        stopOutput()
        apRoute = false
        route = null
        mutableState.update { it.copy(connected = false, connection = "仪表未连接") }
    }

    private var hotspotDiscovery: java.util.concurrent.ExecutorService? = null
    @Volatile private var hotspotAttempt = 0

    private val hotspotAutoRetry = Runnable {
        if (canAutoHotspotConnect()) connectHotspotReceiver(automatic = true)
    }

    private fun canAutoHotspotConnect(): Boolean {
        val current = state.value
        return current.model.hotspotReceiver && current.autoHotspotConnect &&
            autoOutput && source != null && route == null && !current.connecting && output == null
    }

    private fun scheduleHotspotAutoRetry() {
        if (!canAutoHotspotConnect()) return
        main.removeCallbacks(hotspotAutoRetry)
        main.postDelayed(hotspotAutoRetry, 3_000L)
    }

    private fun cancelHotspotAutoRetry() {
        main.removeCallbacks(hotspotAutoRetry)
    }

    internal fun setAutoHotspotConnect(enabled: Boolean) {
        if (state.value.autoHotspotConnect == enabled) return
        settings.edit().putBoolean("auto_hotspot_connect", enabled).apply()
        mutableState.update { it.copy(autoHotspotConnect = enabled) }
        if (!enabled) {
            cancelHotspotAutoRetry()
            if (!state.value.connecting && state.value.output == "正在自动查找热点上的仪表…") {
                mutableState.update { it.copy(output = "投屏未开始") }
            }
            if (state.value.connection.contains("自动重试")) {
                mutableState.update { it.copy(connection = "仪表未连接") }
            }
        } else if (canAutoHotspotConnect()) {
            connectHotspotReceiver(automatic = true)
        }
        record("RC401 热点自动连接：" + if (enabled) "开" else "关")
    }

    /**
     * Phone-hotspot receiver: the dash joins our hotspot, so the local address belongs to the AP
     * interface and the instrument has to be discovered on it before the normal PXC session runs.
     */
    internal fun connectHotspotReceiver(automatic: Boolean = false) {
        val model = state.value.model
        if (!model.hotspotReceiver || route != null || state.value.connecting) return
        if (automatic && !state.value.autoHotspotConnect) return
        val attempt = ++hotspotAttempt
        cancelHotspotAutoRetry()
        hotspotDiscovery?.shutdownNow()
        mutableState.update {
            it.copy(connecting = true, connection = if (automatic) "正在自动查找热点上的仪表…" else "正在查找热点上的仪表…")
        }
        val executor = Executors.newSingleThreadExecutor()
        hotspotDiscovery = executor
        executor.execute {
            val log = if (automatic) HotspotReceiver.Log { } else HotspotReceiver.Log { message -> record(message) }
            try {
                val aps = HotspotReceiver.candidates(null)
                if (attempt != hotspotAttempt) return@execute
                if (aps.isEmpty()) {
                    if (automatic && !state.value.autoHotspotConnect) {
                        mutableState.update { it.copy(connecting = false, connection = "热点自动连接已关闭", output = "投屏未开始") }
                        return@execute
                    }
                    val retrying = state.value.autoHotspotConnect && autoOutput && source != null && route == null
                    mutableState.update {
                        it.copy(connecting = false, connection = if (retrying)
                            "未找到本机热点地址，开启热点后自动重试…" else "未找到本机热点地址：请先开启手机个人热点")
                    }
                    if (!automatic) record("热点接收：没有找到私有网段的本地地址")
                    scheduleHotspotAutoRetry()
                    return@execute
                }
                if (!automatic) record("热点接收：候选接口 " + aps.joinToString { it.label() })
                var found: Inet4Address? = null
                var chosenAp: HotspotReceiver.Ap? = null
                for (ap in aps) {
                    if (!automatic) record("热点接收：扫描 " + ap.prefix() + "0/24 的 TCP 10930…")
                    val hit = HotspotReceiver.scan(ap, 10930, 350, log)
                    if (hit != null) { found = hit; chosenAp = ap; break }
                }
                if (found == null) {
                    val ap = aps.first()
                    if (!automatic) record("热点接收：10930 扫描无应答，改为监听入向连接")
                    val hit = HotspotReceiver.listenProbe(ap, 10930, 25, log)
                    if (hit != null) { found = hit; chosenAp = ap }
                }
                if (attempt != hotspotAttempt) return@execute
                val remote = found
                val chosen = chosenAp
                if (remote == null || chosen == null || remote == chosen.address) {
                    if (automatic && !state.value.autoHotspotConnect) {
                        mutableState.update { it.copy(connecting = false, connection = "热点自动连接已关闭", output = "投屏未开始") }
                        return@execute
                    }
                    val retrying = state.value.autoHotspotConnect && autoOutput && source != null && route == null
                    mutableState.update {
                        it.copy(connecting = false, connection = if (retrying)
                            "热点已开但没找到仪表，自动重试中…" else "热点已开但没找到仪表：请让仪表停在投屏页后再点一次")
                    }
                    if (!automatic) record("热点接收：仪表未应答（10930 扫描与监听都没有结果）")
                    scheduleHotspotAutoRetry()
                    return@execute
                }
                if (automatic && !state.value.autoHotspotConnect) {
                    mutableState.update { it.copy(connecting = false, connection = "热点自动连接已关闭", output = "投屏未开始") }
                    return@execute
                }
                apRoute = true
                route = P2pController.Route(null, chosen.iface.name, chosen.address, remote, null)
                mutableState.update {
                    it.copy(connected = true, connecting = false, connection = "已连接仪表热点 · " + remote.hostAddress)
                }
                record("热点接收：仪表 " + remote.hostAddress + "，本机 " + chosen.address.hostAddress + "（" + chosen.iface.name + "）")
                if (automatic) record("自动连接：已找到热点仪表 " + remote.hostAddress)
                if (autoOutput) startOutput(false)
            } catch (e: Exception) {
                if (attempt != hotspotAttempt) return@execute
                record("热点接收失败：" + e.message)
                mutableState.update { it.copy(connecting = false, connection = "热点接收失败：" + (e.message ?: "")) }
                scheduleHotspotAutoRetry()
            }
        }
    }

    internal fun connectInstrumentAp() {
        val model = state.value.model
        if (!model.supportsAp || route != null || state.value.connecting) return
        val address = model.apGateway
        val connectivity = getSystemService(ConnectivityManager::class.java)
        val candidates = connectivity.allNetworks.mapNotNull { network ->
            if (connectivity.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) != true) return@mapNotNull null
            val properties = connectivity.getLinkProperties(network) ?: return@mapNotNull null
            val gateway = if (model.usesThinkerRide) null else {
                properties.routes.firstNotNullOfOrNull { candidate ->
                    val ip = candidate.gateway as? Inet4Address
                    ip?.takeIf { candidate.isDefaultRoute && (address == null || ip.hostAddress == address) }
                } ?: return@mapNotNull null
            }
            if (model.usesNamedAp) {
                val wifi = applicationContext.getSystemService(android.net.wifi.WifiManager::class.java)
                val ssid = runCatching { wifi.connectionInfo.ssid }.getOrNull()?.removeSurrounding("\"")
                if (!model.matches(ssid)) return@mapNotNull null
            }
            val local = properties.linkAddresses.firstNotNullOfOrNull { it.address as? Inet4Address } ?: return@mapNotNull null
            P2pController.Route(null, properties.interfaceName.orEmpty(), local, gateway, network)
        }
        val target = if (model.usesThinkerRide) {
            val active = connectivity.activeNetwork
            candidates.firstOrNull { it.network() == active } ?: candidates.singleOrNull()
        } else candidates.singleOrNull()
        if (target == null) {
            val hint = when {
                model.usesThinkerRide -> "请先在系统设置中加入仪表所在的 Wi-Fi 热点"
                address == null -> "请先加入当前档位对应的仪表 Wi-Fi，并允许系统读取 Wi-Fi 名称"
                else -> "请先在系统 Wi-Fi 中加入对应仪表热点（网关 $address）"
            }
            mutableState.update { it.copy(connection = hint) }
            return
        }
        apRoute = true
        route = target
        mutableState.update { it.copy(connected = true, connection = "已连接仪表热点 · AP") }
        if (autoOutput) startOutput(false)
    }

    private fun vehicleTargetKey(): String? = vehicleBle.state.value.saved?.let {
        "vehicle_route_${it.address}_${state.value.model.name}"
    }

    private fun pairedVehicleTarget(): Target? {
        val key = vehicleTargetKey() ?: return null
        val name = settings.getString(key + "_name", null) ?: return null
        val mac = settings.getString(key + "_mac", null) ?: return null
        return runCatching { Target(name, mac) }.getOrNull()
    }

    internal fun bindConnectedVehicleTarget() {
        val active = route?.target() ?: return
        if (!state.value.model.supportsVehicleBle || source != null) return
        bindVehicleTarget(active)
        record("已为当前车辆保存仪表 ${active.name()}")
    }

    private fun bindVehicleTarget(target: Target) {
        val key = vehicleTargetKey() ?: return
        settings.edit().putString(key + "_name", target.name()).putString(key + "_mac", target.mac()).apply()
    }

    internal fun selectSound(browser: Boolean) {
        if (source != null) return
        settings.edit().putBoolean("browser_sound", browser).apply()
        mutableState.update { it.copy(browserSound = browser) }
    }

    internal fun selectFps(fps: Int) {
        if (source != null || output != null || fps !in carLifeFrameRates) return
        mutableState.update { it.copy(fps = fps) }
        settings.edit().putInt("fps", fps).apply()
    }

    internal fun selectResolutionMode(mode: CarLifeResolutionMode) {
        if (source != null || output != null) return
        val (phoneW, phoneH) = phoneScreenSize()
        val (canvasW, canvasH) = resolveCarLifeCanvas(mode, state.value.model, phoneW, phoneH)
        mutableState.update {
            it.copy(resolutionMode = mode, resolvedCanvasWidth = canvasW, resolvedCanvasHeight = canvasH)
        }
        settings.edit().putString("carlife_resolution_mode", mode.name).apply()
    }

    internal fun resolvedCanvasFor(mode: CarLifeResolutionMode, model: InstrumentModel = state.value.model): Pair<Int, Int> {
        val (phoneW, phoneH) = phoneScreenSize()
        return resolveCarLifeCanvas(mode, model, phoneW, phoneH)
    }

    private fun phoneScreenSize(): Pair<Int, Int> {
        val wm = getSystemService(android.view.WindowManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && wm != null) {
            val bounds = wm.maximumWindowMetrics.bounds
            if (bounds.width() > 0 && bounds.height() > 0) return bounds.width() to bounds.height()
        }
        val dm = resources.displayMetrics
        return dm.widthPixels.coerceAtLeast(1) to dm.heightPixels.coerceAtLeast(1)
    }

    internal fun displayArea(model: InstrumentModel) =
        requireNotNull(model.profile).let { profile ->
            val saved = settings.getString("output_area_${model.name}", null)
            if (saved == null && model == InstrumentModel.KOVE_800X_HARD) OutputDisplayArea(bottom = 30)
            else OutputDisplayArea.decode(saved)
                .bounded(profile.width(), profile.height())
        }

    internal fun saveDisplayArea(model: InstrumentModel, area: OutputDisplayArea) {
        if (output != null || state.value.model != model) return
        val profile = model.profile ?: return
        val bounded = area.bounded(profile.width(), profile.height())
        settings.edit().putString("output_area_${model.name}", bounded.encode()).apply()
    }

    internal fun startCarLife(
        withInstrument: Boolean = false,
        canReconnect: Boolean = false,
        host: LocalCarLifeHost? = null,
    ): Boolean {
        if (state.value.dashScreen) {
            // 自绘模式不需要 CarLife：直接按当前已连接的仪表起一条自绘推流。
            record("自绘模式：跳过 CarLife")
            keepRunning()
            autoOutput = state.value.model.isInstrument
            if (route != null) startOutput(false) else record("自绘模式：等仪表连接")
            return true
        }
        if (source != null) return false
        if (state.value.testPattern) stopOutput()
        keepRunning()
        autoOutput = withInstrument && state.value.model.isInstrument
        ninebotRecoveryAttempts = 0
        needsVehicleNavigation = autoOutput && state.value.model.supportsVehicleBle && vehicleBle.state.value.saved != null
        vehicleNavigationReady = false
        canReconnectVehicleWifi = canReconnect
        pendingVehicleTarget = null
        val retryStarterRestart = host == LocalCarLifeHost.BAIDU_CARLIFE && Build.MANUFACTURER.equals("samsung", ignoreCase = true)
        connectCarLifeSource(host, retryStarterRestart)
        if (needsVehicleNavigation) {
            if (vehicleBle.startNavigation()) mutableState.update { it.copy(output = "正在通过蓝牙唤醒九号仪表…") }
            else mutableState.update { it.copy(output = vehicleBle.state.value.status) }
        } else if (autoOutput) prepareInstrument(canReconnect)
        return true
    }

    private fun connectCarLifeSource(host: LocalCarLifeHost?, retryStarterRestart: Boolean) {
        val browserSize = if (state.value.model == InstrumentModel.BROWSER) {
            settings.getString("browser_preferred_size", null)?.split('×')?.let { parts ->
                val width = parts.getOrNull(0)?.toIntOrNull() ?: return@let null
                val height = parts.getOrNull(1)?.toIntOrNull() ?: return@let null
                browserCanvasSize(width, height)
            }
        } else null
        val fullAmap = Build.VERSION.SDK_INT >= 29 &&
            getSharedPreferences("android_navigation", MODE_PRIVATE).getBoolean("full_amap", false)
        val (preferredWidth, preferredHeight) = if (fullAmap || state.value.model == InstrumentModel.ZONGSHEN_RC401) {
            resolvedCanvasFor(state.value.resolutionMode)
        } else {
            InstrumentOutput.WIDTH to InstrumentOutput.HEIGHT
        }
        val session = CarLifeSession(state.value.fps, browserSize?.first ?: preferredWidth,
            browserSize?.second ?: preferredHeight,
            state.value.model == InstrumentModel.BROWSER && state.value.browserSound, host, retryStarterRestart)
        source = session
        session.attach(previewSurface)
        val hostLabel = host?.title ?: "车联组件"
        val connectTimeout = if (host == LocalCarLifeHost.VIVO_JOVI) 60_000L else 45_000L
        mutableState.update { it.copy(carLifeRunning = true, pictureReady = false, fullAmapPending = false, source = "等待 ${hostLabel} 的本机 CarLife 连接") }
        receiver.execute { session.link.connect(connectTimeout) }
        if (state.value.model == InstrumentModel.BROWSER) startBrowser()
        if (output != null && !state.value.testPattern) session.enableInstrument(true)
        main.postDelayed({
            if (source === session && !session.hasPicture) {
                receiver.execute { session.link.requestKeyframe() }
            }
        }, connectTimeout + 5_000)
        main.postDelayed({
            if (source === session && !session.hasPicture) {
                finishSource(session, "等待 CarLife 首帧超时，请检查 ${hostLabel} 版本和连接界面")
            }
        }, connectTimeout + 30_000)
    }

    private fun vehicleNavigationChanged(ready: Boolean, message: String) {
        if (!needsVehicleNavigation || !autoOutput || source == null) return
        vehicleNavigationReady = ready
        if (ready) {
            prepareInstrument(canReconnectVehicleWifi)
        } else {
            stopOutput(message)
            mutableState.update { it.copy(output = message) }
        }
    }

    private fun prepareInstrument(canReconnect: Boolean) {
        if (state.value.model.usesEasyConnBle) {
            if (route != null) {
                startOutput(false)
                return
            }
            val saved = state.value.easyConnBleDevice
            val canBleReconnect = canReconnect && EasyConnBleLink.hasPermissions(this, scan = false)
            val message = when {
                state.value.connecting -> "正在通过蓝牙与仪表建网…"
                saved == null -> "请先在输出设置中扫描并连接亿连仪表蓝牙"
                !canBleReconnect -> "请在输出设置中授权蓝牙与 Wi-Fi 权限后连接仪表"
                else -> "正在自动通过蓝牙重连 ${saved.name}…"
            }
            mutableState.update { it.copy(output = message) }
            record("CarLife 自动输出 · $message")
            if (saved != null && canBleReconnect && !state.value.connecting) connectEasyConnBle(saved)
            return
        }
        if (state.value.model.usesThinkerRide && state.value.thinkerRideDevice == null) {
            mutableState.update { it.copy(output = "请先扫描并选择仪表蓝牙") }
            return
        }
        val vehicleTarget = if (needsVehicleNavigation) pairedVehicleTarget() else null
        if (route != null && (!needsVehicleNavigation || route?.target() == vehicleTarget)) {
            startOutput(false)
            return
        }
        val model = state.value.model
        if (model.hotspotReceiver) {
            if (!state.value.autoHotspotConnect) {
                mutableState.update { it.copy(output = "请在输出设置点「热点接收」") }
                return
            }
            mutableState.update { it.copy(output = "正在自动查找热点上的仪表…") }
            record("CarLife 自动输出 · 扫描手机热点上的 RC401")
            connectHotspotReceiver(automatic = true)
            return
        }
        val key = model.name
        val name = settings.getString("target_name_" + key, null)
        val mac = settings.getString("target_mac_" + key, null)
        val target = if (needsVehicleNavigation) vehicleTarget
        else if (name != null && mac != null && model.matchesP2p(name, state.value.showAllP2pDevices)) {
            runCatching { Target(name, mac) }.getOrNull()
        } else null
        val message = when {
            needsVehicleNavigation && route != null -> "当前 Wi-Fi 仪表未与此车辆关联，请断开后重新选择仪表"
            state.value.connecting -> "等待连接仪表"
            target == null && needsVehicleNavigation -> "导航已开启，请扫描并选择这辆车的 Wi-Fi 仪表"
            target == null -> "请在当前输出中选择仪表"
            !canReconnect -> "请在当前输出中授权并连接仪表"
            else -> "正在重连上次的仪表"
        }
        mutableState.update { it.copy(output = message) }
        record("CarLife 自动输出 · " + message)
        if (route == null && target != null && canReconnect && !state.value.connecting) p2p.connect(target, true)
    }

    internal fun stopCarLife() {
        source?.let { finishSource(it, "CarLife 已停止") }
    }

    private fun finishSource(session: CarLifeSession, message: String) {
        if (source !== session) return
        source = null
        stopBrowser()
        autoOutput = false
        cancelHotspotAutoRetry()
        endVehicleNavigation()
        if (!state.value.testPattern) {
            stopOutput()
            mutableState.update { it.copy(output = "投屏已停止") }
        }
        session.close()
        mutableState.update { it.copy(carLifeRunning = false, pictureReady = false, fullAmapPending = false, source = message) }
        record(message)
        releaseForegroundIfIdle()
    }

    private var mediaProjection: android.media.projection.MediaProjection? = null
    /** Android 14+ 一个 MediaProjection 只能 createVirtualDisplay 一次；用完置 true，下次要用户重新授权。 */
    private var mirrorDisplayUsed = false
    private var stoppingProjection = false

    /** 拿到录屏授权后开始镜像手机屏幕。 */
    /** 全 I 帧会让车机每帧都解码，积压时延迟很大；这里可以切成每秒一个关键帧。 */
    internal fun setLowLatency(on: Boolean) {
        if (state.value.lowLatency == on) return
        mutableState.update { it.copy(lowLatency = on) }
        MirrorSession.setRc401KeyFrameInterval(if (on) 1 else 0)
        record("关键帧间隔：" + (if (on) "1 秒" else "全 I 帧"))
        // 编码器参数在会话建立时生效，已在推送就重启一次。
        if (output != null) {
            stopOutput("切换关键帧间隔")
            if (route != null) startOutput(false)
        }
    }

    /** 切换触摸协议实现，供仪表侧联调。 */
    internal fun setTouchProtocol(alt: Boolean, actionLast: Boolean) {
        mutableState.update { it.copy(touchAlt = alt, touchAltActionLast = actionLast) }
        source?.link?.setAltTouch(alt, actionLast)
        record(
            if (alt) "触摸协议：标准 0x68001 " + (if (actionLast) "{x,y,action}" else "{action,x,y}")
            else "触摸协议：旧版 0x68002/3/4"
        )
    }

    internal fun startScreenMirror(resultCode: Int, data: android.content.Intent): Boolean {
        // 新授权：旧的投影实例先收掉；这次授权允许再创建一次 VirtualDisplay。
        runCatching { mediaProjection?.stop() }
        mediaProjection = null
        mirrorDisplayUsed = false
        // Android 14+ 要求调用 getMediaProjection 之前，本服务必须已经以 mediaProjection 类型进入前台，
        // 否则会抛 SecurityException（表现得就像"授权失败"）。所以先置位 + 起前台，再取 projection。
        mutableState.update { it.copy(mirrorScreen = true, dashScreen = false) }
        keepRunning()
        val mgr = getSystemService(android.media.projection.MediaProjectionManager::class.java)
        val projection = runCatching { mgr.getMediaProjection(resultCode, data) }
            .onFailure { record("屏幕镜像：getMediaProjection 异常 " + it.javaClass.simpleName + " " + (it.message ?: "")) }
            .getOrNull()
        if (projection == null) {
            mutableState.update { it.copy(mirrorScreen = false) }
            record("屏幕镜像：授权失败")
            return false
        }
        projection.registerCallback(object : android.media.projection.MediaProjection.Callback() {
            override fun onStop() {
                if (stoppingProjection) return
                record("屏幕镜像：系统已停止录屏")
                stopScreenMirror()
            }
        }, android.os.Handler(main.looper))
        mediaProjection = projection
        record("屏幕镜像：已授权，准备推送")
        stopOutput("切换到屏幕镜像")
        stopCarLife()
        keepRunning()
        if (route != null) startOutput(false) else record("屏幕镜像：等仪表连接")
        return true
    }

    internal fun stopScreenMirror() {
        stoppingProjection = true
        runCatching { mediaProjection?.stop() }
        mediaProjection = null
        mirrorDisplayUsed = true
        stoppingProjection = false
        mutableState.update { it.copy(mirrorScreen = false) }
        stopOutput("退出屏幕镜像")
        releaseForegroundIfIdle()
    }

    /** 切换「自绘画面」：开的时候不用起 CarLife，直接把 DashScreenSource 推给仪表。 */
    internal fun setDashScreen(on: Boolean) {
        if (state.value.dashScreen == on) return
        mutableState.update { it.copy(dashScreen = on) }
        record("自绘画面：" + (if (on) "开" else "关"))
        // 已经在推流时切换，要停掉旧会话再按新模式重来，否则仪表上还是旧画面。
        stopOutput(if (on) "切换到自绘画面" else "退出自绘画面")
        if (on) {
            stopCarLife()
            if (route != null) startOutput(false)
        }
    }

    internal fun startOutput(testPattern: Boolean) {
        val target = route ?: return
        if (apRoute && target.network() != null) {
            val link = getSystemService(ConnectivityManager::class.java).getLinkProperties(target.network())
            if (link == null || state.value.model.usesThinkerRide && link.linkAddresses.none { it.address == target.local() }) {
                disconnect()
                return
            }
        }
        if (needsVehicleNavigation && (!vehicleNavigationReady || target.target() != pairedVehicleTarget())) return
        val dash = state.value.dashScreen
        val mirror = state.value.mirrorScreen && mediaProjection != null
        if (mirror && mirrorDisplayUsed) {
            // 这次录屏授权已经用掉 createVirtualDisplay 的机会，再建会抛 SecurityException 直接闪退。
            stopScreenMirror()
            record("屏幕镜像：这次授权已用完，请重新点『镜像手机屏幕』授权")
            return
        }
        if ((!testPattern && !dash && !mirror && source == null) || output != null) return
        val settings = state.value
        val model = settings.model
        val preset = model.profile ?: return
        val thinkerRideBle = if (model.usesThinkerRide) {
            val device = settings.thinkerRideDevice
            val message = when {
                device == null -> "请先扫描并选择仪表蓝牙"
                !ThinkerRideBle.hasPermissions(this, scan = false) -> "请允许蓝牙权限后重新连接仪表"
                else -> null
            }
            if (device == null || message != null) {
                mutableState.update { it.copy(output = message.orEmpty()) }
                return
            }
            thinkerRideScanner.stop()
            ThinkerRideBle(applicationContext, device.address, model.byteCatBLE)
        } else null
        keepRunning()
        if (dash) record("自绘推流启动：" + state.value.model.title + " " + settings.width + "×" + settings.height)
        lateinit var session: InstrumentOutput
        val profile = if (model == InstrumentModel.NINEBOT_FIVE) {
            StreamProfile(preset.width(), preset.height(), settings.fps.coerceAtMost(30),
                preset.bitrate(), 0, StreamProfile.Scale.FIT)
        } else preset
        var failed: String? = null
        val area = displayArea(model)
        val frameSource = when {
            dash -> DashScreenSource()
            mirror -> ScreenMirrorSource(this, mediaProjection!!).also { mirrorDisplayUsed = true }
            testPattern -> null
            else -> {
                val carLife = source
                if (carLife != null && profile.codec() == StreamProfile.Codec.H264 &&
                    profile.transport() != StreamProfile.Transport.TAILING_TCP &&
                    profile.transport() != StreamProfile.Transport.YUNMO_TCP &&
                    profile.transport() != StreamProfile.Transport.SHOUQU_JPEG_TCP) {
                    GpuAvcSource(preview, profile, area, preview.source(profile, area),
                        { carLife.canvasSize() },
                        { surface -> carLife.setInstrumentSurface(surface) },
                        { surface -> carLife.clearInstrumentSurface(surface) })
                } else null
            }
        }
        session = InstrumentOutput(
            this, target, profile, if (testPattern || dash || mirror) null else preview, area,
            frameSource = frameSource,
            thinkerRideBle = thinkerRideBle,
            onStatus = { status ->
                main.post {
                    if (output === session) mutableState.update { it.copy(output = status) }
                }
            },
            onLog = { message ->
                main.post {
                    if (output === session) {
                        if (message.contains("失败")) failed = message
                        record(message)
                    }
                }
            },
            onFinished = { reason ->
                main.post {
                    if (output === session) {
                        stopOutput(reason ?: failed ?: "仪表投屏会话已结束")
                        if (needsVehicleNavigation) {
                            autoOutput = false
                            endVehicleNavigation()
                        }
                    }
                }
            },
            onTransportLost = { reason ->
                main.post {
                    if (output !== session) return@post
                    val activeSource = source
                    val recover = !testPattern && autoOutput && activeSource != null &&
                        (model == InstrumentModel.NINEBOT_FIVE || model == InstrumentModel.NINEBOT_SEVEN) &&
                        route == target && ninebotRecoveryAttempts < 5
                    stopOutput(reason)
                    if (recover) {
                        val delayMs = (1000L shl ninebotRecoveryAttempts++).coerceAtMost(8000L)
                        main.postDelayed({
                            if (source === activeSource && autoOutput && route == target &&
                                state.value.model == model && output == null) {
                                startOutput(false)
                            }
                        }, delayMs)
                    }
                }
            },
        )
        output = session
        if (!testPattern) source?.enableInstrument(true)
        mutableState.update { it.copy(
            outputRunning = true,
            testPattern = testPattern,
            output = when {
                model == InstrumentModel.NINEBOT_JPEG -> "等待九号 4.3 寸仪表回应…"
                model.usesThinkerRide -> "正在连接仪表蓝牙，请在仪表上确认配对并长按向上键（UP）"
                testPattern -> "正在发送动态测试图"
                else -> "等待 CarLife 画面"
            },
        ) }
        sender.execute { session.run() }
    }

    internal fun pauseOutput() {
        autoOutput = false
        cancelHotspotAutoRetry()
        endVehicleNavigation()
        stopOutput()
    }

    private fun endVehicleNavigation() {
        if (needsVehicleNavigation) vehicleBle.stopNavigation()
        needsVehicleNavigation = false
        vehicleNavigationReady = false
        pendingVehicleTarget = null
    }

    private fun stopOutput(message: String = "投屏已停止") {
        val session = output ?: return
        output = null
        session.stop()
        source?.enableInstrument(browserUsesJpeg)
        mutableState.update { it.copy(outputRunning = false, testPattern = false, output = message) }
        releaseForegroundIfIdle()
    }

    internal fun attachPreview(surface: Surface) {
        previewSurface = surface
        source?.let { session ->
            session.attach(surface)
            receiver.execute { session.requestFrame() }
        }
    }

    internal fun setVehicleLabel(value: String) {
        val label = value.trim().take(40)
        settings.edit().putString("vehicle_label", label).apply()
        mutableState.update { it.copy(vehicleLabel = label) }
    }

    private fun savedBrowserScreens() = settings.all.entries.filter { it.key.startsWith("browser_screen_") }
        .sortedBy { it.key }.mapNotNull { it.value as? String }

    private fun recordBrowserScreen(id: String, width: Int, height: Int) {
        val canvas = browserCanvasSize(width, height)
        if (canvas != null && (browserSizingViewer == null || browserSizingViewer == id)) {
            browserSizingViewer = id
            val preferred = "${canvas.first}×${canvas.second}"
            if (settings.getString("browser_preferred_size", null) != preferred) {
                settings.edit().putString("browser_preferred_size", preferred).apply()
                record("浏览器尺寸 ${width}×${height}，下次启动 CarLife 请求 $preferred")
            }
        }
        val key = "browser_screen_$id"
        if (!settings.contains(key) && savedBrowserScreens().size >= 20) return
        val size = "${width}×${height}"
        if (settings.getString(key, null) == size) return
        settings.edit().putString(key, size).apply()
        mutableState.update { it.copy(browserScreens = savedBrowserScreens()) }
    }

    internal fun browserAddress(): Inet4Address? {
        val connectivity = getSystemService(ConnectivityManager::class.java)
        val networks = listOfNotNull(connectivity.activeNetwork) + connectivity.allNetworks
        return networks.distinct().firstNotNullOfOrNull { network ->
            if (connectivity.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) != true) null
            else connectivity.getLinkProperties(network)?.linkAddresses?.map { it.address }
                ?.filterIsInstance<Inet4Address>()?.firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress }
        }
    }

    internal fun startBrowser() {
        val current = source ?: return
        if (state.value.model != InstrumentModel.BROWSER || browser != null) return
        val address = browserAddress()
        if (address == null) {
            record("请先加入 Wi-Fi，再启动局域网接收")
            mutableState.update { it.copy(output = "请先加入 Wi-Fi，再启动局域网接收") }
            return
        }
        try {
            val avc = BrowserAvcFeed()
            val browserBattery = BrowserBatteryCard { batteryCard.frame.value }
            lateinit var session: LanPreviewServer
            session = LanPreviewServer(address, preview::browserFrame,
                touch = { action, x, y -> main.post { if (browser === session) touch(action, x, y) } },
                viewport = { id, w, h -> main.post { if (browser === session) recordBrowserScreen(id, w, h) } },
                frameIntervalMs = 1000L / state.value.fps,
                avc = avc,
                audio = current.browserAudio,
                batteryOverlay = browserBattery::png,
                requestKeyframe = { current.requestFrame() },
                enableJpeg = { main.post {
                    if (browser === session && !browserUsesJpeg) {
                        browserUsesJpeg = true
                        current.enableInstrument(true)
                        record("浏览器回退到 MJPEG")
                    }
                } },
            )
            browser = session
            browserSizingViewer = null
            browserAvc = avc
            mutableState.update { it.copy(browserUrl = session.url, output = "局域网接收已开启") }
        } catch (failure: java.io.IOException) {
            record("局域网接收启动失败：${failure.message}")
            mutableState.update { it.copy(output = "局域网接收启动失败，请检查端口 9888") }
        }
    }

    private fun stopBrowser() {
        val session = browser ?: return
        browser = null
        browserAvc = null
        browserUsesJpeg = false
        session.close()
        source?.enableInstrument(output != null && !state.value.testPattern)
        mutableState.update { it.copy(browserUrl = null) }
    }

    internal fun detachPreview(surface: Surface) {
        if (previewSurface !== surface) return
        previewSurface = null
        source?.attach(null)
    }

    internal fun touch(action: Int, x: Float, y: Float): Boolean {
        val session = source ?: return false
        val touchSettings = state.value
        session.link.setAltTouch(touchSettings.touchAlt, touchSettings.touchAltActionLast)
        val width = session.link.canvasWidth
        val height = session.link.canvasHeight
        if (!session.hasPicture || width <= 0 || height <= 0) return false
        return session.link.touch(action, (x * width).toInt(), (y * height).toInt())
    }

    /** 发车机硬按键给 CarLife（用来驱动它顶栏的返回/设置/主页）。 */
    internal fun carKey(keycode: Int): Boolean {
        val session = source ?: return false
        val ok = session.link.key(keycode)
        record("按键：0x" + Integer.toHexString(keycode).uppercase() + (if (ok) "" else "（通道未就绪）"))
        return ok
    }

    internal fun setFullAmapPending(pending: Boolean) {
        mutableState.update { it.copy(fullAmapPending = pending && it.carLifeRunning) }
    }

    internal fun record(message: String) {
        if (message.isBlank()) return
        android.util.Log.i("CarWithin", message)
        val stamp = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.ROOT).format(java.util.Date())
        val line = "$stamp $message"
        mutableState.update { it.copy(logs = (listOf(line) + it.logs).take(200)) }
        appendLogFile(line)
    }

    private val logFileLock = Any()
    private fun appendLogFile(line: String) {
        synchronized(logFileLock) {
            runCatching {
                val file = java.io.File(filesDir, "carwithin.log")
                if (file.exists() && file.length() > 512 * 1024) {
                    val tail = file.readLines().takeLast(500).joinToString("\n") + "\n"
                    file.writeText(tail)
                }
                file.appendText(line + "\n")
            }
        }
    }

    private var wakeLock: android.os.PowerManager.WakeLock? = null
    private var wifiLock: android.net.wifi.WifiManager.WifiLock? = null

    /** Background projection stalls on MIUI/HyperOS within seconds unless the CPU and Wi-Fi stay awake. */
    private fun holdLocks() {
        if (wakeLock == null) {
            runCatching {
                val power = getSystemService(android.os.PowerManager::class.java)
                wakeLock = power.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "CarWithin:projection").apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }.onFailure { record("唤醒锁申请失败：" + it.message) }
        }
        if (wifiLock == null) {
            runCatching {
                val wifi = applicationContext.getSystemService(android.net.wifi.WifiManager::class.java)
                wifiLock = wifi.createWifiLock(android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF, "CarWithin:projection").apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }.onFailure { record("Wi-Fi 锁申请失败：" + it.message) }
        }
    }

    private fun releaseLocks() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        wifiLock?.let { if (it.isHeld) it.release() }
        wifiLock = null
    }

    private fun keepRunning() {
        holdLocks()
        if (foreground) return
        startService(Intent(this, ProjectionService::class.java))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 0, Intent(this, ProjectionService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_slideshow)
            .setContentTitle("CarWithin")
            .setContentText("车联会话运行中")
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "停止", stop).build())
            .build()
        val mirrorOn = state.value.mirrorScreen
        // 类型不合法（例如漏了 FOREGROUND_SERVICE_MEDIA_PROJECTION 权限）会抛 SecurityException，
        // 直接把 App 打死；这里兜一层，退化成普通前台服务，至少不闪退。
        runCatching {
            if (Build.VERSION.SDK_INT >= 34) {
                var types = android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                if (mirrorOn) types = types or android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                startForeground(1, notification, types)
            } else if (Build.VERSION.SDK_INT >= 29 && mirrorOn) {
                startForeground(1, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            } else {
                startForeground(1, notification)
            }
        }.onFailure {
            record("前台服务类型启动失败：" + it.javaClass.simpleName + " " + (it.message ?: ""))
            runCatching { startForeground(1, notification) }
        }
        foreground = true
    }

    private fun releaseForegroundIfIdle() {
        if (source == null && output == null && foreground) {
            releaseLocks()
            foreground = false
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    override fun onDestroy() {
        main.removeCallbacks(retryAntBattery)
        main.removeCallbacks(stopBatteryDiscoveryTask)
        cancelHotspotAutoRetry()
        hotspotAttempt++
        hotspotDiscovery?.shutdownNow()
        hotspotDiscovery = null
        thinkerRideScanner.stop()
        easyConnBleScanner.stop()
        easyConnBleLink?.close()
        easyConnBleLink = null
        batteryHistory.stop()
        stopBrowser()
        xiaoha.stop()
        bms.stopScan()
        bms.disconnect()
        output?.stop()
        output = null
        val session = source
        source = null
        session?.close()
        vehicleBle.close()
        p2p.close()
        receiver.shutdownNow()
        sender.shutdown()
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun carWithPhysicalOutput(): android.media.AudioDeviceInfo? {
        val audio = getSystemService(android.media.AudioManager::class.java)
        val outputs = audio.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS)
        val externalTypes = setOf(
            android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            android.media.AudioDeviceInfo.TYPE_BLE_HEADSET,
            android.media.AudioDeviceInfo.TYPE_BLE_SPEAKER,
            android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET,
            android.media.AudioDeviceInfo.TYPE_USB_HEADSET,
        )
        return outputs.firstOrNull { it.type in externalTypes }
            ?: outputs.firstOrNull { it.type == android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
    }

    private inner class CarLifeSession(fps: Int, requestedWidth: Int, requestedHeight: Int, wifiSound: Boolean,
                                       private val host: LocalCarLifeHost?,
                                       private val retryStarterRestart: Boolean) : CarLifeLink.Callback, H264Decoder.Listener {
        val browserAudio = if (wifiSound) BrowserAudioFeed() else null
        // Xiaomi CarWith and vivo Jovi InCar (com.vivo.car.networking) both register a loopback AudioMix
        // on USAGE_MEDIA for the CarLife session, so our replay must opt out and pick a real output.
        private val physicalOutput: (() -> android.media.AudioDeviceInfo?)? =
            if (host == LocalCarLifeHost.XIAOMI || host == LocalCarLifeHost.VIVO_JOVI) ::carWithPhysicalOutput else null
        private val mediaAudio = CarLifeAudio(browserAudio, navigation = false, excludeFromCapture = physicalOutput != null, physicalOutput = physicalOutput)
        private val navigationAudio = CarLifeAudio(null, navigation = true, excludeFromCapture = physicalOutput != null, physicalOutput = physicalOutput)

        override fun onAudioFormat(navigation: Boolean, rate: Int, channels: Int, format: Int) {
            (if (navigation) navigationAudio else mediaAudio).configure(rate, channels, format)
        }

        override fun onAudioFrame(navigation: Boolean, data: ByteArray, aac: Boolean) {
            (if (navigation) navigationAudio else mediaAudio).accept(data, aac)
        }

        override fun onAudioStopped(navigation: Boolean, pause: Boolean) {
            val audio = if (navigation) navigationAudio else mediaAudio
            if (pause) audio.pause() else audio.reset()
        }
        val link = CarLifeLink(this, requestedWidth, requestedHeight, fps).apply {
            // Xiaomi CarWith announces 4.1 and keeps the media channels closed until the version
            // handshake; OPPO Car+ keeps the verified 4.0 / open-everything-first behaviour.
            host?.let { configureHost(it.protocolMinor, it.defersChannels, it.officialDeviceInfo) }
        }
        private val surfaceDecoder = SurfaceAvcDecoder(main)
        private var instrumentDecoder: H264Decoder? = null
        private var instrumentSurfaceDecoder: SurfaceAvcDecoder? = null
        private var instrumentSurface: Surface? = null
        private var instrumentWaitingForKey = false
        private var sps: ByteArray? = null
        private var pps: ByteArray? = null
        private var received = 0L
        private var lastReceived = 0L
        private var lastRendered = 0L
        private var lastSurfaceRendered = 0L
        private var lastSurfaceDecoder: SurfaceAvcDecoder? = null
        private var lastRequested = 0L
        @Volatile private var canvas = requestedWidth to requestedHeight
        private var width = requestedWidth
        private var height = requestedHeight
        private var lastPts = 0L
        private var lastReport = 0L
        private var closed = false
        @Volatile var hasPicture = false
            private set

        override fun onState(message: String) = dispatch {
            mutableState.update { it.copy(source = message) }
            record(message)
        }

        @Synchronized
        override fun onVideoInit(width: Int, height: Int, fps: Int) {
            if (width !in 16..3840 || height !in 16..2160) {
                dispatch { finishSource(this, "收到不支持的 CarLife 画布 " + width + "×" + height) }
                return
            }
            this.width = width
            this.height = height
            canvas = width to height
            dispatch { mutableState.update { it.copy(width = width, height = height) } }
            onState("CarLife 已协商 " + width + "×" + height + " · " + fps + " FPS，等待画面")
        }

        @Synchronized
        override fun onVideoFrame(data: ByteArray, timestampSec: Long) {
            if (closed) return
            try {
                val bytes = Avc.annexB(data)
                lastPts = maxOf(lastPts + 1, SystemClock.elapsedRealtimeNanos() / 1000)
                received++
                val key = Avc.hasNal(bytes, 5)
                sps = Avc.parameterSet(bytes, 7) ?: sps
                pps = Avc.parameterSet(bytes, 8) ?: pps
                if (key && sps != null && pps != null && !hasPicture) {
                    hasPicture = true
                    dispatch {
                        mutableState.update { it.copy(pictureReady = true) }
                        record("CarLife 已接收首个完整关键帧")
                    }
                }
                browserAvc?.offer(bytes, key, sps, pps, width, height, lastPts)
                surfaceDecoder.feed(bytes, key, sps, pps, lastPts, width, height)
                feedInstrument(bytes, key)
                report()
            } catch (error: Exception) {
                dispatch { finishSource(this, "CarLife 视频格式异常 · " + error.message) }
            }
        }

        private val startedAt = SystemClock.elapsedRealtime()

        override fun onClosed(reason: String) = dispatch {
            val starterRestarted = retryStarterRestart && SystemClock.elapsedRealtime() - startedAt < 15000 &&
                reason.startsWith("视频通道断开")
            if (starterRestarted) {
                record("三星 CarLife 启动后重置连接，正在重连一次")
                stopBrowser()
                close()
                connectCarLifeSource(host, retryStarterRestart = false)
            } else finishSource(this, reason)
        }
        override fun onDecoderReady(width: Int, height: Int) = Unit
        override fun onDecoderError(message: String) = dispatch {
            stopOutput("仪表转码失败 · " + message)
            record(message)
        }

        override fun onBitmap(bitmap: Bitmap) = preview.update(bitmap)
        override fun onFrameRendered(totalFrames: Long, luminance: Int) = Unit

        @Synchronized
        fun attach(surface: Surface?) {
            if (!closed) surfaceDecoder.attach(surface)
        }

        fun requestFrame() {
            if (!link.isClosed) link.requestKeyframe()
        }

        fun canvasSize(): Pair<Int, Int> = canvas

        @Synchronized
        fun setInstrumentSurface(surface: Surface) {
            if (closed || instrumentSurface === surface) return
            instrumentSurface = surface
            // The GPU path owns the video: release the CPU decoder so only one decoder
            // is pulling the same CarLife stream.
            instrumentDecoder?.release()
            instrumentDecoder = null
            instrumentWaitingForKey = false
            instrumentSurfaceDecoder?.closeCodec()
            val decoder = SurfaceAvcDecoder(main)
            decoder.attach(surface)
            instrumentSurfaceDecoder = decoder
            preview.clear()
            receiver.execute { requestFrame() }
        }

        @Synchronized
        fun clearInstrumentSurface(surface: Surface) {
            if (instrumentSurface !== surface) return
            instrumentSurface = null
            instrumentSurfaceDecoder?.closeCodec()
            instrumentSurfaceDecoder = null
        }

        @Synchronized
        fun enableInstrument(enabled: Boolean) {
            if (enabled) {
                if (instrumentDecoder != null || instrumentSurfaceDecoder != null) return
                instrumentDecoder = H264Decoder(this)
                instrumentWaitingForKey = true
                preview.clear()
                receiver.execute { requestFrame() }
            } else {
                if (instrumentDecoder == null && instrumentSurfaceDecoder == null) return
                instrumentDecoder?.release()
                instrumentDecoder = null
                instrumentWaitingForKey = false
                instrumentSurfaceDecoder?.closeCodec()
                instrumentSurfaceDecoder = null
                instrumentSurface = null
                preview.clear()
            }
        }

        private fun feedInstrument(bytes: ByteArray, key: Boolean) {
            instrumentSurfaceDecoder?.let { decoder ->
                decoder.feed(bytes, key, sps, pps, lastPts, width, height)
                return
            }
            val decoder = instrumentDecoder ?: return
            var frame = bytes
            if (instrumentWaitingForKey) {
                if (!key) return
                val serial = sps ?: return
                val picture = pps ?: return
                frame = Avc.join(Avc.join(serial, picture), bytes)
                instrumentWaitingForKey = false
            }
            decoder.feed(frame, 0, frame.size, lastPts, width, height)
        }

        private fun report() {
            val now = SystemClock.elapsedRealtime()
            if (lastReport == 0L) {
                lastReport = now
                return
            }
            val duration = now - lastReport
            if (duration < 1000) return
            val rendered = surfaceDecoder.framesRendered
            val actualWidth = surfaceDecoder.width.takeIf { it > 0 } ?: width
            val actualHeight = surfaceDecoder.height.takeIf { it > 0 } ?: height
            val projection = instrumentSurfaceDecoder
            val surfaceRendered = projection?.framesRendered ?: 0L
            val surfaceDelta = if (projection === lastSurfaceDecoder) surfaceRendered - lastSurfaceRendered else 0L
            val description = String.format(
                java.util.Locale.ROOT,
                "CarLife %d×%d · 接收 %.1f / 预览 %.1f FPS",
                actualWidth, actualHeight,
                (received - lastReceived) * 1000.0 / duration,
                (rendered - lastRendered) * 1000.0 / duration,
            ) + if (projection != null) String.format(java.util.Locale.ROOT, " / 投屏 %.1f FPS", surfaceDelta * 1000.0 / duration) else ""
            lastReport = now
            lastReceived = received
            lastRendered = rendered
            lastSurfaceDecoder = projection
            lastSurfaceRendered = surfaceRendered
            android.util.Log.i("CarWithinPreview", description + " · 解码输入丢帧 " + surfaceDecoder.dropped +
                (projection?.let { " · 投屏解码丢帧 " + it.dropped } ?: ""))
            dispatch { mutableState.update { it.copy(source = description, width = actualWidth, height = actualHeight) } }
            if ((surfaceDecoder.needsKeyFrame || projection?.needsKeyFrame == true) && now - lastRequested >= 3000) {
                lastRequested = now
                receiver.execute { requestFrame() }
            }
        }

        private fun dispatch(block: () -> Unit) {
            main.post { if (source === this) block() }
        }

        @Synchronized
        fun close() {
            closed = true
            link.stop()
            mediaAudio.close()
            navigationAudio.close()
            surfaceDecoder.closeCodec()
            instrumentDecoder?.release()
            instrumentDecoder = null
            instrumentSurfaceDecoder?.closeCodec()
            instrumentSurfaceDecoder = null
            instrumentSurface = null
            preview.clear()
        }
    }

    companion object {
        private const val CHANNEL = "projection"
        private const val STOP = "com.example.carwithin.STOP_PROJECTION"
    }
}
