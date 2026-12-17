package jp.androplus.bench

import java.util.Locale

/**
 * One measured value over several runs.
 * [anchors] are the tier boundaries in display units: 5 values marking where entry, mid, high and flagship
 * begin and end. Ascending means higher is better, descending means lower is better.
 */
class Metric(
    val label: String,
    val unit: String,
    private val scale: Double,
    private val anchors: DoubleArray,
    private val extra: ((Double) -> String)? = null,
) {
    val samples = ArrayList<Double>()

    private val sorted get() = samples.sorted().map { it / scale }
    val median get() = sorted[sorted.size / 2]

    fun valueNumber() = fmt(median)
    fun valueText() = "${valueNumber()} $unit"
    fun rangeText() = "${fmt(sorted.first())}–${fmt(sorted.last())}"
    fun extraText() = extra?.invoke(median * scale)

    /** 0..4 along the anchors; the integer part is the tier. */
    fun score(): Double = score(median, anchors)

    fun tier() = score().toInt().coerceAtMost(TIERS - 1)

    companion object {
        const val TIERS = 4

        fun score(v: Double, anchors: DoubleArray): Double {
            for (i in 0 until anchors.size - 1) {
                val t = (v - anchors[i]) / (anchors[i + 1] - anchors[i])
                if (t < 1) return i + t.coerceAtLeast(0.0)
            }
            return (anchors.size - 1).toDouble()
        }

        fun fmt(v: Double): String = String.format(Locale.getDefault(), if (v >= 100) "%,.0f" else "%.1f", v)
    }
}
