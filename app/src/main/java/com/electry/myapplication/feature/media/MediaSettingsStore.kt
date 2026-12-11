package com.electry.myapplication.feature.media

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * 媒体中继的偏好项（清单 E6 要求放进既有设置体系，不新开设置页）。
 *
 * 与其它 Store 一样：SharedPreferences 落盘 + `mutableStateOf` 触发重组。
 * 之所以单独一个 prefs 文件而不是塞进 `dorm_theme`，是因为这一组只在媒体功能里读写，
 * 混进去以后清理配置（比如用户想重置媒体设置）会连带把主题一起清掉。
 */
object MediaSettingsStore {
    private const val PREFS_NAME = "media_relay"
    private const val DEFAULT_INTERVAL_MS = 3_000L

    private lateinit var prefs: SharedPreferences

    /*
     * 「媒体来源」曾经是这里的一个设置项（自动 / 锁死某个 App）。
     * 2026-11-23 按用户要求删掉：实际使用中永远是"自动跟正在播放的那个"，
     * 锁死反而会在切到别的播放器时让人以为中继坏了。选会话逻辑见
     * `NowPlayingBridge.pickTarget`。落盘键 `pinnedPackage` 变成孤儿键，留着无害。
     */

    /**
     * 「断线自动重连」曾经是这里的一个开关（`autoReconnect`），2026-11-23 与界面上
     * 那个 Switch 一起删掉了：中继的唯一用途就是"人躺着按热键"，没人会主动关它，
     * 留成选项只是多一行要读的说明。重连现在无条件执行，退避见
     * `MediaRelayService.scheduleReconnect`。落盘键 `autoReconnect` 成孤儿键，无害。
     */

    /**
     * 状态帧的主动上报间隔（毫秒）—— 用户在界面上看到的名字是「状态同步频率」。
     *
     * 它只决定**多久校准一次**（进度/音量/标题），不再决定屏上进度条走得多细：
     * 2026-12-04 起，摆件端自己按毫秒推进进度条，状态帧只用来对表（大偏差
     * 直接贴、小偏差几百毫秒内吸收）。所以调到 10 秒也不会"一卡一卡"，
     * 只影响拖动进度条之后屏上追过去的快慢（seek 有独立的立即补帧，见
     * `MediaRepository` 的 SEEK_JUMP_MS）。
     *
     * 默认 3 秒保留：频率越高越费电，3 秒是"够跟手"和"别一直占着 BLE"的折中。
     */
    private var _reportIntervalMs by mutableStateOf(DEFAULT_INTERVAL_MS)
    val reportIntervalMs: Long get() = _reportIntervalMs

    /** 可选的三档，按"间隔由短到长"排列（即频率从高到低） */
    val INTERVAL_OPTIONS: List<Long> = listOf(3_000L, 5_000L, 10_000L)

    /**
     * 屏上歌词字体，见 [LyricFont]。
     *
     * 只影响手机渲染出来的那张位图，固件完全不知道 —— 协议、`hold`、上屏时刻
     * 一律不变。换字体后 `MediaRepository` 会主动把**当前这一句**重发一次
     * （缓存键里带字体 id），不用等切歌。入口在 `MediaScreen` 的「歌词字体」下拉
     * （八款全在，无说明文字）。
     *
     * ⚠️ 别为了省体积删 `assets/fonts/` 里的字体文件：`createFromAsset` 找不到会
     * 静默回退系统黑体，屏上不报错但字形全变。
     */
    private var _lyricFont by mutableStateOf(LyricFont.HEI)
    val lyricFont: LyricFont get() = _lyricFont

    /*
     * 歌词位深曾经是这里的一个设置项（「歌词画质」，1bpp / 2bpp / 4bpp）。
     * 2026-11-19 整块删除，固定 4bpp（`MediaProtocol.TEXT_BPP`）：
     * 加了时间轴调度 + 固件预存之后，传输耗时不再是瓶颈（图提前躺在设备缓存里，
     * 换句只由本地时钟触发），4bpp 的 10 KB 换来抗锯齿的笔画质量，
     * 实测"歌词完全对上"——那两档没有存在理由了。
     *
     * 落盘键 `media_relay/textBpp` 也就没人读了；不用清理，SharedPreferences
     * 里留一个孤儿键无害。
     */

    fun intervalLabel(ms: Long): String = when (ms) {
        3_000L -> "较高（3 秒）"
        5_000L -> "适中（5 秒）"
        10_000L -> "较低（10 秒）"
        else -> "${ms / 1000} 秒"
    }

    fun init(context: Context) {
        if (::prefs.isInitialized) return
        prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        _reportIntervalMs = prefs.getLong("reportIntervalMs", DEFAULT_INTERVAL_MS)
            .takeIf { it in INTERVAL_OPTIONS } ?: DEFAULT_INTERVAL_MS
        _lyricFont = LyricFont.fromId(prefs.getString("lyricFont", null))
    }

    fun setReportIntervalMs(ms: Long) {
        val v = ms.takeIf { it in INTERVAL_OPTIONS } ?: return
        if (_reportIntervalMs == v) return
        _reportIntervalMs = v
        if (::prefs.isInitialized) prefs.edit().putLong("reportIntervalMs", v).apply()
    }

    fun setLyricFont(font: LyricFont) {
        if (_lyricFont == font) return
        _lyricFont = font
        if (::prefs.isInitialized) prefs.edit().putString("lyricFont", font.id).apply()
    }
}
