package superagent.android.nativecapability

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SafPatchPlatformTest {
    @Test fun legacyAndroidHasNoWritableDocumentRoute() {
        for (sdk in 24..29) assertFalse("Android SDK $sdk must not offer the new write tool", SafPatchPlatform.supportsWrite(sdk))
        assertTrue(SafPatchPlatform.supportsWrite(30))
        assertTrue(SafPatchPlatform.supportsWrite(37))
    }

    @Test fun onlyReadWriteNonAppendDescriptorIsSafeForPositionalWrites() {
        // Synthetic flags: O_RDONLY=0, O_WRONLY=1, O_RDWR=2, O_ACCMODE=3.
        val readWrite = 2
        val accessMask = 3
        val append = 0x400
        val nonBlocking = 0x800
        fun safe(flags: Int) = SafPatchPlatform.isSafeWriteMode(flags, append, accessMask, readWrite)

        assertTrue(safe(readWrite))
        assertTrue(safe(readWrite or nonBlocking))
        assertFalse(safe(0))
        assertFalse(safe(1))
        assertFalse(safe(3))
        assertFalse(safe(readWrite or append))
        assertFalse(safe(readWrite or append or nonBlocking))
    }
}
