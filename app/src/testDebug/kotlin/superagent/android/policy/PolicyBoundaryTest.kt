package superagent.android.policy

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The boundaries of the policy of this device.
 *
 * The checks here are about the shape of the code and not about a behaviour: they read the
 * classes and the sources of the app, so a change that would widen a boundary is caught even
 * when no test of a behaviour would notice it.
 */
class PolicyBoundaryTest {

    @Test
    fun theGateHasNoMethodThatChangesAnything() {
        val methods = PolicyGate::class.java.declaredMethods.filter { !it.isSynthetic && !it.name.contains('$') }

        assertTrue("The gate has to answer and to read", methods.isNotEmpty())
        for (method in methods) {
            assertFalse(
                "The gate must not write: ${method.name}",
                method.returnType == Void.TYPE,
            )
            assertFalse(
                "The gate must not write: ${method.name}",
                method.name in FORBIDDEN_GATE_METHODS,
            )
        }
    }

    @Test
    fun theWorkerNeverHoldsAWriterOfThePolicy() {
        val runtime = Class.forName("superagent.android.worker.AndroidWorkerRuntime")

        for (field in runtime.declaredFields) {
            assertFalse(
                "The runtime of the worker must never hold a writer: ${field.name}",
                PolicyWriter::class.java.isAssignableFrom(field.type),
            )
        }
    }

    @Test
    fun theLocalTaskNeverHoldsAWriterOfThePolicy() {
        val hook = Class.forName("superagent.android.local.LocalPolicyHook")

        assertFalse(
            "The runtime of a local task must never hold a writer",
            hook.declaredFields.any { PolicyWriter::class.java.isAssignableFrom(it.type) },
        )
    }

    @Test
    fun thePolicyPackageDrivesNothingAndCapturesNothing() {
        val sources = PolicySourceLocator.policySources()
        assertTrue("The sources of the policy could not be found", sources.isNotEmpty())

        for (file in sources) {
            val text = file.readText()
            for (forbidden in FORBIDDEN_PLATFORM_APIS) {
                assertFalse(
                    "The policy must not use ${forbidden}: ${file.name}",
                    text.contains(forbidden),
                )
            }
        }
    }

    @Test
    fun theGatewayOnlyAnswers() {
        val methods = PhoneUsePolicyGateway::class.java.declaredMethods.filter {
            !it.isSynthetic && !it.name.contains('$') && java.lang.reflect.Modifier.isPublic(it.modifiers)
        }

        assertTrue("The gateway has to answer", methods.isNotEmpty())
        for (method in methods) {
            assertTrue(
                "The gateway may only answer: ${method.name}",
                method.name == "authorize",
            )
        }
    }

    @Test
    fun theAppDeclaresNoAccessibilityService() {
        val manifest = PolicySourceLocator.manifest()
        assertTrue("The manifest of the app could not be found", manifest.isFile)

        val text = manifest.readText()
        assertFalse(
            "The app must not declare an accessibility service",
            text.contains("AccessibilityService"),
        )
        assertFalse(
            "The app must not bind an accessibility service",
            text.contains("BIND_ACCESSIBILITY_SERVICE"),
        )
        assertFalse(
            "The app must not capture the screen",
            text.contains("MediaProjection"),
        )
    }

    @Test
    fun theScreenOfThePolicyIsNotExported() {
        val manifest = PolicySourceLocator.manifest()
        assertTrue("The manifest of the app could not be found", manifest.isFile)

        val text = manifest.readText()
        val index = text.indexOf("PolicyManagementActivity")
        assertTrue("The screen of the policy is not in the manifest", index >= 0)

        // The declaration of the screen has to carry the export flag of the activity itself.
        val declaration = text.substring(
            text.lastIndexOf("<activity", index),
            text.indexOf(">", index),
        )
        assertTrue(
            "The screen of the policy must not be exported",
            declaration.contains("android:exported=\"false\""),
        )
    }

    @Test
    fun theScreenOfThePolicyTakesNothingFromTheIntent() {
        val sources = PolicySourceLocator.policySources()
        val activity = sources.firstOrNull { it.name == "PolicyManagementActivity.kt" }
        assertTrue("The screen of the policy could not be found", activity != null)

        val text = activity!!.readText()
        assertFalse(
            "The screen of the policy must not read the intent",
            text.contains("getIntent()") || text.contains("intent.get"),
        )
        assertFalse(
            "The screen of the policy must not read an extra of the intent",
            text.contains("getStringExtra") ||
                text.contains("getParcelableExtra") ||
                text.contains("getSerializableExtra"),
        )
    }

    private companion object {
        /** The names a method of the gate may never carry. */
        val FORBIDDEN_GATE_METHODS = setOf(
            "write",
            "append",
            "record",
            "grant",
            "revoke",
            "set",
            "apply",
            "update",
            "delete",
            "clear",
            "save",
            "store",
            "put",
        )

        /** The platform APIs the policy must never use. */
        val FORBIDDEN_PLATFORM_APIS = listOf(
            "dispatchGesture",
            "performGlobalAction",
            "AccessibilityService",
            "UiAutomation",
            "MediaProjection",
            "createScreenCaptureIntent",
            "takeScreenshot",
            "ProcessBuilder",
            "Runtime.getRuntime",
            "getSystemService(\"shell",
        )
    }
}

/**
 * Finds the sources of the app.
 *
 * The checks of the boundaries read the real files of the app, so they need to know where the
 * app lives. The search starts in the working directory of the check and walks up, so it works
 * whether the check runs in the directory of the module or in the directory of the project.
 */
internal object PolicySourceLocator {

    /** The directory of the sources of the policy package. */
    fun policySources(): List<File> {
        val directory = locate("src/main/kotlin/superagent/android/policy")
            ?: locate("app/src/main/kotlin/superagent/android/policy")
            ?: return emptyList()
        return directory.listFiles()?.filter { it.isFile && it.name.endsWith(".kt") }?.sortedBy { it.name }
            ?: emptyList()
    }

    /** The manifest of the app. */
    fun manifest(): File {
        val found = locate("src/main/AndroidManifest.xml")
            ?: locate("app/src/main/AndroidManifest.xml")
            ?: File("src/main/AndroidManifest.xml")
        return found
    }

    /** The first directory that holds the given path, searched from the working directory up. */
    private fun locate(path: String): File? {
        var directory: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        var depth = 0
        while (directory != null && depth < 6) {
            val candidate = File(directory, path)
            if (candidate.exists()) return candidate
            directory = directory.parentFile
            depth += 1
        }
        return null
    }
}
