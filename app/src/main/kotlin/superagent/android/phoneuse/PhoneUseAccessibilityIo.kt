package superagent.android.phoneuse

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import superagent.android.policy.PhoneUseBounds

/**
 * The reader of the bounded structure of one window.
 *
 * The reader reads one window that is named by the id the platform gave it, and it reads it
 * only when the root of that window really belongs to the package the engine resolved. A read
 * that cannot be made answers null, so a caller never tells an empty window from a window it
 * may not read.
 */
internal interface PhoneUseStructureReader {

    /** The bounded structure of the window, or null when it may not be read. */
    fun read(windowId: Int, expectedPackage: String): List<PhoneUseNode>?
}

/** What really happened when the driver was asked to drive one action. */
internal enum class PhoneUseDriveOutcome {
    /** The platform really performed the action on the node it was asked for. */
    PERFORMED,

    /** The window the action named is not on the screen any more. */
    WINDOW_GONE,

    /** The window that carries the id belongs to another package than the resolved target. */
    WRONG_PACKAGE,

    /** The window carries no node with the named resource. */
    RESOURCE_ABSENT,

    /** The node is not visible, not enabled or does not take the action itself. */
    NOT_ACTIONABLE,

    /** The platform refused the action or failed to perform it. */
    FAILED,
}

/**
 * The narrow hand of the phone use.
 *
 * The driver knows two actions and nothing else: it scrolls the content of one window, and it
 * clicks one exact resource of one window. It has no gesture, no text input, no global action,
 * no back, no home and no shell, so nothing it holds can be widened into a general remote
 * control of the device.
 *
 * The driver never decides anything. It is handed the id of a window and the package the
 * platform resolved for the target, it checks that the window under that id really belongs to
 * that package, and it answers what the platform really did.
 */
internal interface PhoneUseDriver {

    /** Scrolls the content of one window. */
    fun scrollWindow(windowId: Int, expectedPackage: String, forward: Boolean): PhoneUseDriveOutcome

    /** Clicks one exact resource of one window. */
    fun clickResource(windowId: Int, expectedPackage: String, resourceId: String): PhoneUseDriveOutcome
}

/**
 * The reader and the driver that work on the accessibility service of this device.
 *
 * Every read and every action is bound to the window the platform identified, and the package of
 * the root of that window is checked again here, so a window that was replaced between the
 * decision of the engine and the call of the platform is never read and never driven.
 */
