package com.electry.myapplication

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.abs

/**
 * 历史采样分两类，**各存各的**，绝不混在一起：
 *
 *   [UsageKind.DORM_KWH]    江夏版：宿舍剩余电量（度）。数据来自电表接口。
 *   [UsageKind.BATTERY_PCT] 社区版：机身电池剩余百分比（%）。数据来自板载 ADC。
 *
 * 为什么要分两份：一台设备刷两种固件是很正常的事（先刷江夏版试用，再刷社区版装到别处），
 * 如果共用一份历史，度数 54.4 和百分比 68 会进同一条时间轴，柱子量程会被
 * 「80 度」和「100%」两种量纲来回撕，图就没法看了。
 * 分开之后，插江夏版设备看到宿舍曲线、插社区版看到电池曲线，互不影响、互不覆盖。
 */
enum class UsageKind {
    /** 宿舍剩余电量（度） */
    DORM_KWH,

    /** 机身电池剩余百分比（%） */
    BATTERY_PCT,
}

/**
 * 剩余电量采样：只用 ESP32 真实上报的读数，不编任何数据。
 *
 * 固件每帧 data 里带的是「剩余电量」——江夏版是度数，社区版是百分比。
 * 这里把每次上报当作时间轴上的一个点（ts + 当时的读数）原样存下来。
 * 画图时按统计周期把时段内**最后一次**上报的读数取出来 ——
 * 柱子高度表示「那个时刻还剩多少」，不是这段时间用了多少。
 *
 * 只有 App 连着设备时才拿得到采样点，所以必然存在没采样的时段：
 * 这些时段的 [Bar.kwh] 是 null（没测到），而不是 0 —— 界面据此不画柱子，
 * 但时段标签照常显示（卡片一直在，不会整块消失）。
 */
object UsageStore {
    /** 江夏版：沿用旧的文件名，老用户的历史一条不丢 */
    private const val PREFS_JX = "dorm_usage_log"

    /** 社区版：独立一份文件，和宿舍那套彻底隔离 */
    private const val PREFS_SQ = "battery_usage_log"

    private const val KEY_SAMPLES = "samples"

    /** 采样节流：正常每 10 分钟留一个点就够了（日总量 = 首末之差，中间点多只影响细粒度） */
    private const val MIN_INTERVAL_MS = 10 * 60 * 1000L

    /** 只留 40 天样本：够"近一个月"用，再老的没有统计意义 */
    private const val MAX_AGE_MS = 40L * 24 * 60 * 60 * 1000
    private const val MAX_SAMPLES = 6000

    private const val WEEKDAY_CHARS = "一二三四五六日"

    private val MONTH_LABEL = DateTimeFormatter.ofPattern("M/d", Locale.US)

    /** 今天：每 3 小时一根，共 8 根 */
    private val DAY_LABELS = listOf("0时", "3时", "6时", "9时", "12时", "15时", "18时", "21时")

    /** 本周：周一 → 周日固定七根（DayOfWeek.value 从 1=周一 开始，顺序刚好） */
    private val WEEK_LABELS = WEEKDAY_CHARS.map { "周$it" }

    /** 一个上报采样点：什么时候、当时剩余多少（单位由 [UsageKind] 决定） */
    data class Sample(val ts: Long, val value: Float)

    /** 柱子：kwh = 该时段最后一次上报的读数；null 表示这个时段没上报过，值未知（不是 0） */
    data class Bar(val label: String, val kwh: Float?)

    /**
     * 一套独立的历史：自己的文件、自己的阈值、自己的样本数组。
     *
     * @param jump 突变阈值：读数跳过这个量就立刻留点，不等 10 分钟节流。
     *             江夏版 0.5 度（充值 / 大额用电不能被节流吞掉）；
     *             社区版 1 个百分点（电池一天才掉几个点，1 个点已经是"看得出"的变化）。
     * @param max  合法上限：超过直接丢弃（百分比不许 > 100，度数不限）
     */
    private class Log(
        val prefsName: String,
        val jump: Float,
        val max: Float,
    ) {
        var prefs: SharedPreferences? = null
        val samples = ArrayList<Sample>()
    }

    private val logs = mapOf(
        UsageKind.DORM_KWH to Log(PREFS_JX, jump = 0.5f, max = Float.MAX_VALUE),
        UsageKind.BATTERY_PCT to Log(PREFS_SQ, jump = 1.0f, max = 100f),
    )

    private fun logOf(kind: UsageKind): Log = logs.getValue(kind)

