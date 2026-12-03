package superagent.android.debug

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionIsolationTest {
    @Test
    fun grantAndRevokeOnlyAffectTheSelectedLocalSession() = runBlocking {
        val results = SessionIsolationDemo.run()
        val failures = results.filterNot { it.passed }
        assertEquals(7, results.size)
        assertTrue(failures.joinToString(separator = "\n") { "${it.name}: ${it.detail}" }, failures.isEmpty())
    }
}
