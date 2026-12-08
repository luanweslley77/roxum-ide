package com.roxum

/** Lifecycle of one clone. */
internal enum class Phase { Starting, Owned, Stopping }

/**
 * Why an attach was refused. Only used to explain a failure: control flow
 * depends on [Attach] being [Attach.Owned] or not, never on which case.
 */
internal enum class Refusal(val wire: String) {
    ServiceGone("serviceGone"),
    InvalidPid("invalidPid"),
    AlreadyAttached("alreadyAttached"),
    NotGit("notGit"),
    NotGroupLeader("notGroupLeader"),
    GroupIsApp("groupIsApp"),
    Unverifiable("unverifiable"),
}

/** A verified git process group. The group id is the pid by construction. */
internal data class GitHandle(val pid: Int, val startTime: Long)

/** Result of handing the git pid to the service. */
internal sealed interface Attach {
    data class Owned(val handle: GitHandle) : Attach

    /**
     * [startTime] is the identity read at attach, or -1 when the process was
     * unreadable; it exists so the caller can prove the pid was not recycled
     * before ending a group the service declined to own.
     */
    data class NotOwned(val refusal: Refusal, val startTime: Long) : Attach
}

/**
 * All mutable state for one clone. Framework-free so a plain JVM test can
 * drive it. Invariant: [git] is non-null from the successful attach until the
 * session is destroyed; [phase] says whether it is still protected or being
 * torn down.
 */
internal class CloneSession(val repository: String) {

    var phase: Phase = Phase.Starting
        private set

    var git: GitHandle? = null
        private set

    var abortedByService = false
        private set

    /** Set by the service so the companion can reach the live instance. */
    var stopService: (() -> Unit)? = null
    var progressSink: ((Double) -> Unit)? = null

    private var promotion: ((Boolean) -> Unit)? = null
    private var promotionResult: Boolean? = null

    /** Registers the single promotion callback; replays an already known result. */
    fun onPromotion(callback: (Boolean) -> Unit) {
        val result = promotionResult
        if (result != null) callback(result) else promotion = callback
    }

    /** Answers the promotion request exactly once. */
    fun settle(promoted: Boolean) {
        if (promotionResult != null) return
        promotionResult = promoted
        promotion?.invoke(promoted)
        promotion = null
    }

    /** True once the service reached the foreground or refused to. */
    val promoted: Boolean get() = promotionResult != null

    /** Starting -> Owned. Refuses a second attach and any attach after Stopping. */
    fun attach(handle: GitHandle): Attach {
        if (phase != Phase.Starting) {
            return Attach.NotOwned(
                if (phase == Phase.Stopping) Refusal.ServiceGone else Refusal.AlreadyAttached,
                handle.startTime,
            )
        }
        git = handle
        phase = Phase.Owned
        return Attach.Owned(handle)
    }

    /**
     * Moves to Stopping and hands over the group to terminate, exactly once.
     * [git] is kept afterwards so the escalation that follows can re-signal it;
     * only [CloneTerminator] reads it in that state.
     */
    fun requestStop(): GitHandle? {
        if (phase == Phase.Stopping) return null
        phase = Phase.Stopping
        return git
    }

    fun noteAborted() {
        abortedByService = true
    }

    /** Reads and clears the flag so one interruption is reported once. */
    fun consumeAborted(): Boolean {
        val aborted = abortedByService
        abortedByService = false
        return aborted
    }
}