    /**
     * 样本版本：每次写入 +1（两套历史共用这一个计数器）。
     * 用 StateFlow 而不是 Compose 的 mutableState —— record() 是在 BLE 回调线程上被调用的，
     * StateFlow 天然线程安全，界面 collectAsState() 后一定能收到通知。
     * 不按 kind 拆成两个 flow：主界面一次只画一套，多一个 flow 只会让收集逻辑变复杂。
     */
    private val _revision = MutableStateFlow(0L)
    val revision: StateFlow<Long> = _revision.asStateFlow()

    @Synchronized
    fun init(context: Context) {
        if (logs.values.all { it.prefs != null }) return
        val app = context.applicationContext
        val now = System.currentTimeMillis()
        logs.values.forEach { log ->
            if (log.prefs != null) return@forEach
            val p = app.getSharedPreferences(log.prefsName, Context.MODE_PRIVATE)
            log.prefs = p
            log.samples.clear()
            p.getString(KEY_SAMPLES, null)
                ?.split(';')
                ?.forEach { item ->
                    val ts = item.substringBefore(':', "").toLongOrNull() ?: return@forEach
                    val v = item.substringAfter(':', "").toFloatOrNull() ?: return@forEach
                    if (v > 0f && v <= log.max) log.samples.add(Sample(ts, v))
                }
            log.samples.sortBy { it.ts }
            prune(log, now)
        }
    }

    /**
     * 记录一帧上报的读数。
     *
     * @param kind  这份读数属于哪套历史（由固件版本决定，见 [UsageKind]）
     * @param value 江夏版传剩余度数，社区版传剩余百分比。
     *              <= 0 一律丢弃 —— 固件拉取失败 / 采样无效时会报 0，
     *              那不是"电量耗尽"，收下会在图上砸出一根到底的柱子。
     *
     * 注：江夏版是"开机取一次电量就关 WiFi 休眠"，社区版只在百分比真的变了才推帧，
     * 所以正常情况下 10 分钟节流基本不会命中；它保的是同一帧被重推多次
     * （每 5 秒补发一次）时不要重复留点。
     */
    @Synchronized
    fun record(kind: UsageKind, value: Float, now: Long = System.currentTimeMillis()) {
        val log = logOf(kind)
        if (value <= 0f || value > log.max) return
        val last = log.samples.lastOrNull()
        if (last != null) {
            // 同一秒的重复帧（notify + 主动读混在一起）只留一个
            if (now - last.ts < 1000L) return
            // 数值没明显变化且间隔不到 10 分钟，跳过；有突变则立刻留点。
            if (now - last.ts < MIN_INTERVAL_MS && abs(value - last.value) < log.jump) return
        }
        log.samples.add(Sample(now, value))
        prune(log, now)
        persist(log)
        _revision.value = _revision.value + 1
    }

    /** 某套历史里是否有任何可用的样本（用来区分"没数据"和"数据为 0"） */
    @Synchronized
    fun hasSamples(kind: UsageKind): Boolean = logOf(kind).samples.isNotEmpty()

    /**
     * 某统计周期的时段标签（与 [bars] 用的是同一套规则：一天的 8 个三小时时段、
     * 本周周一到周日一天一根、近一个月五天一根）。
     *
     * 单独暴露出来是给演示模式用的：伪造的柱子和真实数据共用同一根坐标轴，
     * 切到演示不会出现标签对不上号。两套历史的横轴规则完全一样，所以不需要 kind。
     */
    @Synchronized
    fun labels(period: StatsPeriod): List<String> {
        val zone = ZoneId.systemDefault()
        return when (period) {
            StatsPeriod.DAY -> DAY_LABELS
            StatsPeriod.WEEK -> WEEK_LABELS
            StatsPeriod.MONTH -> recentDayLabels(zone, days = 30, groupSize = 5)
        }
    }

    /**
     * 按统计周期产出柱子：时段数固定（8 / 7 / 6）。
     * 每根柱子是该时段内最后一次上报的读数，没上报过的时段 [Bar.kwh] 为 null。
     */
    @Synchronized
    fun bars(period: StatsPeriod, kind: UsageKind): List<Bar> {
        val zone = ZoneId.systemDefault()
        val log = logOf(kind)
        // 始终返回完整的时段列表（标签照常显示），没采样的时段 kwh 为 null，
        // 由界面决定"不画柱子"，而不是把整块卡片藏掉。
        return when (period) {
            StatsPeriod.DAY -> todayHours(log, zone)
            StatsPeriod.WEEK -> currentWeek(log, zone)
            StatsPeriod.MONTH -> recentDays(log, zone, days = 30, groupSize = 5)
        }
    }

    // ── 分桶 ─────────────────────────────────────────────────────────────

