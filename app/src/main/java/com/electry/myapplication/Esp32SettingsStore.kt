package com.electry.myapplication

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.electry.myapplication.ble.BleProtocol
import com.electry.myapplication.ble.FirmwareEdition
import com.electry.myapplication.ble.RoomConfig

/**
 * ESP32 相关的 App 侧偏好：「是否同步电池配色」+「要查询的宿舍房间」。
 *
 * 持久化在 SharedPreferences：用户关掉配色同步后，重启 App / 换主题都不会再把颜色
 * 推给硬件，屏幕保持固件自带的默认白。
 *
 * 房间设置单独有个 [roomConfigured] 标记，用来区分两种状态：
 *  - false：用户从没在 App 里设过 → 连接时**不下发**，硬件沿用自己 NVS/编译期里的房间，
 *           App 只把硬件回显的值显示出来（[adoptHardwareRoom]）。这样刷了别的房间的
 *           固件不会被 App 的默认值悄悄覆盖。
 *  - true ：用户在 App 里设过 → 连接时自动下发一次，保证 App 和硬件一致。
 *
 * 注意这里只决定"App 要不要让硬件跟随"，颜色值本身仍然只有一个来源 ——
 * 主页电池的液面颜色（BatteryLiquidStyle）。不提供手动选色。
 */
object Esp32SettingsStore {
    private const val PREFS_NAME = "dorm_esp32"
    private const val KEY_COLOR_SYNC = "color_sync"
    private const val KEY_AMBIENT_BRIGHT = "amb_bright"
    private const val KEY_AMBIENT_ENABLED = "amb_on"
    private const val KEY_AMBIENT_FLOW_AMP = "amb_flow_amp"
    private const val KEY_AMBIENT_FLOW_MS = "amb_flow_ms"
    private const val KEY_AMBIENT_HUE = "amb_hue"
    private const val KEY_AMBIENT_REVERSE = "amb_rev"
    private const val KEY_ROOM_BUILDING = "room_bld"
    // key 名沿用历史上的 "room_flr"：改了会让已经存过的房间设置全部丢失。
    // 它存的是协议中间那位「编号」，不是楼层。
    private const val KEY_ROOM_FLOOR = "room_flr"
    private const val KEY_ROOM_NUMBER = "room_no"
    private const val KEY_ROOM_CONFIGURED = "room_set"
    private const val KEY_DORM_CAPACITY = "dorm_cap_kwh"
    private const val KEY_FIRMWARE_EDITION = "fw_edition"

    /**
     * 液面贴合方式（"shell" / "gap"）。**同名 key 在固件 NVS 里也有一份**，
     * 这里存的是 App 视角的"上次选的是哪个"，用于离线时界面回显。
     */
    private const val KEY_LIQUID_FIT = "liquid_fit"
    /* WiFi 凭证：设备端连的是哪个网（2026-12-08）。
     * 密码只存在 App 私有 SharedPreferences 里，**从不回读固件**；
     * SSID 以固件回显为准（换手机/重装 App 也能看到设备实际连的网络）。 */
    private const val KEY_WIFI_SSID = "wifi_ssid"
    private const val KEY_WIFI_PASS = "wifi_pass"

    private lateinit var prefs: SharedPreferences

    /** 默认开：历史行为就是连接即同步，保持老用户习惯不变 */
    private var _colorSync by mutableStateOf(true)

    /** 是否把 App 液面颜色同步到硬件。false 时硬件显示固件默认白。 */
    val colorSync: Boolean get() = _colorSync

    /**
     * 底部氛围灯亮度（0~100，线性占空比）。默认 [BleProtocol.AMBIENT_BRIGHT_DEFAULT]，
     * 与固件 AMB_BRIGHT_PCT 一致。
     *
     * 为什么存在 App 而不是只认硬件回显：这盏灯没有"必须和硬件一致"的物理约束
     * （不像屏幕亮度，改完立刻要看效果），App 把它当普通偏好处理即可 ——
     * 存本地、连接时推一次、固件那边也存 NVS，两边同时掉电保持。
     * 设备换手机/重刷固件后，App 的值会重新覆盖回去，行为可预期。
     */
    private var _ambientBright by mutableStateOf(BleProtocol.AMBIENT_BRIGHT_DEFAULT)

    val ambientBright: Int get() = _ambientBright

