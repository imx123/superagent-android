package superagent.android.nativecapability

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The bounded digests of the notifications of the applications the user selected. */
class NotificationDigestBufferTest {

    private val selected = setOf("com.example.chat")

    @Test
    fun aNotificationOfAnApplicationThatWasNotSelectedIsDropped() {
        val buffer = NotificationDigestBuffer(capacity = 4)
        assertFalse(buffer.offer(digest("com.example.bank"), selected))
        assertTrue(buffer.snapshot().isEmpty())
    }

    @Test
    fun aNotificationOfASelectedApplicationIsKept() {
        val buffer = NotificationDigestBuffer(capacity = 4)
        assertTrue(buffer.offer(digest("com.example.chat"), selected))
        assertEquals(listOf("com.example.chat"), buffer.snapshot().map { it.packageName })
    }

    @Test
    fun theBufferNeverGrowsPastItsCapacity() {
        val buffer = NotificationDigestBuffer(capacity = 2)
        buffer.offer(digest("com.example.chat", 1L), selected)
        buffer.offer(digest("com.example.chat", 2L), selected)
        buffer.offer(digest("com.example.chat", 3L), selected)
        assertEquals(listOf(2L, 3L), buffer.snapshot().map { it.postedAtMillis })
    }

    @Test
    fun aBlankPackageIsNeverAccepted() {
        val buffer = NotificationDigestBuffer()
        assertFalse(buffer.accepts("", setOf("")))
        assertFalse(buffer.accepts("com.example.chat", emptySet()))
    }

    @Test
    fun clearForgetsEveryDigest() {
        val buffer = NotificationDigestBuffer()
        buffer.offer(digest("com.example.chat"), selected)
        buffer.clear()
        assertTrue(buffer.snapshot().isEmpty())
    }

    private fun digest(packageName: String, postedAtMillis: Long = 1_000L) =
        NotificationDigest(packageName, postedAtMillis, "msg", hasText = true)
}
