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
    fun theAccessibilityServiceIsBoundWithThePermissionOfTheSystemOnly() {
        val manifest = PolicySourceLocator.manifest()
        assertTrue("The manifest of the app could not be found", manifest.isFile)

        val text = manifest.readText()
        val index = text.indexOf("PhoneUseAccessibilityService")
        assertTrue("The service of the phone use is not in the manifest", index >= 0)

        val declaration = text.substring(
            text.lastIndexOf("<service", index),
            text.indexOf("</service>", index),
        )
        assertTrue(
            "Only the system may bind the service of the phone use",
            declaration.contains("android:permission=\"android.permission.BIND_ACCESSIBILITY_SERVICE\""),
        )
        assertFalse(
            "The app must not capture the screen",
            text.contains("MediaProjection"),
        )
    }

    @Test
    fun theConfigurationOfTheServiceCapturesNothingAndGesturesNothing() {
        val configuration = PolicySourceLocator.serviceConfiguration()
        assertTrue("The configuration of the service could not be found", configuration.isFile)

        val text = configuration.readText()
        assertTrue(
            "The service has to retrieve the interactive windows",
            text.contains("android:accessibilityFlags=\"flagRetrieveInteractiveWindows\""),
        )
        assertTrue(
            "The service must not take a screenshot",
            text.contains("android:canTakeScreenshot=\"false\""),
        )
        assertTrue(
            "The service must not perform a gesture",
            text.contains("android:canPerformGestures=\"false\""),
        )
        for (forbidden in listOf("flagRequestFilterKeyEvents", "flagRequestTouchExplorationMode", "canRequestFingerprintGestures")) {
            assertFalse(
                "The service must not ask for ${forbidden}",
                text.contains(forbidden),
            )
        }
    }

    @Test
    fun thePhoneUseNeverWidensIntoAGeneralRemoteControl() {
        val sources = PolicySourceLocator.phoneUseSources()
        assertTrue("The sources of the phone use could not be found", sources.isNotEmpty())

        for (file in sources) {
            val text = file.readText()
            for (forbidden in FORBIDDEN_PHONE_USE_APIS) {
                assertFalse(
                    "The phone use must not use ${forbidden}: ${file.name}",
                    text.contains(forbidden),
                )
            }
        }
    }

    @Test
    fun theTrustedScreenOfThePhoneUseIsNotExportedAndTakesNothingFromTheIntent() {
        val manifest = PolicySourceLocator.manifest()
        assertTrue("The manifest of the app could not be found", manifest.isFile)

        val text = manifest.readText()
        val index = text.indexOf("PhoneUseControlActivity")
        assertTrue("The screen of the phone use is not in the manifest", index >= 0)
        val declaration = text.substring(
            text.lastIndexOf("<activity", index),
            text.indexOf(">", index),
        )
        assertTrue(
            "The screen of the phone use must not be exported",
            declaration.contains("android:exported=\"false\""),
        )

        val sources = PolicySourceLocator.phoneUseSources()
        val activity = sources.firstOrNull { it.name == "PhoneUseControlActivity.kt" }
        assertTrue("The screen of the phone use could not be found", activity != null)
        val source = activity!!.readText()
        assertFalse(
            "The screen of the phone use must not read the intent",
            source.contains("getIntent()") || source.contains("intent.get"),
        )
        assertFalse(
            "The screen of the phone use must not read an extra of the intent",
            source.contains("getStringExtra") ||
                source.contains("getParcelableExtra") ||
                source.contains("getSerializableExtra"),
        )
        assertFalse(
            "The app must never turn the accessibility service on by itself",
            source.contains("putString") || source.contains("Settings.Secure.put") ||
                source.contains("setAccessibilityServiceEnabled"),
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

        /** The platform APIs the phone use must never use. */
        val FORBIDDEN_PHONE_USE_APIS = listOf(
            "dispatchGesture",
            "performGlobalAction",
            "takeScreenshot",
            "MediaProjection",
            "UiAutomation",
            "ProcessBuilder",
            "Runtime.getRuntime",
            "ACTION_SET_TEXT",
            "ACTION_PASTE",
            "ACTION_CUT",
            "GLOBAL_ACTION_BACK",
            "GLOBAL_ACTION_HOME",
            "GLOBAL_ACTION_NOTIFICATIONS",
            "GLOBAL_ACTION_POWER_DIALOG",
            "GLOBAL_ACTION_LOCK_SCREEN",
            "AccessibilityService.GESTURE",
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

    /** The sources of the package of the phone use. */
    fun phoneUseSources(): List<File> {
        val directory = locate("src/main/kotlin/superagent/android/phoneuse")
            ?: locate("app/src/main/kotlin/superagent/android/phoneuse")
            ?: return emptyList()
        return directory.listFiles()?.filter { it.isFile && it.name.endsWith(".kt") }?.sortedBy { it.name }
            ?: emptyList()
    }

    /** The configuration of the accessibility service of the phone use. */
    fun serviceConfiguration(): File {
        val found = locate("src/main/res/xml/phone_use_accessibility_service.xml")
            ?: locate("app/src/main/res/xml/phone_use_accessibility_service.xml")
            ?: File("src/main/res/xml/phone_use_accessibility_service.xml")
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