    /**
     * 「播放音乐时开启氛围灯」总开关。默认 true —— 这盏灯此前一直是进媒体页就亮，
     * 默认关掉等于悄悄改了老用户的行为；想关的人自己关一次，之后一直记得。
     *
     * 实现上没有对应的固件寄存器：关就是把亮度下发成 0。固件收到 0 会补一帧全黑
     * 然后彻底停发，灯不亮、也不占 CPU，效果与"总开关"完全一致，但不用新增协议
     * 指令（`amb_bright` 一条就够，少一次固件改动就少一次烧录）。
     */
    private var _ambientEnabled by mutableStateOf(true)

    val ambientEnabled: Boolean get() = _ambientEnabled

    /* ── 流光口味参数（2026-11-29）────────────────────────────────────────
     *
     * 全部由 App 说了算：本地存一份、连接时推一次、固件也写 NVS。
     * 理由和亮度一样 —— 这盏灯没有"必须从硬件读回"的物理约束，
     * App 当唯一权威来源，两边状态就不会打架。
     *
     * 默认值必须和固件 ambient_light.h 的 DEF 一致（24% / 3700ms / ±12°），
     * 否则第一次连上就会把固件的手工调参结果改掉。 */

    /** 亮度起伏百分比（0~60）。0 = 纯色不动。 */
    private var _ambientFlowAmp by mutableStateOf(BleProtocol.AMBIENT_FLOW_AMP_DEFAULT)
    val ambientFlowAmp: Int get() = _ambientFlowAmp

    /** 一个波长走完一趟的毫秒数（1500~6000），越大越慢。 */
    private var _ambientFlowMs by mutableStateOf(BleProtocol.AMBIENT_FLOW_MS_DEFAULT)
    val ambientFlowMs: Int get() = _ambientFlowMs

    /** 色相摆动幅度（0~40 度）。0 = 只流亮度不变色。 */
    private var _ambientHue by mutableStateOf(BleProtocol.AMBIENT_HUE_DEFAULT)
    val ambientHue: Int get() = _ambientHue

    /** 灯带方向反转（数据链头尾对调）。装反了用这个纠正，不用重新接线。 */
    private var _ambientReverse by mutableStateOf(false)
    val ambientReverse: Boolean get() = _ambientReverse

    /**
     * 真正该下发给固件的亮度：开关关着就是 0，开着才是滑块上的值。
     * 连接时自动补推、以及用户拨开关，都走这一个口子，避免两处逻辑漂移。
     */
    val ambientEffectiveBright: Int get() = if (_ambientEnabled) _ambientBright else 0

    /**
     * 当前显示的房间设置。未连接且从没设过时是出厂默认值（与固件一致），
     * 连上后会由 [adoptHardwareRoom] 换成硬件实际值。
     * 注意 [RoomConfig.building] 是原始楼栋号，不是映射后的提交值。
     */
    private var _room by mutableStateOf(RoomConfig())

    val room: RoomConfig get() = _room

    /** 用户是否在 App 里设过房间（决定连接时要不要下发） */
    private var _roomConfigured by mutableStateOf(false)

    val roomConfigured: Boolean get() = _roomConfigured

    /**
     * 宿舍电量容量上限（度）：剩余百分比的除数。
     *
     * 为什么要做成可调：固件里的容量是编译期常量（有的板子是 200，有的是 80），
     * 而 `percent` 只是 `kwh / 容量` 的产物。用户宿舍的真实额度一旦和固件对不上，
     * 主页液面和数字就整体偏移。现在 App 自己按这个值现算，改完立刻生效，
     * 不必为了改一个数字重烧固件。
     *
     * 默认 [BleProtocol.DORM_CAPACITY_KWH]（80 度），老用户行为不变。
     */
    private var _dormCapacityKwh by mutableStateOf(BleProtocol.DORM_CAPACITY_KWH)

    val dormCapacityKwh: Float get() = _dormCapacityKwh

    /**
     * 上一次连上的那台设备烧的是哪一版固件（江夏版 / 社区版）。
     *
     * **为什么要落盘、而且断开后不清**：两版固件的界面语义不一样 —— 江夏版讲"度数 / 预计天数"，
     * 社区版根本没有"度"这个实体（电量来自板载电池的百分比）。如果只在连接后才切语义、
     * 断开就退回默认，用户每次冷启动都会先看到一屏"江夏版语义"，等连上再跳变。
     * 所以这里把"上次是哪一版"记住：没连设备时**沿用上一次的语义**，
     * 真连上一台新设备后由 hello / data 帧的 `ed` 改写（并重新落盘）。
     */
    private var _firmwareEdition by mutableStateOf(FirmwareEdition.UNKNOWN)

