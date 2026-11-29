// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors.
// Part of MOTO-HUB. Free software under the GNU AGPL v3; see LICENSE.
package io.motohub.android.tbox

import io.motohub.android.session.MotorcycleProfile
import io.motohub.android.session.ProjectionEventLog

data class TBoxSessionHandle(
    val transport: TBoxTransport,
    val host: TBoxHost,
    val networkConnector: TBoxNetworkConnector,
    val motorcycle: MotorcycleProfile,
    val link: TBoxLink
)

/**
 * In-process handoff from connection UI to the foreground projection service.
 *
 * One T-Box session is shared by every mode that can be running at once (mirroring, Android
 * Auto, Ride Dashboard, and - in Core - a companion app driving it over IPC). Ending one mode
 * must not tear the session out from under another: stopping an Android Auto session that had
 * never streamed a frame once killed a live Ride Dashboard, whose watchdog then read the broken
 * pipe as a fault and silently rebuilt everything, so the rider's Stop appeared to do nothing.
 * Modes therefore [claim] the session and end it through [releaseAndClear], which only really
 * tears it down once the last claim is gone.
 */
/** Who is currently using the shared session. Pure bookkeeping, unit-tested on its own. */
internal class SessionConsumers {
    private val consumers = linkedSetOf<String>()

    /** @return true when [consumer] was not already holding the session. */
    fun claim(consumer: String): Boolean = consumers.add(consumer)

    fun release(consumer: String) {
        consumers -= consumer
    }

    /** @return true when dropping [consumer] leaves nobody using the session. */
    fun releaseIsLast(consumer: String): Boolean {
        consumers -= consumer
        return consumers.isEmpty()
    }

    fun clear() = consumers.clear()

    fun describe(): String = consumers.joinToString()

    /** Everyone holding the session except [consumer], in the same order [describe] uses. */
    fun describeOthers(consumer: String): String =
        consumers.filterNot { it == consumer }.joinToString()
}

/**
 * The network link a recovery asked to keep, held between its [TBoxSessionRegistry.clear] and the
 * [TBoxSessionRegistry.install] that takes it over. Pure bookkeeping, unit-tested on its own.
 *
 * A Wi-Fi Direct group is not something to rebuild casually: removing it and asking for it again
 * in the same breath is refused by the framework for minutes afterwards. Field log 90438e1e (Voge,
 * OnePlus CPH2653, 2026-08-24): the group went at 16:09:39.595 and every join for the rest of that
 * ride came back as a bare "internal error". So a recovery clears the registry without
 * disconnecting, reuses the group that is still up, and the handle it installs becomes its owner.
 */
internal class RecoveryLinkHolder {
    private var link: TBoxLink? = null

    /** Keeps [link] up for the install that is about to replace the session. */
    fun retain(link: TBoxLink) {
        this.link = link
    }

    /**
     * The newly installed handle owns the group now: hand the link over rather than releasing it.
     * Disconnecting here would tear down the very group the recovery just adopted.
     */
    fun handOver() {
        link = null
    }

    /** @return the link no install ever took over - the caller disconnects it - or null. */
    fun takeUnclaimed(): TBoxLink? {
        val unclaimed = link
        link = null
        return unclaimed
    }
}

internal enum class ClaimOutcome {
    NO_ACTIVE_SESSION,
    CLAIMED,
    ALREADY_CLAIMED
}

internal data class ClearOutcome<H : Any>(
    val clearedHandle: H?,
    val linkToDisconnect: TBoxLink?,
    val unclaimedRecoveryLink: TBoxLink?
)

internal sealed interface ReleaseAndClearOutcome<out H : Any> {
    data object StaleHandle : ReleaseAndClearOutcome<Nothing>
    data class NoActiveSession(val unclaimedRecoveryLink: TBoxLink?) : ReleaseAndClearOutcome<Nothing>
    data class KeptAlive(val remainingConsumers: String) : ReleaseAndClearOutcome<Nothing>
    data class Cleared<H : Any>(val clearOutcome: ClearOutcome<H>) : ReleaseAndClearOutcome<H>
}

/**
 * Pure JVM state machine for [TBoxSessionRegistry]: owns the active handle, consumer refcount,
 * lifetime consumer history ([everClaimed]), and retained recovery link without touching Android
 * Context, ConnectivityManager, or logging.
 *
 * Separating state transitions from side effects lets unit tests verify stale-handle guards,
 * recovery handover, and session isolation directly on the real production logic with isolated
 * instances instead of mutating a process-wide singleton or weakening production constructors.
 */
internal class SessionRegistryState<H : Any> {
    private var activeHandle: H? = null
    private val consumers = SessionConsumers()
    private val recoveryLink = RecoveryLinkHolder()
    /**
     * Everyone who held the session at any point in its life, unlike [consumers] which only knows
     * who holds it right now. [TBoxWireLadder] needs the difference: by the time a session ends,
     * the mode that ran it has already let go, and "which mode was this?" is exactly the question
     * that decides whether the session is evidence about the video format or not.
     */
    private val consumersSeen = linkedSetOf<String>()

