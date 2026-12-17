package jp.androplus.bench

import org.junit.Assert.assertEquals
import org.junit.Test

class MetricTest {
    private val higher = doubleArrayOf(0.0, 1000.0, 2000.0, 3000.0, 4000.0)
    private val lower = doubleArrayOf(300.0, 200.0, 150.0, 125.0, 90.0)

    @Test
    fun higherIsBetter() {
        assertEquals(0.5, Metric.score(500.0, higher), 1e-9)
        assertEquals(3.5, Metric.score(3500.0, higher), 1e-9)
        assertEquals(4.0, Metric.score(9000.0, higher), 1e-9)
        assertEquals(0.0, Metric.score(-1.0, higher), 1e-9)
    }

    @Test
    fun lowerIsBetter() {
        assertEquals(0.0, Metric.score(400.0, lower), 1e-9)
        assertEquals(1.0, Metric.score(200.0, lower), 1e-9)
        assertEquals(2.5, Metric.score(137.5, lower), 1e-9)
        assertEquals(4.0, Metric.score(50.0, lower), 1e-9)
    }
}