    val firmwareEdition: FirmwareEdition get() = _firmwareEdition

    /**
     * 液面贴合方式：[BleProtocol.FIT_SHELL]（贴着外壳）/ [BleProtocol.FIT_GAP]（留间距）。
     *
     * 语义与颜色同步不同：这是"屏幕上那一圈黑边有多宽"的**几何**开关，
     * 不像亮度必须盯着实体屏调，也不像房间必须在固件里联网才有意义。
     * 所以 App 存一份当权威、连上就补推一次，同时**采纳固件回显**
     * （[adoptLiquidFit]）—— 用 GPIO 之外的途径改过、或换了台设备，
     * 界面显示的仍然是硬件真实值。
     */
    private var _liquidFit by mutableStateOf(BleProtocol.LIQUID_FIT_DEFAULT)

    val liquidFit: String get() = _liquidFit

    /**
     * 设备连接的 WiFi（2026-12-08 从固件里的 `#define BATTERY_WIFI_SSID` 挪到这里）。
     *
     * [_wifiSsid] 以**固件回显为准**：data 帧的 `ssid` 字段会覆盖它，
     * 这样换手机、重装 App、或者用别的方式改过设备，界面显示的仍是设备实际连的网络。
     *
     * [_wifiPass] 只存在 App 本地：固件从不上传密码（没有这个必要，
     * 而且多一处明文落盘就多一处泄露面）。它的用途是"再点开这张卡时
     * 密码框不是空的"，用户不改密码就不用重打一遍。
     */
    private var _wifiSsid by mutableStateOf("")

    val wifiSsid: String get() = _wifiSsid

    private var _wifiPass by mutableStateOf("")

    val wifiPass: String get() = _wifiPass

    fun init(context: Context) {
        if (::prefs.isInitialized) return
        prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        _firmwareEdition =
            FirmwareEdition.fromTag(prefs.getString(KEY_FIRMWARE_EDITION, null))
                ?: FirmwareEdition.UNKNOWN
        _colorSync = prefs.getBoolean(KEY_COLOR_SYNC, true)
        _ambientBright = prefs.getInt(KEY_AMBIENT_BRIGHT, BleProtocol.AMBIENT_BRIGHT_DEFAULT)
            .coerceIn(BleProtocol.AMBIENT_BRIGHT_MIN, BleProtocol.AMBIENT_BRIGHT_MAX)
        _ambientEnabled = prefs.getBoolean(KEY_AMBIENT_ENABLED, true)
        _ambientFlowAmp = prefs.getInt(KEY_AMBIENT_FLOW_AMP, BleProtocol.AMBIENT_FLOW_AMP_DEFAULT)
            .coerceIn(BleProtocol.AMBIENT_FLOW_AMP_MIN, BleProtocol.AMBIENT_FLOW_AMP_MAX)
        _ambientFlowMs = prefs.getInt(KEY_AMBIENT_FLOW_MS, BleProtocol.AMBIENT_FLOW_MS_DEFAULT)
            .coerceIn(BleProtocol.AMBIENT_FLOW_MS_MIN, BleProtocol.AMBIENT_FLOW_MS_MAX)
        _ambientHue = prefs.getInt(KEY_AMBIENT_HUE, BleProtocol.AMBIENT_HUE_DEFAULT)
            .coerceIn(BleProtocol.AMBIENT_HUE_MIN, BleProtocol.AMBIENT_HUE_MAX)
        _ambientReverse = prefs.getBoolean(KEY_AMBIENT_REVERSE, false)
        _dormCapacityKwh = prefs.getFloat(KEY_DORM_CAPACITY, BleProtocol.DORM_CAPACITY_KWH)
            .coerceIn(BleProtocol.DORM_CAPACITY_MIN_KWH, BleProtocol.DORM_CAPACITY_MAX_KWH)
        _roomConfigured = prefs.getBoolean(KEY_ROOM_CONFIGURED, false)
        _liquidFit = BleProtocol.parseLiquidFit(prefs.getString(KEY_LIQUID_FIT, null))
            ?: BleProtocol.LIQUID_FIT_DEFAULT
        _wifiSsid = prefs.getString(KEY_WIFI_SSID, "").orEmpty()
        _wifiPass = prefs.getString(KEY_WIFI_PASS, "").orEmpty()
        _room = RoomConfig(
            building = prefs.getInt(KEY_ROOM_BUILDING, _room.building),
            code = prefs.getInt(KEY_ROOM_FLOOR, _room.code),
            room = prefs.getInt(KEY_ROOM_NUMBER, _room.room),
        )
    }