    @Synchronized
    fun install(handle: H) {
        activeHandle = handle
        recoveryLink.handOver()
        consumers.clear()
        consumersSeen.clear()
    }

    @Synchronized
    fun current(): H? = activeHandle

    @Synchronized
    fun activeConsumers(): String = if (activeHandle == null) "" else consumers.describe()

    @Synchronized
    fun activeConsumersOtherThan(consumer: String): String =
        if (activeHandle == null) "" else consumers.describeOthers(consumer)

    @Synchronized
    fun claim(consumer: String): ClaimOutcome {
        if (activeHandle == null) return ClaimOutcome.NO_ACTIVE_SESSION
        consumersSeen += consumer
        return if (consumers.claim(consumer)) {
            ClaimOutcome.CLAIMED
        } else {
            ClaimOutcome.ALREADY_CLAIMED
        }
    }

    @Synchronized
    fun everClaimed(consumer: String): Boolean = consumer in consumersSeen

    @Synchronized
    fun release(consumer: String) {
        consumers.release(consumer)
    }

    @Synchronized
    fun releaseAndClear(
        consumer: String,
        handle: H? = null,
        linkOf: (H) -> TBoxLink
    ): ReleaseAndClearOutcome<H> {
        // Validate BEFORE modifying consumer state: a stale handle must never burn an active
        // consumer off the current session.
        if (handle != null && activeHandle !== handle) {
            return ReleaseAndClearOutcome.StaleHandle
        }
        if (activeHandle == null) {
            return ReleaseAndClearOutcome.NoActiveSession(recoveryLink.takeUnclaimed())
        }
        val wasLast = consumers.releaseIsLast(consumer)
        if (!wasLast) {
            return ReleaseAndClearOutcome.KeptAlive(consumers.describe())
        }
        return ReleaseAndClearOutcome.Cleared(
            clear(handle = handle, retainLinkForRecovery = false, linkOf = linkOf)
        )
    }

    @Synchronized
    fun clear(
        handle: H? = null,
        retainLinkForRecovery: Boolean = false,
        linkOf: (H) -> TBoxLink
    ): ClearOutcome<H> {
        var clearedHandle: H? = null
        var linkToDisconnect: TBoxLink? = null
        if (handle == null || activeHandle === handle) {
            val previous = activeHandle
            activeHandle = null
            consumers.clear()
            // consumersSeen is intentionally preserved across clear() until the next install():
            // RideDaemonTransport.fileLadderVerdict() reads everClaimed() during teardown.
            if (previous != null) {
                clearedHandle = previous
                val link = linkOf(previous)
                if (retainLinkForRecovery) {
                    recoveryLink.retain(link)
                } else {
                    linkToDisconnect = link
                }
            }
        }
        val unclaimedRecoveryLink = if (!retainLinkForRecovery) {
            recoveryLink.takeUnclaimed()
        } else {
            null
        }
        return ClearOutcome(
            clearedHandle = clearedHandle,
            linkToDisconnect = linkToDisconnect,
            unclaimedRecoveryLink = unclaimedRecoveryLink
        )
    }
}

object TBoxSessionRegistry {
    private val state = SessionRegistryState<TBoxSessionHandle>()

    @Synchronized
    fun install(handle: TBoxSessionHandle) {
        state.install(handle)
        // The installed session holds its own interest in the shared network connector, released
        // in [clear]. This - not a skipped disconnect in whoever created the connector - is what
        // keeps the Wi-Fi request alive when the connecting ViewModel dies under a running
        // stream, and what lets the request actually drop when the last session ends.
        // Idempotent across a replacing install; a no-op for a handle built around an unmanaged
        // connector (tests).
        TBoxNetworkConnectors.adoptForSession(handle.networkConnector)
        // Honour the rider's manual pin. Reporting the modelId's own answer here made the log
        // contradict itself for anyone who had overridden the profile - the session line said
        // "Generic EasyConn dashboard" while the mode that started moments later reported the
        // pinned profile, which reads as "the override was ignored" when it was not.
        val modelProfile = TBoxModelProfile.resolve(
            handle.motorcycle.modelId,
            null,
            ProfileOverride.byKey(handle.motorcycle.profileOverrideKey)
        )
        ProjectionEventLog.record(
            "SESSION",
            "Registry installed T-Box ${handle.host.ipAddress}:${handle.host.port} for " +
                "${handle.motorcycle.ssid}; model=${modelProfile.displayName}, " +
                "modelId=${handle.motorcycle.modelId ?: "unknown"}."
        )
    }

    @Synchronized
    fun current(): TBoxSessionHandle? = state.current()

