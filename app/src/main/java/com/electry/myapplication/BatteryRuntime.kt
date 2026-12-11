package com.electry.myapplication

import java.util.Locale
import kotlin.math.roundToInt

/**
 * 社区版「预计可用」：用机身电池当前电量折算出还能撑多久。
 *
 * 为什么要单独算：社区版固件没有电流采样，也没有宿舍那种"每天用几度"的历史，
 * 所以江夏版那套「剩余度数 ÷ 日均用量 = 天数」在这里完全用不了 ——
 * 之前只能显示「—」。
 *
 * 算法（很朴素，但量级够用）：
 *   剩余小时 = 电池容量(mAh) × 剩余百分比 / 100 ÷ 整机平均放电电流(mA)
 *
 * 为什么用**百分比**而不是直接拿电压做线性插值：
 *   固件的 `vbat_get_percent()` 已经是拿实测的 1S 锂电放电曲线
 *   （4200→4100→4000→3930…→3300 mV）分段插值出来的，本身就等于"按电压换算"，
 *   而且比 App 这边再做一次线性近似准得多（4.2~3.9V 占了近一半容量却只掉 0.3V，
 *   线性会把 3.9V 算成 66%，实际还有 75%）。所以这里直接采信它。
 *
 * 两个硬件常数来自实际用料（见采购记录）：
 *   CAPACITY_MAH —— 板载电池 YC602535-S，600mAh 3.7V 单节锂电；
 *   LOAD_MA      —— ESP32-S3（BLE 常开）+ 1.3" 屏常亮 + 背光中档，量级 100~150mA。
 * 这两个数只影响"大概几小时"这个量级，不影响百分比本身。
 * 若以后换了大电池，改这里一处即可。
 *
 * ⚠️ 插着充电器时电压被充电电路抬高，这个估算会偏乐观 —— 它本来就是"拔了电还能撑多久"的参考值。
 */
object BatteryRuntime {
    /** 板载电池标称容量（mAh）：YC602535-S 600mAh */
    private const val CAPACITY_MAH = 600f

    /** 整机平均放电电流（mA）：ESP32-S3 + BLE 常开 + 屏常亮 + 背光中档 */
    private const val LOAD_MA = 130f

    /**
     * 剩余可用小时。
     *
     * @param percent 机身电池百分比（固件上报的 vbatp，0~100）。
     *                null = 固件没给（旧固件 / 采样无效），返回 null 让界面显示「—」。
     *                0 也返回 null —— 那是"已经关机了"，不是"还能用 0 小时"。
     */
    fun hours(percent: Int?): Float? {
        val pct = percent?.coerceIn(0, 100) ?: return null
        if (pct <= 0) return null
        return CAPACITY_MAH * pct / 100f / LOAD_MA
    }

    /**
     * 把小时数写成给人看的一行：
     *   ≥ 1 小时 → 「约 3.6 小时」
     *   < 1 小时 → 「约 24 分钟」（小数小时不好读，换成分钟）
     *   null     → 「—」
     */
    fun label(hours: Float?): String {
        if (hours == null) return "—"
        if (hours < 1f) {
            val minutes = (hours * 60f).roundToInt().coerceAtLeast(1)
            return "约 $minutes 分钟"
        }
        return String.format(Locale.US, "约 %.1f 小时", hours)
    }

    /** 只给数字、不带单位（主页大数字用，单位单独排版） */
    fun value(hours: Float?): String =
        if (hours == null) "—" else String.format(Locale.US, "%.1f", hours)
}