    fun setColorSync(value: Boolean) {
        _colorSync = value
        if (::prefs.isInitialized) {
            prefs.edit().putBoolean(KEY_COLOR_SYNC, value).apply()
        }
    }

    /**
     * 记录上一次连上的固件版本（落盘）。
     *
     * 只有真的从 hello / data 帧认出来时才调用 —— 换设备、重连同一台都会走到这里；
     * 断开与冷启动**不会**把它改回 UNKNOWN，界面就一直沿用上一次的语义。
     */
    fun setFirmwareEdition(value: FirmwareEdition) {
        if (value == _firmwareEdition) return
        _firmwareEdition = value
        if (::prefs.isInitialized) {
            prefs.edit().putString(KEY_FIRMWARE_EDITION, value.tag).apply()
        }
    }

    /** 记录并持久化氛围灯亮度。实际下发由调用方负责（未连接时下次连上自动补推）。 */
    fun setAmbientBright(value: Int) {
        val v = value.coerceIn(BleProtocol.AMBIENT_BRIGHT_MIN, BleProtocol.AMBIENT_BRIGHT_MAX)
        if (v == _ambientBright) return
        _ambientBright = v
        if (::prefs.isInitialized) {
            prefs.edit().putInt(KEY_AMBIENT_BRIGHT, v).apply()
        }
    }

    /** 记录「播放音乐时开启氛围灯」。实际下发由调用方负责（走 [ambientEffectiveBright]）。 */
    fun setAmbientEnabled(value: Boolean) {
        _ambientEnabled = value
        if (::prefs.isInitialized) {
            prefs.edit().putBoolean(KEY_AMBIENT_ENABLED, value).apply()
        }
    }

    /* 下面四个 setter 都是"只落本地"，下发由调用方负责 ——
     * 和 setAmbientBright 同一个约定，未连接时下次连上自动补推。 */

    fun setAmbientFlowAmp(value: Int) {
        val v = value.coerceIn(BleProtocol.AMBIENT_FLOW_AMP_MIN, BleProtocol.AMBIENT_FLOW_AMP_MAX)
        if (v == _ambientFlowAmp) return
        _ambientFlowAmp = v
        if (::prefs.isInitialized) prefs.edit().putInt(KEY_AMBIENT_FLOW_AMP, v).apply()
    }

    fun setAmbientFlowMs(value: Int) {
        val v = value.coerceIn(BleProtocol.AMBIENT_FLOW_MS_MIN, BleProtocol.AMBIENT_FLOW_MS_MAX)
        if (v == _ambientFlowMs) return
        _ambientFlowMs = v
        if (::prefs.isInitialized) prefs.edit().putInt(KEY_AMBIENT_FLOW_MS, v).apply()
    }

    fun setAmbientHue(value: Int) {
        val v = value.coerceIn(BleProtocol.AMBIENT_HUE_MIN, BleProtocol.AMBIENT_HUE_MAX)
        if (v == _ambientHue) return
        _ambientHue = v
        if (::prefs.isInitialized) prefs.edit().putInt(KEY_AMBIENT_HUE, v).apply()
    }

    fun setAmbientReverse(value: Boolean) {
        if (value == _ambientReverse) return
        _ambientReverse = value
        if (::prefs.isInitialized) prefs.edit().putBoolean(KEY_AMBIENT_REVERSE, value).apply()
    }

    /** 记录宿舍电量容量上限（度）。重算百分比由调用方负责（见 BleManager.recalcDormPercent）。 */
    fun setDormCapacityKwh(value: Float) {
        val v = value.coerceIn(BleProtocol.DORM_CAPACITY_MIN_KWH, BleProtocol.DORM_CAPACITY_MAX_KWH)
        if (v == _dormCapacityKwh) return
        _dormCapacityKwh = v
        if (::prefs.isInitialized) prefs.edit().putFloat(KEY_DORM_CAPACITY, v).apply()
    }

