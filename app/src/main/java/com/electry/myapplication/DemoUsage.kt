package com.electry.myapplication

import java.time.LocalDate
import java.time.LocalTime
import kotlin.math.round

/**
 * 演示模式的**伪造历史曲线**：让主页「今日 / 本周 / 近一个月」三张图
 * 都有完整的柱子，而不是一片「暂无设备上报数据」。
 *
 * 设计原则：
 * 1. **不碰 [UsageStore]** —— 演示数据一个字节都不落盘，退出演示后真实历史原样还在，
 *    也不会把假的读数混进真实统计里。
 * 2. **同一根坐标轴** —— 时段标签直接用 [UsageStore.labels]，所以「周一到周日」
 *    「9/1 起五天」这些标签和真实模式完全一致。
 * 3. **倒推生成** —— 最后一根柱子恒等于当前读数（和 [com.electry.myapplication.ble.BleManager]
 *    演示帧对得上），越往前越高；今天之后的日子 / 时刻不画柱子 —— 与真机行为一致，
 *    否则上午十点就看到 21 时的读数、周一就看到周日的读数，懂行的人一眼假。
 * 4. **两套曲线各一套** —— 江夏版演示「宿舍还剩多少度」，社区版演示「电池还剩百分之几」，
 *    量纲和真实模式一致（度 / %），切演示不会看到柱子忽高忽低。
 */
object DemoUsage {
    /** 演示读数：与演示帧同一个值（80 度容量 → 68%） */
    const val NOW_KWH = 54.4f

    /** 社区版演示读数：与演示帧的 vbatPercent 一致（板载电池 78%） */
    const val NOW_PCT = 78f

    /**
     * 一套伪造曲线的参数。两版只是数值不同，分桶 / 空时段规则完全一样。
     *
     * @param now       "此刻"的读数（最后一根柱子）
     * @param perSlot   每个三小时时段掉多少
     * @param perDay    每天掉多少
     * @param perMonth  近一个月每 5 天一个桶，从最近往最久各掉多少（月初刚充过电，越往前掉得越多）
     * @param capacity  伪造值的上限
     */
    private class Curve(
        val now: Float,
        val perSlot: Float,
        val perDay: Float,
        val perMonth: FloatArray,
        val capacity: () -> Float,
    )

    /** 江夏版：宿舍剩余度数。上限跟随用户在 ESP32S3 页设的容量 */
    private val KWH = Curve(
        now = NOW_KWH,
        perSlot = 0.3f,
        perDay = 1.25f,
        perMonth = floatArrayOf(4.4f, 4.6f, 4.9f, 5.1f, 5.2f),
        capacity = { Esp32SettingsStore.dormCapacityKwh },
    )

    /** 社区版：机身电池百分比。上限恒 100 */
    private val PCT = Curve(
        now = NOW_PCT,
        perSlot = 1f,
        perDay = 2f,
        perMonth = floatArrayOf(3f, 4f, 4f, 5f, 5f),
        capacity = { 100f },
    )

    /**
     * 生成某个统计周期的柱子。
     *
     * 每次都按「现在」重新算，所以任何时刻打开都自洽：
     * 代表"此刻"的那一根（今天 / 今天所在的那个三小时段）= 当前读数，越往前越高。
     * 不会随真实采样推进，也不需要持久化。
     */
    fun bars(period: StatsPeriod, kind: UsageKind = UsageKind.DORM_KWH): List<UsageStore.Bar> {
        val curve = if (kind == UsageKind.BATTERY_PCT) PCT else KWH
        val labels = UsageStore.labels(period)
        return when (period) {
            StatsPeriod.DAY -> dayBars(curve, labels)
            StatsPeriod.WEEK -> weekBars(curve, labels)
            StatsPeriod.MONTH -> monthBars(curve, labels)
        }
    }

    /**
     * 今天：只有已经过去的时段有柱子（当前时刻所在的这个三小时段算"已经发生"），
     * 后面的时刻 kwh 给 null —— 界面就不画，和真机没采到数据时一模一样。
     */
    private fun dayBars(curve: Curve, labels: List<String>): List<UsageStore.Bar> {
        // 12:48 → hour/3 = 4 → 0/3/6/9/12 时这五根
        val lastSlot = (LocalTime.now().hour / 3).coerceIn(0, labels.lastIndex)
        return labels.mapIndexed { i, label ->
            if (i > lastSlot) {
                UsageStore.Bar(label, null)
            } else {
                UsageStore.Bar(label, scaled(curve, curve.now + (lastSlot - i) * curve.perSlot))
            }
        }
    }

    /**
     * 本周：周一到周日固定七根。今天这一根 = 当前读数，往前的日子依次更高，
     * **今天之后的日子留空**（还没到，真机也不会有读数）。
     */
    private fun weekBars(curve: Curve, labels: List<String>): List<UsageStore.Bar> {
        // 周一 = 0 … 周日 = 6，今天在横轴上的位置
        val todayIndex = (LocalDate.now().dayOfWeek.value - 1).coerceIn(0, labels.lastIndex)
        return labels.mapIndexed { i, label ->
            if (i > todayIndex) {
                UsageStore.Bar(label, null)
            } else {
                UsageStore.Bar(label, scaled(curve, curve.now + (todayIndex - i) * curve.perDay))
            }
        }
    }

    /** 近一个月：五天一根，最后一根（含今天的这五天）= 当前读数 */
    private fun monthBars(curve: Curve, labels: List<String>): List<UsageStore.Bar> {
        val lastIndex = labels.lastIndex
        return labels.mapIndexed { i, label ->
            // 从最近这个桶往回累加：离现在越远，读数越高
            var value = curve.now
            for (step in 0 until (lastIndex - i)) {
                value += curve.perMonth[step % curve.perMonth.size]
            }
            UsageStore.Bar(label, scaled(curve, value))
        }
    }

    /** 统一保留 1 位小数并钳在 (0, 上限] 之间：柱顶数字和量程标注都更好读 */
    private fun scaled(curve: Curve, value: Float): Float =
        (round(value * 10f) / 10f).coerceIn(0.1f, curve.capacity())
}
