// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors.
// Part of MOTO-HUB. Free software under the GNU AGPL v3; see LICENSE.
package io.motohub.android.tbox

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pManager
import android.os.Looper
import android.os.Parcel
import io.motohub.android.i18n.MotoHubStrings
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

/**
 * A Wi-Fi Direct group this phone owns, hosted for a dash that joins it as an ordinary WPA2
 * client - see [PreferredHostedNetwork] for when this is used instead of [PhoneHostedHotspot].
 *
 * The phone is the group owner, so it sits at 192.168.49.1 on a `p2p-…` interface, which
 * [TBoxHotspotScan.tetheringSubnets] already counts as a hosted network. The group name has to
 * start with `DIRECT-` plus two alphanumerics (the platform rejects anything else); the dash
 * accepts whatever SSID it is told over Bluetooth, so that costs nothing.
 */
@SuppressLint("MissingPermission")
internal class PhoneHostedP2pGroup(
    context: Context,
    private val log: (String) -> Unit
) : PhoneHostedNetwork {
    private val appContext = context.applicationContext
    private val manager = appContext.getSystemService(WifiP2pManager::class.java)
    private val wifiManager = appContext.getSystemService(WifiManager::class.java)
    private val closed = AtomicBoolean(false)

    @Volatile
    private var channel: WifiP2pManager.Channel? = null

    /** Set once createGroup succeeded: only a group this object made is ever removed. */
    @Volatile
    private var formed = false

    override suspend fun start(timeoutMillis: Long, frequencyMhz: Int): Result<PhoneHostedNetwork.Credentials> {
        val p2p = manager ?: return failure("This phone exposes no Wi-Fi Direct service.")
        // Forming a group can take the phone off its Wi-Fi too (WifiJoinHold).
        if (io.motohub.android.net.WifiJoinHold.isHeld) {
            io.motohub.android.net.WifiJoinHold.noteDeferredJoin()
            return failure(MotoHubStrings.get(io.motohub.android.net.WifiJoinHold.JOIN_REFUSED_MESSAGE))
        }
        if (closed.get()) return failure("The Wi-Fi Direct group was already released.")
        val opened = runCatching { p2p.initialize(appContext, Looper.getMainLooper(), null) }.getOrNull()
            ?: return failure("Android would not open a Wi-Fi Direct channel.")
        channel = opened
        return withTimeoutOrNull(timeoutMillis) { form(p2p, opened, frequencyMhz, vendorName = false) }
            ?: failure("The Wi-Fi Direct group did not come up within ${timeoutMillis / 1000}s.")
    }

    override suspend fun clientCount(): Int? {
        val p2p = manager ?: return null
        val opened = channel ?: return null
        if (!formed) return null
        return groupInfo(p2p, opened)?.clientList?.size
    }

    override suspend fun restartWithVendorName(
        timeoutMillis: Long,
        frequencyMhz: Int
    ): Result<PhoneHostedNetwork.Credentials>? {
        val p2p = manager ?: return null
        val opened = channel ?: return null
        if (closed.get() || !formed) return null
        // Checked before anything is taken down: a phone that refuses the rename keeps its group.
        if (!renameWorks()) {
            log("This phone does not let an app choose a Wi-Fi Direct group's name; keeping the group as it is.")
            return null
        }
        log("Taking the Wi-Fi Direct group down to host it again under the vendor app's name.")
        val refused = action { listener -> p2p.removeGroup(opened, listener) }
        if (refused != null) {
            log("Android would not take the group down (${describeReason(refused)}); keeping it as it is.")
            return null
        }
        formed = false
        delay(REFORM_SETTLE_MS)
        val renamed = withTimeoutOrNull(timeoutMillis) { form(p2p, opened, frequencyMhz, vendorName = true) }
            ?: failure("The renamed Wi-Fi Direct group did not come up within ${timeoutMillis / 1000}s.")
        if (renamed.isSuccess) return renamed
        // The group the dash was told about is gone by now: without one under the usual name again
        // a try at a rename would end a connection that used to go on to the sweep.
        log("The renamed group did not come up (${renamed.exceptionOrNull()?.message}); hosting it under its usual name again.")
        return withTimeoutOrNull(timeoutMillis) { form(p2p, opened, frequencyMhz, vendorName = false) }
            ?: failure("The Wi-Fi Direct group did not come up again within ${timeoutMillis / 1000}s.")
    }

    /**
     * [config] under [name], or null when that cannot be done. `Builder.setNetworkName` insists on
     * `DIRECT-xy`, and the field behind it is hidden from apps: MotoFun 5.4.0 lifts that limit for
     * its whole process before writing the field (`WifiHotspotUtils.createCustomAP_p`). Here the
     * name is swapped in the config's parcelled form instead, which needs no hidden API. The Wi-Fi
     * service itself only checks the name's length.
     */
    private fun renamed(config: WifiP2pConfig, name: String): WifiP2pConfig? = runCatching {
        val placeholder = config.networkName ?: return null
        val source = Parcel.obtain()
        val target = Parcel.obtain()
        try {
            config.writeToParcel(source, 0)
            val swapped = swapUtf16(source.marshall(), placeholder, name) ?: return null
            target.unmarshall(swapped, 0, swapped.size)
            target.setDataPosition(0)
            WifiP2pConfig.CREATOR.createFromParcel(target).takeIf { it.networkName == name }
        } finally {
            source.recycle()
            target.recycle()
        }
    }.getOrNull()

    /** A dry run on a throwaway config, so a phone that cannot rename keeps the group it has. */
    private fun renameWorks(): Boolean = runCatching {
        val name = vendorGroupName(SecureRandom())
        val probe = WifiP2pConfig.Builder()
            .setNetworkName(groupName(placeholderSuffix(name)))
            .setPassphrase("probe-only")
            .build()
        renamed(probe, name) != null
    }.getOrDefault(false)

    private suspend fun form(
        p2p: WifiP2pManager,
        channel: WifiP2pManager.Channel,
        frequencyMhz: Int,
        vendorName: Boolean
    ): Result<PhoneHostedNetwork.Credentials> {
        groupInfo(p2p, channel)?.let { existing ->
            // Ours from an attempt that died without cleaning up: safe to take down. Anything
            // else belongs to someone - a dash's own group, another app - and is not ours to end.
            // shortcut: a renamed group is known as ours only within this process; after a crash it
            // reads as another app's and the hotspot is used instead. Persist the name if that bites.
            val name = existing.networkName.orEmpty()
            if (existing.isGroupOwner && (name.startsWith(NAME_PREFIX) || name == lastVendorName)) {
                log("Removing a Wi-Fi Direct group an earlier attempt left behind (${existing.networkName}).")
                action { listener -> p2p.removeGroup(channel, listener) }
            } else {
                return Result.failure(ForeignGroupException(existing.networkName.orEmpty()))
            }
        }

        val random = SecureRandom()
        val vendor = if (vendorName) vendorGroupName(random) else null
        // MotoFun's own passphrases are lower case and digits only; the renamed group copies that
        // too, so one attempt rules out both differences.
        val chosenPassphrase = token(random, PASSPHRASE_LENGTH).let { if (vendorName) it.lowercase() else it }
        val builder = WifiP2pConfig.Builder()
            // A renamed group is built under a placeholder as long as its final name: see [renamed].
            .setNetworkName(groupName(vendor?.let(::placeholderSuffix) ?: token(random, 4)))
            .setPassphrase(chosenPassphrase)
            .enablePersistentMode(false)
        // The dash's own request wins. Otherwise 5GHz, as the Carbit app asks for whenever the
        // phone has it; 2.4GHz only on a phone without.
        val placement = when {
            frequencyMhz > 0 -> {
                builder.setGroupOperatingFrequency(frequencyMhz)
                "${frequencyMhz}MHz, as the dash asked"
            }
            wifiManager?.is5GHzBandSupported == true -> {
                builder.setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_5GHZ)
                "5GHz band"
            }
            else -> {
                builder.setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_2GHZ)
                "2.4GHz band"
            }
        }
        val built = runCatching { builder.build() }.getOrElse { failure ->
            return failure("the group configuration was refused (${failure.message})")
        }
        val config = if (vendor != null) {
            renamed(built, vendor)?.also { lastVendorName = vendor }
                ?: return failure("this phone refused the group name")
        } else {
            built
        }

        log("Asking Android for a Wi-Fi Direct group on the $placement.")
        val refused = action { listener -> p2p.createGroup(channel, config, listener) }
        if (refused != null) return failure("Android refused to create it (${describeReason(refused)})")
        formed = true
        if (closed.get()) {
            removeFormedGroup(p2p, channel)
            return failure("The Wi-Fi Direct group was released while starting.")
        }

        // createGroup's success means "accepted", not "up": the interface and its address come a
        // moment later, and the dash must not be told a network that does not exist yet.
        while (true) {
            val group = groupInfo(p2p, channel)
            val name = group?.networkName
            if (group != null && group.isGroupOwner && group.`interface` != null && !name.isNullOrBlank()) {
                val passphrase = group.passphrase ?: chosenPassphrase
                log(
                    "Phone-hosted Wi-Fi Direct group is up: \"$name\" (WPA2, ${group.frequency}MHz) " +
                        "on ${group.`interface`}."
                )
                return Result.success(PhoneHostedNetwork.Credentials(name, passphrase, "WPA2"))
            }
            delay(GROUP_POLL_MS)
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val p2p = manager ?: return
        val opened = channel ?: return
        if (formed) {
            log("Releasing the phone-hosted Wi-Fi Direct group.")
            removeFormedGroup(p2p, opened)
        }
        runCatching { opened.close() }
    }

    private fun removeFormedGroup(p2p: WifiP2pManager, opened: WifiP2pManager.Channel) {
        formed = false
        runCatching { p2p.removeGroup(opened, null) }
    }

    private suspend fun groupInfo(p2p: WifiP2pManager, channel: WifiP2pManager.Channel): WifiP2pGroup? =
        withTimeoutOrNull(FRAMEWORK_CALL_TIMEOUT_MS) {
            suspendCancellableCoroutine { continuation ->
                runCatching {
                    p2p.requestGroupInfo(channel) { group -> if (continuation.isActive) continuation.resume(group) }
                }.onFailure { if (continuation.isActive) continuation.resume(null) }
            }
        }

    /** Runs one ActionListener call; null when it succeeded, else the framework's reason. */
    private suspend fun action(call: (WifiP2pManager.ActionListener) -> Unit): Int? {
        // A sentinel, not null, for success: withTimeoutOrNull answers null for a timeout, and a
        // null success would be indistinguishable from it.
        val outcome = withTimeoutOrNull(FRAMEWORK_CALL_TIMEOUT_MS) {
            suspendCancellableCoroutine<Int> { continuation ->
                val listener = object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {
                        if (continuation.isActive) continuation.resume(ACTION_SUCCEEDED)
                    }

                    override fun onFailure(reason: Int) {
                        if (continuation.isActive) continuation.resume(reason)
                    }
                }
                runCatching { call(listener) }
                    .onFailure { if (continuation.isActive) continuation.resume(WifiP2pManager.ERROR) }
            }
        } ?: WifiP2pManager.BUSY
        return outcome.takeUnless { it == ACTION_SUCCEEDED }
    }

    private fun failure(message: String): Result<PhoneHostedNetwork.Credentials> =
        Result.failure(IllegalStateException(message))

    /**
     * Another app's group holds the phone's Wi-Fi Direct. In the field the hotspot fallback then failed
     * too (reason 2) and the rider never learned what to close, so the group is named here.
     */
    class ForeignGroupException(val groupName: String) : IllegalStateException(
        MotoHubStrings.get(
            "Another app on this phone holds the Wi-Fi Direct group \"%1\$s\". Close that app, " +
                "or turn Wi-Fi off and on, then connect again.",
            groupName
        )
    )

    companion object {
        /** Every group this app forms starts with this; nothing else is ever removed. */
        const val NAME_PREFIX = "DIRECT-MH-"
        const val PASSPHRASE_LENGTH = 12
        private const val FRAMEWORK_CALL_TIMEOUT_MS = 5_000L
        private const val GROUP_POLL_MS = 250L
        private const val REFORM_SETTLE_MS = 500L

        /** MotoFun 5.4.0 `WifiApUtils.PREFIX`: what its dashes see every time that app connects. */
        const val VENDOR_NAME_PREFIX = "Easyconn_AP-"

        /** The last renamed group this process formed, so a leftover one is still known as ours. */
        @Volatile
        private var lastVendorName: String? = null

        internal fun vendorGroupName(random: java.util.Random): String =
            VENDOR_NAME_PREFIX + (0 until 4).joinToString("") { random.nextInt(10).toString() }

        /** What follows [NAME_PREFIX] in a placeholder exactly as long as [finalName]. */
        private fun placeholderSuffix(finalName: String): String =
            "0".repeat(finalName.length - NAME_PREFIX.length)

        /**
         * [bytes] with the single UTF-16LE occurrence of [from] replaced by [to]; null unless the
         * two are the same length and [from] is there exactly once.
         */
        internal fun swapUtf16(bytes: ByteArray, from: String, to: String): ByteArray? {
            if (from.isEmpty() || from.length != to.length) return null
            val needle = from.toByteArray(Charsets.UTF_16LE)
            val at = (0..bytes.size - needle.size)
                .filter { start -> needle.indices.all { bytes[start + it] == needle[it] } }
                .singleOrNull() ?: return null
            return bytes.copyOf().also { to.toByteArray(Charsets.UTF_16LE).copyInto(it, at) }
        }
        private const val ACTION_SUCCEEDED = -1
        private const val ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnpqrstuvwxyz23456789"

        /** `DIRECT-` + two alphanumerics is the platform's rule; [NAME_PREFIX] satisfies it. */
        internal fun groupName(suffix: String): String = NAME_PREFIX + suffix

        internal fun token(random: SecureRandom, length: Int): String =
            buildString(length) { repeat(length) { append(ALPHABET[random.nextInt(ALPHABET.length)]) } }

        private fun describeReason(reason: Int): String = when (reason) {
            WifiP2pManager.P2P_UNSUPPORTED -> "Wi-Fi Direct unsupported"
            WifiP2pManager.BUSY -> "busy"
            WifiP2pManager.NO_SERVICE_REQUESTS -> "no service requests"
            WifiP2pManager.ERROR -> "internal error"
            else -> "reason $reason"
        }
    }
}
