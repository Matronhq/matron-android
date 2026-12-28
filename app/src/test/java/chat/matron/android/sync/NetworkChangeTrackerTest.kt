package chat.matron.android.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NetworkChangeTrackerTest {
    @Test
    fun theFirstReportIsNotAChange() {
        val tracker = NetworkChangeTracker()
        // The system reports the current network on registration: connect
        // now if not connected, but leave a socket just opened on it alone.
        assertEquals(false, tracker.available("wifi"))
        assertNull("a repeat of the same network says nothing", tracker.available("wifi"))
    }

    @Test
    fun aNetworkThatReturnsOrIsReplacedIsAChange() {
        val tracker = NetworkChangeTracker()
        tracker.available("wifi")
        assertEquals("handover to another network", true, tracker.available("cell"))
        tracker.lost("cell")
        assertEquals("the same network back after a gap", true, tracker.available("cell"))
    }

    @Test
    fun startingWithNoNetworkTheFirstOneToComeIsAChange() {
        val tracker = NetworkChangeTracker()
        tracker.lost("stale")
        assertEquals(true, tracker.available("wifi"))
    }

    @Test
    fun losingAnotherNetworkKeepsTheCurrentOne() {
        val tracker = NetworkChangeTracker()
        tracker.available("wifi")
        tracker.lost("cell")
        assertNull(tracker.available("wifi"))
    }
}
