package com.mamoru.procam

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

/** 露出の段階とラベル（iPhone 版と同じ 1/3 段刻み） */
object ExposureScale {
    /** 1/3 段刻みのシャッタースピード（秒） */
    val shutterStops: List<Double> = listOf(
        1.0 / 8000, 1.0 / 6400, 1.0 / 5000, 1.0 / 4000, 1.0 / 3200, 1.0 / 2500,
        1.0 / 2000, 1.0 / 1600, 1.0 / 1250, 1.0 / 1000, 1.0 / 800, 1.0 / 640,
        1.0 / 500, 1.0 / 400, 1.0 / 320, 1.0 / 250, 1.0 / 200, 1.0 / 160,
        1.0 / 125, 1.0 / 100, 1.0 / 80, 1.0 / 60, 1.0 / 50, 1.0 / 40,
        1.0 / 30, 1.0 / 25, 1.0 / 20, 1.0 / 15, 1.0 / 13, 1.0 / 10,
        1.0 / 8, 1.0 / 6, 1.0 / 5, 1.0 / 4, 0.3, 0.4, 0.5, 0.6, 0.8, 1.0,
    )

    /** 1/3 段刻みの ISO */
    val isoStops: List<Int> = listOf(
        25, 32, 40, 50, 64, 80, 100, 125, 160, 200, 250, 320, 400, 500, 640,
        800, 1000, 1250, 1600, 2000, 2500, 3200, 4000, 5000, 6400, 8000, 10000, 12800,
    )

    /** カメラの範囲に収まる段階だけ（両端はカメラの限界値を足す） */
    fun shutterStops(minSeconds: Double, maxSeconds: Double): List<Double> =
        stops(shutterStops, minSeconds, maxSeconds)

    fun isoStops(min: Int, max: Int): List<Int> =
        stops(isoStops.map { it.toDouble() }, min.toDouble(), max.toDouble()).map { it.roundToInt() }

    private fun stops(all: List<Double>, min: Double, max: Double): List<Double> {
        val list = all.filter { it >= min * 0.98 && it <= max * 1.02 }.toMutableList()
        if (list.isEmpty()) return listOf(min, max)
        if (list.first() > min * 1.05) list.add(0, min)
        if (list.last() < max * 0.95) list.add(max)
        return list
    }

    /** 値に最も近い段階の位置（対数で比べる） */
    fun nearestIndex(value: Double, list: List<Double>): Int {
        if (value <= 0 || list.isEmpty()) return 0
        val target = ln(value)
        return list.indices.minBy { abs(ln(list[it]) - target) }
    }

    fun shutterLabel(seconds: Double): String {
        if (seconds <= 0) return "--"
        if (seconds >= 0.3) {
            val text = if (seconds >= 1) "%.0f".format(seconds) else "%.1f".format(seconds)
            return "$text\""
        }
        return "1/${(1 / seconds).roundToInt()}"
    }

    /** 設定の露出値（ISO 100 換算）。EV = log2(F² / SS) − log2(ISO / 100) */
    fun settingsEV(aperture: Float, seconds: Double, iso: Int): Double? {
        if (aperture <= 0 || seconds <= 0 || iso <= 0) return null
        return log2(aperture.toDouble().pow(2) / seconds) - log2(iso / 100.0)
    }

    private fun log2(x: Double) = ln(x) / ln(2.0)
}
