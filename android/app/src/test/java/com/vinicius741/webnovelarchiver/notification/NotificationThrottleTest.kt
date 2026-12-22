package com.vinicius741.webnovelarchiver.notification

import org.junit.Assert.assertEquals
import org.junit.Test

class NotificationThrottleTest {
    private var now = 10_000L
    private val throttle = NotificationThrottle(intervalMs = 3_000L, now = { now })

    @Test
    fun theFirstPostDoesNotWait() {
        assertEquals(0L, throttle.waitMs("chapter 1"))
    }

    @Test
    fun plainProgressWaitsOutTheRestOfTheInterval() {
        throttle.posted("chapter 1")
        now += 1_000L
        assertEquals(2_000L, throttle.waitMs("chapter 1"))
        now += 2_000L
        assertEquals(0L, throttle.waitMs("chapter 1"))
    }

    @Test
    fun anUrgentChangePostsAtOnce() {
        throttle.posted("chapter 1")
        now += 10L
        assertEquals(0L, throttle.waitMs("chapter 2"))
        throttle.posted("chapter 2")
        assertEquals(3_000L, throttle.waitMs("chapter 2"))
    }

    @Test
    fun aNewRunPostsItsFirstProgressAtOnce() {
        throttle.posted("chapter 1")
        throttle.reset()
        assertEquals(0L, throttle.waitMs("chapter 1"))
    }
}
