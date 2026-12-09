package app.linkbridge.link

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LinkLifecyclePolicyTest {
    private fun d(e: LifecycleEvent, stop: Boolean, alwaysOn: Boolean = true, peers: Boolean = true) =
        LinkLifecyclePolicy.decide(e, alwaysOn, peers, stop)

    @Test fun defaultIsStopOnTaskRemoved() = assertTrue(LinkPrefs.STOP_ON_TASK_REMOVED_DEFAULT)

    @Test fun taskRemoved() {
        assertEquals(LifecycleAction.STOP_ENGINE, d(LifecycleEvent.TASK_REMOVED, stop = true))
        assertEquals(LifecycleAction.NOTHING, d(LifecycleEvent.TASK_REMOVED, stop = false))
    }

    @Test fun bootAndPackageReplaced() {
        for (e in listOf(LifecycleEvent.BOOT, LifecycleEvent.PACKAGE_REPLACED)) {
            assertEquals(LifecycleAction.NOTHING, d(e, stop = true))
            assertEquals(LifecycleAction.START_SERVICE, d(e, stop = false))
            assertEquals(LifecycleAction.NOTHING, d(e, stop = false, alwaysOn = false))
            assertEquals(LifecycleAction.NOTHING, d(e, stop = false, peers = false))
        }
    }

    @Test fun appOpenedStartsRegardlessOfStopSetting() {
        assertEquals(LifecycleAction.START_SERVICE, d(LifecycleEvent.APP_OPENED, stop = true))
        assertEquals(LifecycleAction.START_SERVICE, d(LifecycleEvent.APP_OPENED, stop = false))
        assertEquals(LifecycleAction.NOTHING, d(LifecycleEvent.APP_OPENED, stop = true, alwaysOn = false))
        assertEquals(LifecycleAction.NOTHING, d(LifecycleEvent.APP_OPENED, stop = true, peers = false))
    }
}