    /** 记录并持久化液面贴合方式。实际下发由调用方负责（未连接时下次连上自动补推）。 */
    fun setLiquidFit(value: String) {
        val v = BleProtocol.parseLiquidFit(value) ?: BleProtocol.LIQUID_FIT_DEFAULT
        if (v == _liquidFit) return
        _liquidFit = v
        if (::prefs.isInitialized) prefs.edit().putString(KEY_LIQUID_FIT, v).apply()
    }

    /**
     * 采纳固件回显的液面贴合方式（data 帧 / ack.msg）。
     *
     * 与房间的 [adoptHardwareRoom] 不同，这里**没有"用户设过就别采纳"的门槛**：
     * 用户点了之后 App 也会把新值写进本地，两边本来就该一致；真正需要纠偏的场景
     * 是"换了一台设备"或"固件被别的途径改过"，此时硬件才是真相。
     */
    fun adoptLiquidFit(value: String) {
        val v = BleProtocol.parseLiquidFit(value) ?: return
        if (v == _liquidFit) return
        _liquidFit = v
        if (::prefs.isInitialized) prefs.edit().putString(KEY_LIQUID_FIT, v).apply()
    }

    /**
     * 记录用户填的 WiFi 凭证。实际下发由调用方负责
     * （未连接时只存本地，下次连上补推）。
     *
     * SSID 与密码都按协议上限截断：固件的缓冲就那么大，
     * 超长部分会在 BLE 那一层被截掉，不如在这里截、让界面显示的和设备上的一致。
     */
    fun setWifi(ssid: String, pass: String) {
        val s = BleProtocol.takeUtf8Bytes(ssid.trim(), BleProtocol.WIFI_SSID_MAX)
        val p = BleProtocol.takeUtf8Bytes(pass.trim(), BleProtocol.WIFI_PASS_MAX)
        if (s == _wifiSsid && p == _wifiPass) return
        _wifiSsid = s
        _wifiPass = p
        if (::prefs.isInitialized) {
            prefs.edit()
                .putString(KEY_WIFI_SSID, s)
                .putString(KEY_WIFI_PASS, p)
                .apply()
        }
    }

    /**
     * 采纳固件回显的 SSID（data 帧 / ack.msg）。硬件才是真相 ——
     * 设备连的可能是别人配过的网络，App 这边只跟着显示，不反向覆盖。
     * 密码不动：固件不会告诉我们密码。
     */
    fun adoptWifiSsid(ssid: String?) {
        val s = BleProtocol.takeUtf8Bytes(
            ssid?.trim().orEmpty(),
            BleProtocol.WIFI_SSID_MAX,
        )
        if (s.isEmpty() || s == _wifiSsid) return
        _wifiSsid = s
        if (::prefs.isInitialized) prefs.edit().putString(KEY_WIFI_SSID, s).apply()
    }

    /**
     * 用户在界面上改了房间：记下来 + 标记"已配置"。
     * 实际下发由调用方负责（未连接时只存本地，下次连接自动推）。
     */
    fun setRoom(value: RoomConfig) {
        _room = value
        _roomConfigured = true
        if (::prefs.isInitialized) {
            prefs.edit()
                .putInt(KEY_ROOM_BUILDING, value.building)
                .putInt(KEY_ROOM_FLOOR, value.code)
                .putInt(KEY_ROOM_NUMBER, value.room)
                .putBoolean(KEY_ROOM_CONFIGURED, true)
                .apply()
        }
    }

    /**
     * 采纳硬件回显的房间：**只在用户没在 App 里设过时生效**，且不改变
     * [roomConfigured]，所以不会导致"连上就把 App 默认值推回硬件"。
     *
     * 值会写入本地缓存 —— 下次冷启动即便还没连上，显示的也是上次硬件的真实房间，
     * 而不是出厂默认值。
     */
    fun adoptHardwareRoom(value: RoomConfig) {
        if (_roomConfigured) return
        if (_room == value) return
        _room = value
        if (::prefs.isInitialized) {
            prefs.edit()
                .putInt(KEY_ROOM_BUILDING, value.building)
                .putInt(KEY_ROOM_FLOOR, value.code)
                .putInt(KEY_ROOM_NUMBER, value.room)
                .apply()
        }
    }
}