    /** 今天：每 3 小时一根，共 8 根 */
    private fun todayHours(log: Log, zone: ZoneId): List<Bar> {
        val today = LocalDate.now(zone)
        val labels = DAY_LABELS
        return aggregate(log, labels.size, labels) { ts ->
            val time = Instant.ofEpochMilli(ts).atZone(zone)
            if (time.toLocalDate() != today) -1 else time.hour / 3
        }
    }

    /**
     * 本周：**周一到周日固定七根**，横轴不会随今天是周几而"绕圈"。
     *
     * 今天之后的日子还没到，自然没有采样点 → kwh 为 null（不画柱子），
     * 所以周三打开时，周四周五那两根是空的，而不是把上周的读数搬过来。
     */
    private fun currentWeek(log: Log, zone: ZoneId): List<Bar> {
        val today = LocalDate.now(zone)
        // 本周一：DayOfWeek.MONDAY.value = 1，往回退 (value - 1) 天
        val monday = today.minusDays((today.dayOfWeek.value - 1).toLong())
        val sunday = monday.plusDays(6)
        return aggregate(log, WEEK_LABELS.size, WEEK_LABELS) { ts ->
            val date = Instant.ofEpochMilli(ts).atZone(zone).toLocalDate()
            if (date.isBefore(monday) || date.isAfter(sunday)) -1
            else date.dayOfWeek.value - 1
        }
    }

    /**
     * 最近 N 天按 groupSize 天一组：五天一根（近一个月 → 6 根）。
     * 标签取自真实日期，不是写死的"1-5 日 / 6-10 日"。
     */
    private fun recentDays(log: Log, zone: ZoneId, days: Int, groupSize: Int): List<Bar> {
        val today = LocalDate.now(zone)
        val buckets = days / groupSize
        val labels = recentDayLabels(zone, days, groupSize)
        return aggregate(log, buckets, labels) { ts ->
            val date = Instant.ofEpochMilli(ts).atZone(zone).toLocalDate()
            val daysAgo = ChronoUnit.DAYS.between(date, today)
            if (daysAgo < 0 || daysAgo >= days) -1
            else buckets - 1 - (daysAgo / groupSize).toInt()
        }
    }

    /**
     * 近一个月：5 天一根，标签取**这一桶的最后一天**——也就是柱子里那个读数所属的日子
     * （最后一根正好是今天，第一根是 5 天窗口的收尾日）。
     */
    private fun recentDayLabels(zone: ZoneId, days: Int, groupSize: Int): List<String> {
        val today = LocalDate.now(zone)
        val buckets = days / groupSize
        return (0 until buckets).map { i ->
            // 距今天多少天结束这一桶：最右一桶 = 今天（0），往左依次多 5 天
            val newestDaysAgo = (buckets - 1 - i) * groupSize
            MONTH_LABEL.format(today.minusDays(newestDaysAgo.toLong()))
        }
    }

    /**
     * 把采样点按 [indexOf] 归桶，每桶取**最后一次**上报的读数。
     *
     * samples 已按时间升序，同一桶里后到的会覆盖先到的，循环结束时留下的就是桶内最新的读数，
     * 也就是「这个时段结束时还剩多少」。
     * 桶内一个采样点都没有 → null（没测到，界面不画柱子），不是 0。
     */
    private fun aggregate(
        log: Log,
        count: Int,
        labels: List<String>,
        indexOf: (Long) -> Int,
    ): List<Bar> {
        // NaN = 还没收到过这个桶的采样
        val remaining = FloatArray(count) { Float.NaN }

        for (s in log.samples) {
            val i = indexOf(s.ts)
            if (i in 0 until count) remaining[i] = s.value
        }

        return (0 until count).map { i ->
            Bar(labels[i], if (remaining[i].isNaN()) null else remaining[i])
        }
    }

    // ── 存取 ─────────────────────────────────────────────────────────────

    /** 丢掉超过 40 天的样本，并限制总量（防止长期使用后 prefs 无限膨胀） */
    private fun prune(log: Log, now: Long) {
        log.samples.removeAll { now - it.ts > MAX_AGE_MS }
        while (log.samples.size > MAX_SAMPLES) log.samples.removeAt(0)
    }

    private fun persist(log: Log) {
        val sb = StringBuilder(log.samples.size * 18)
        for (s in log.samples) {
            if (sb.isNotEmpty()) sb.append(';')
            sb.append(s.ts).append(':').append(String.format(Locale.US, "%.3f", s.value))
        }
        log.prefs?.edit()?.putString(KEY_SAMPLES, sb.toString())?.apply()
    }
}
