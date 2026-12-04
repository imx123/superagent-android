package superagent.android.node

internal object NodeResumeGate {
    fun mayRestore(previouslyEnabled: Boolean, alreadyRunning: Boolean): Boolean =
        previouslyEnabled && !alreadyRunning
}