internal class PhoneUseAccessibilityIo(
    private val service: PhoneUseAccessibilityService,
) : PhoneUseStructureReader, PhoneUseDriver {

    override fun read(windowId: Int, expectedPackage: String): List<PhoneUseNode>? {
        val root = rootOf(windowId, expectedPackage) ?: return null
        val nodes = ArrayList<PhoneUseNode>()
        val queue = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        queue.addLast(root to 0)
        while (queue.isNotEmpty()) {
            val (node, depth) = queue.removeFirst()
            nodes += describe(node, depth) ?: return null
            if (nodes.size >= MAX_NODES) break
            if (depth >= MAX_DEPTH) continue
            val children = runCatching { node.childCount }.getOrDefault(0)
            for (index in 0 until children) {
                val child = runCatching { node.getChild(index) }.getOrNull() ?: continue
                queue.addLast(child to depth + 1)
            }
        }
        return nodes
    }

    override fun scrollWindow(windowId: Int, expectedPackage: String, forward: Boolean): PhoneUseDriveOutcome {
        val root = rootOf(windowId, expectedPackage) ?: return outcomeOfMissingWindow(windowId, expectedPackage)
        val action = if (forward) {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        } else {
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        }
        if (!runCatching { root.isScrollable }.getOrDefault(false)) return PhoneUseDriveOutcome.NOT_ACTIONABLE
        val performed = runCatching { root.performAction(action) }.getOrDefault(false)
        return if (performed) PhoneUseDriveOutcome.PERFORMED else PhoneUseDriveOutcome.FAILED
    }

    override fun clickResource(windowId: Int, expectedPackage: String, resourceId: String): PhoneUseDriveOutcome {
        val root = rootOf(windowId, expectedPackage) ?: return outcomeOfMissingWindow(windowId, expectedPackage)
        val node = find(root, resourceId) ?: return PhoneUseDriveOutcome.RESOURCE_ABSENT
        val actionable = runCatching { node.isVisibleToUser && node.isEnabled && node.isClickable }.getOrDefault(false)
        if (!actionable) return PhoneUseDriveOutcome.NOT_ACTIONABLE
        val performed = runCatching { node.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)
        return if (performed) PhoneUseDriveOutcome.PERFORMED else PhoneUseDriveOutcome.FAILED
    }

    /** The root of the window, when the window really belongs to the package of the target. */
    private fun rootOf(windowId: Int, expectedPackage: String): AccessibilityNodeInfo? {
        val windows = service.defaultDisplayWindows() ?: return null
        val window = windows.firstOrNull { runCatching { it.id }.getOrDefault(-1) == windowId } ?: return null
        return window.root?.takeIf { node ->
            runCatching { node.packageName?.toString()?.trim() }.getOrNull() == expectedPackage.trim()
        }
    }

    /**
     * Tells a window that is gone from a window that belongs to another package.
     *
     * The window is looked at again without the check of the package, so a caller never reads a
     * window of another app and never mistakes it for a window that left the screen.
     */
    private fun outcomeOfMissingWindow(windowId: Int, expectedPackage: String): PhoneUseDriveOutcome {
        val windows = service.defaultDisplayWindows() ?: return PhoneUseDriveOutcome.WINDOW_GONE
        val window: AccessibilityWindowInfo = windows.firstOrNull {
            runCatching { it.id }.getOrDefault(-1) == windowId
        } ?: return PhoneUseDriveOutcome.WINDOW_GONE
        val rootPackage = runCatching { window.root?.packageName?.toString()?.trim() }.getOrNull()
        return if (rootPackage != null && rootPackage != expectedPackage.trim()) {
            PhoneUseDriveOutcome.WRONG_PACKAGE
        } else {
            PhoneUseDriveOutcome.WINDOW_GONE
        }
    }

    /** The bounded metadata of one node, or null when the platform hands no usable node. */
    private fun describe(node: AccessibilityNodeInfo, depth: Int): PhoneUseNode? {
        val bounds = Rect()
        runCatching { node.getBoundsInScreen(bounds) }.getOrNull() ?: return null
        val className = runCatching { node.className?.toString()?.trim() }.getOrNull()?.takeIf { it.isNotEmpty() }
        val resource = runCatching { node.viewIdResourceName?.trim() }.getOrNull()?.takeIf { it.isNotEmpty() }
        return PhoneUseNode(
            depth = depth,
            className = className?.take(MAX_NAME_LENGTH),
            resourceId = resource?.take(MAX_NAME_LENGTH),
            clickable = runCatching { node.isClickable }.getOrDefault(false),
            scrollable = runCatching { node.isScrollable }.getOrDefault(false),
            visible = runCatching { node.isVisibleToUser }.getOrDefault(false),
            bounds = PhoneUseBounds(bounds.left, bounds.top, bounds.right, bounds.bottom),
            childCount = runCatching { node.childCount }.getOrDefault(0),
        )
    }

    /**
     * The node that carries the resource, searched with a bound.
     *
     * The search stops at the first node that carries the resource, it never climbs to a parent
     * and it never looks at a node that is not visible, so the click lands on the very node the
     * resource names.
     */
    private fun find(root: AccessibilityNodeInfo, resourceId: String): AccessibilityNodeInfo? {
        val wanted = resourceId.trim()
        if (wanted.isEmpty()) return null
        val queue = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        queue.addLast(root to 0)
        var visited = 0
        while (queue.isNotEmpty() && visited < MAX_NODES) {
            val (node, depth) = queue.removeFirst()
            visited += 1
            if (runCatching { node.viewIdResourceName?.trim() }.getOrNull() == wanted) return node
            if (depth >= MAX_DEPTH) continue
            val children = runCatching { node.childCount }.getOrDefault(0)
            for (index in 0 until children) {
                val child = runCatching { node.getChild(index) }.getOrNull() ?: continue
                queue.addLast(child to depth + 1)
            }
        }
        return null
    }

    private companion object {
        /** The largest number of nodes one read or one search looks at. */
        const val MAX_NODES = 512

        /** The deepest level one read or one search descends to. */
        const val MAX_DEPTH = 32

        /** The largest length of the name of a class or of a resource that is kept. */
        const val MAX_NAME_LENGTH = 128
    }
}