    /**
     * Who is using the active session right now, for a caller deciding whether it may take the
     * radio. Empty when nobody holds it - including when there is no session at all.
     */
    @Synchronized
    fun activeConsumers(): String = state.activeConsumers()

    /**
     * The same answer as [activeConsumers], minus [consumer] itself - for a caller asking "is
     * anyone ELSE on this dash?" before it does something a live session would not survive.
     *
     * The distinction is the whole point: a companion app reconnecting on the session it already
     * holds is not a conflict, while a mode running inside Core is. Empty when nobody else holds
     * it, including when there is no session at all.
     */
    @Synchronized
    fun activeConsumersOtherThan(consumer: String): String =
        state.activeConsumersOtherThan(consumer)

    /** Registers [consumer] as a user of the active session. No-op when there is none. */
    @Synchronized
    fun claim(consumer: String): Boolean = when (state.claim(consumer)) {
        ClaimOutcome.NO_ACTIVE_SESSION -> false
        ClaimOutcome.CLAIMED -> {
            ProjectionEventLog.debug("SESSION", "T-Box session claimed by $consumer.")
            true
        }
        ClaimOutcome.ALREADY_CLAIMED -> true
    }

    /** True when [consumer] held the running session at any point, even if it has since let go. */
    @Synchronized
    fun everClaimed(consumer: String): Boolean = state.everClaimed(consumer)

    /** Drops [consumer]'s claim without touching the session itself. */
    @Synchronized
    fun release(consumer: String) {
        state.release(consumer)
    }

    /**
     * Ends [consumer]'s use of [handle] and tears the session down only if nothing else holds it.
     *
     * @return true when the session was actually cleared, so the caller may also stop the
     *   transport and drop the network. False means another mode is still streaming on it and
     *   the caller must leave the transport alone.
     */
    @Synchronized
    fun releaseAndClear(consumer: String, handle: TBoxSessionHandle? = null): Boolean =
        when (val outcome = state.releaseAndClear(consumer, handle, TBoxSessionHandle::link)) {
            ReleaseAndClearOutcome.StaleHandle -> false
            is ReleaseAndClearOutcome.NoActiveSession -> {
                // No session left, and this mode is done with it: a link some recovery kept has now
                // outlived the recovery that kept it, and this is the last moment anyone will look.
                releaseRetainedRecoveryLink(outcome.unclaimedRecoveryLink)
                false
            }
            is ReleaseAndClearOutcome.KeptAlive -> {
                ProjectionEventLog.record(
                    "SESSION",
                    "T-Box session kept after $consumer stopped: still used by ${outcome.remainingConsumers}."
                )
                false
            }
            is ReleaseAndClearOutcome.Cleared -> {
                applyClearSideEffects(outcome.clearOutcome, retainLinkForRecovery = false)
                true
            }
        }

    /**
     * Unconditional teardown, for an explicit rider disconnect. Mode teardowns must use
     * [releaseAndClear] instead so they cannot end a session another mode is still using.
     *
     * @param retainLinkForRecovery keeps the network link up for the [install] that is about to
     *   replace this session. Only a watchdog recovery may ask for it, and only because it is
     *   about to reuse the very link it would otherwise be destroying. If no session comes of the
     *   recovery, the next ordinary [clear] puts the link back.
     */
    @Synchronized
    fun clear(handle: TBoxSessionHandle? = null, retainLinkForRecovery: Boolean = false) {
        val outcome = state.clear(handle, retainLinkForRecovery, TBoxSessionHandle::link)
        applyClearSideEffects(outcome, retainLinkForRecovery)
    }

    private fun applyClearSideEffects(
        outcome: ClearOutcome<TBoxSessionHandle>,
        retainLinkForRecovery: Boolean
    ) {
        if (outcome.clearedHandle != null) {
            outcome.linkToDisconnect?.disconnect()
            // Registry monitor -> connector-owner lock, never the reverse; see the ordering
            // note on TBoxNetworkConnectors. The session's interest goes with the session:
            // when it was the last one, this is the release that actually drops the Wi-Fi
            // request - previously nothing here touched the connector, and a cleared
            // session's request could keep hunting for three more minutes.
            TBoxNetworkConnectors.releaseSession()
            ProjectionEventLog.record(
                "SESSION",
                if (retainLinkForRecovery) {
                    "T-Box registry cleared for a recovery; the network link is kept."
                } else {
                    "T-Box registry cleared."
                }
            )
        }
        // A recovery that never reached its install leaves the link with nobody to own it; the
        // first teardown that is not itself a recovery is where it goes back.
        releaseRetainedRecoveryLink(outcome.unclaimedRecoveryLink)
    }

    private fun releaseRetainedRecoveryLink(link: TBoxLink?) {
        if (link == null) return
        link.disconnect()
        ProjectionEventLog.record(
            "SESSION",
            "Releasing the link a recovery had kept: no session came of it."
        )
    }
}
