// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors.
// Part of MOTO-HUB. Free software under the GNU AGPL v3; see LICENSE.
//
// The shell-identity context and the power calls follow scrcpy (Apache-2.0, Genymobile); the copy
// of display 0 and the panel power through SurfaceControl/DisplayControl follow NOCTO (OpenUU-NG,
// MIT License, Copyright (c) 2026 onekb).
package io.motohub.android.shizuku

import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Build
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import java.lang.reflect.Method
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * Runs in Shizuku's shell-uid process. Makes a copy of the phone's own screen (display 0) drawing
 * into the mirroring encoder's surface, and keeps the phone awake with its panel off while the copy
 * exists, as `scrcpy --turn-screen-off` does: the phone looks asleep, the dash keeps showing it.
 *
 * The phone must stay unlocked under the copy, or the dash shows the lock screen: it is never let
 * time out. The power key is the rider's way to the phone: pressed with the panel off, the phone
 * wakes with its panel lit (and locked, if the rider set it so) and stays lit; pressed again, it goes
 * dark again. A locked phone is never woken dark: it waits, lit or asleep, for the rider to unlock it,
 * and goes dark then.
 */
class ScreenOffMirrorService() : IScreenOffMirror.Stub() {

    /** Shizuku prefers this constructor when it exists; the context itself is not needed. */
    @Suppress("UNUSED_PARAMETER")
    constructor(context: Context) : this()

    private val lock = Any()

    // All guarded by `lock`.
    private var display: VirtualDisplay? = null
    private var keeper: Thread? = null
    private var panelOff = false
    private var panelControlUnavailable = false
    // The rider lit the phone with the power key: it stays lit until the next press.
    private var litByRider = false

    private var powerManager: Any? = null
    private var displayManagerService: Any? = null

    init {
        // A process killed while holding auto brightness off left a marker; the rider's setting comes back.
        restoreAutoBrightness()
    }

    override fun start(surface: Surface, width: Int, height: Int, dpi: Int): Boolean = try {
        synchronized(lock) {
            display?.release()
            display = null
            val ctor = DisplayManager::class.java.getDeclaredConstructor(Context::class.java)
            ctor.isAccessible = true
            val manager = ctor.newInstance(ShellContext.get())
            display = MIRROR_FLAGS.firstNotNullOfOrNull { flags ->
                try {
                    manager.createVirtualDisplay("MOTO-HUB mirror", width, height, dpi, surface, flags)
                } catch (t: Throwable) {
                    Log.w(TAG, "mirror with flags 0x${flags.toString(16)} refused", t)
                    null
                }
            } ?: error("every flag set was refused")
            Log.i(TAG, "mirror ${width}x$height/$dpi on display ${display?.display?.displayId}")
            darkenNow()
            startKeeper()
        }
        true
    } catch (t: Throwable) {
        Log.e(TAG, "start failed", t)
        false
    }

    override fun stop() {
        synchronized(lock) {
            keeper?.interrupt()
            keeper = null
            display?.release()
            display = null
            releasePhone()
        }
    }

    /** Transaction 16777114: Shizuku calls it when the app unbinds with remove = true. */
    override fun destroy() {
        stop()
        exitProcess(0)
    }

    private fun startKeeper() {
        if (keeper != null) return
        keeper = Thread({
            while (!Thread.currentThread().isInterrupted) {
                try {
                    Thread.sleep(KEEP_INTERVAL_MS)
                } catch (_: InterruptedException) {
                    return@Thread
                }
                try {
                    synchronized(lock) { if (display != null) keepPhone() }
                } catch (t: Throwable) {
                    Log.w(TAG, "keeping the phone awake failed", t)
                }
            }
        }, "ScreenOffMirrorKeeper").apply {
            isDaemon = true
            start()
        }
    }

    /** At start, with the phone in use: the panel goes off at once, before a timeout could lock the phone. */
    private fun darkenNow() {
        litByRider = false
        // A locked phone is left lit for the rider to unlock: the keeper darkens it after.
        if (panelOff || !isInteractive() || keyguardLocked()) return
        if (!canControlPanel()) {
            panelControlUnavailable = true
            Log.w(TAG, "the phone's panel cannot be powered off: the copy runs with it lit")
            return
        }
        userActivity()
        panelOff = true
        darkenPanel()
        holdAutoBrightness()
    }

    /** Every [KEEP_INTERVAL_MS], holding `lock`. */
    private fun keepPhone() {
        if (isInteractive()) {
            when {
                // Not sticky: the system lights the panel again on a brightness change (OnePlus 13).
                panelOff -> {
                    userActivity()
                    setPanel(on = false, quiet = true)
                }
                // Never a timeout: it would lock the phone and put the lock screen on the dash.
                litByRider || panelControlUnavailable -> userActivity()
                // Unlocked after a lock: the copy goes on with the panel dark.
                !keyguardLocked() -> darkenNow()
                // Lit and locked by anything else: the system's, until the rider unlocks it.
            }
            return
        }
        if (panelControlUnavailable) return
        if (panelOff && sleptByPowerButton()) {
            // The rider wants the phone: lit, and left lit until the next press.
            litByRider = true
            panelOff = false
            wakeUp()
            waitUntil(awake = true)
            setPanel(on = true)
            restoreAutoBrightness()
            Log.i(TAG, "power key with the panel off: the phone woken with its panel lit")
            return
        }
        litByRider = false
        // Locked: woken dark, the dash would show a lock screen nobody can see to unlock. It waits for the rider.
        if (keyguardLocked()) return
        // Asleep by the power key with the panel lit, or by anything else: awake again, dark.
        wakeUp()
        waitUntil(awake = true)
        panelOff = true
        darkenPanel()
        holdAutoBrightness()
        Log.i(TAG, "the phone woken for the copy, its panel off")
    }

    /** Copy gone: the phone it held dark goes back to sleep, and only then is the panel the system's again. */
    private fun releasePhone() {
        if (!panelOff) return
        panelOff = false
        goToSleep()
        waitUntil(awake = false)
        setPanel(on = true)
        restoreAutoBrightness()
    }

    /** The panel lights some time after a wake-up, and one still off refuses to be turned off: asked until it takes. */
    private fun darkenPanel() {
        val deadline = SystemClock.uptimeMillis() + PANEL_LIT_WAIT_MS
        while (SystemClock.uptimeMillis() < deadline) {
            if (setPanel(on = false, quiet = true)) return
            SystemClock.sleep(50)
        }
        Log.w(TAG, "the panel has not taken the power off yet: asked again at every tick")
    }

    private fun waitUntil(awake: Boolean) {
        val deadline = SystemClock.uptimeMillis() + WAKE_WAIT_MS
        while (SystemClock.uptimeMillis() < deadline && isInteractive() != awake) SystemClock.sleep(50)
    }

    /** The keyguard is up. Unknown counts as unlocked: the phone is woken dark, the copy goes on. */
    private fun keyguardLocked(): Boolean = try {
        (ShellContext.get().getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).isKeyguardLocked
    } catch (t: Throwable) {
        Log.w(TAG, "keyguard state unavailable", t)
        false
    }

    // ---- The panel: requestDisplayPower on Android 15+, SurfaceControl's power mode before ----

    private fun canControlPanel(): Boolean = requestDisplayPowerMethod() != null || panelToken() != null

    private fun setPanel(on: Boolean, quiet: Boolean = false): Boolean = try {
        val m = requestDisplayPowerMethod()
        if (m == null) {
            setPanelPowerMode(on)
        } else {
            // A boolean on Android 15, a Display state from 16, where on = STATE_UNKNOWN: the system's own state.
            val arg: Any = if (m.parameterTypes[1] == Boolean::class.javaPrimitiveType) on else if (on) DISPLAY_STATE_UNKNOWN else DISPLAY_STATE_OFF
            (m.invoke(displayManagerService(), DEFAULT_DISPLAY, arg) as? Boolean ?: true)
                .also { if (!it && !quiet) Log.w(TAG, "requestDisplayPower(on = $on) refused") }
        }
    } catch (t: Throwable) {
        Log.w(TAG, "setPanel(on = $on) failed", t)
        false
    }

    private fun requestDisplayPowerMethod(): Method? = try {
        displayManagerService().javaClass.methods.firstOrNull { it.name == "requestDisplayPower" && it.parameterTypes.size == 2 }
    } catch (t: Throwable) {
        null
    }

    /** No request the system weighs: NORMAL on a sleeping phone would light its panel, so "on" is the system's then. */
    private fun setPanelPowerMode(on: Boolean): Boolean {
        if (on && !isInteractive()) return true
        val token = panelToken() ?: return false
        Class.forName("android.view.SurfaceControl")
            .getMethod("setDisplayPowerMode", IBinder::class.java, Int::class.javaPrimitiveType)
            .invoke(null, token, if (on) SURFACE_POWER_MODE_NORMAL else SURFACE_POWER_MODE_OFF)
        return true
    }

    /** The built-in panel's physical display token: from SurfaceControl before Android 14, DisplayControl since. */
    private fun panelToken(): IBinder? = try {
        val surfaceControl = Class.forName("android.view.SurfaceControl")
        val owner = if (surfaceControl.methods.any { it.name == "getPhysicalDisplayIds" }) surfaceControl else displayControl
        owner?.let {
            val ids = it.getMethod("getPhysicalDisplayIds").invoke(null) as LongArray
            // A foldable has two panels: the one display 0 shows on, else the first listed.
            val id = builtInPhysicalId()?.takeIf { pid -> pid in ids } ?: ids.firstOrNull()
            id?.let { pid -> it.getMethod("getPhysicalDisplayToken", Long::class.javaPrimitiveType).invoke(null, pid) as? IBinder }
        }
    } catch (t: Throwable) {
        Log.w(TAG, "panel token unavailable", t)
        null
    }

    private fun builtInPhysicalId(): Long? = try {
        val global = Class.forName("android.hardware.display.DisplayManagerGlobal").getMethod("getInstance").invoke(null)
        val info = global.javaClass.getMethod("getDisplayInfo", Int::class.javaPrimitiveType).invoke(global, DEFAULT_DISPLAY)
        val address = info?.javaClass?.getField("address")?.get(info)
        address?.javaClass?.getMethod("getPhysicalDisplayId")?.invoke(address) as? Long
    } catch (t: Throwable) {
        null
    }

    /** Android 14: DisplayControl lives in services.jar, with its JNI in libandroid_servers. */
    private val displayControl: Class<*>? by lazy { loadDisplayControl() }

    // Runs in Shizuku's shell app_process, not under the app's targetSdk hidden-API policy.
    @SuppressLint("BlockedPrivateApi")
    private fun loadDisplayControl(): Class<*>? = try {
        val create = Class.forName("com.android.internal.os.ClassLoaderFactory").getDeclaredMethod(
            "createClassLoader", String::class.java, String::class.java, String::class.java,
            ClassLoader::class.java, Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType, String::class.java,
        )
        val loader = create.invoke(
            null, android.system.Os.getenv("SYSTEMSERVERCLASSPATH"), null, null, ClassLoader.getSystemClassLoader(), 0, true, null,
        ) as ClassLoader
        val cls = loader.loadClass("com.android.server.display.DisplayControl")
        val load = Runtime::class.java.getDeclaredMethod("loadLibrary0", Class::class.java, String::class.java)
        load.isAccessible = true
        load.invoke(Runtime.getRuntime(), cls, "android_servers")
        cls
    } catch (t: Throwable) {
        Log.w(TAG, "DisplayControl unavailable", t)
        null
    }

    // ---- Power: IPowerManager, as scrcpy calls it ----

    private fun isInteractive(): Boolean = try {
        val pm = power()
        if (Build.VERSION.SDK_INT >= 34) {
            pm.javaClass.getMethod("isDisplayInteractive", Int::class.javaPrimitiveType).invoke(pm, DEFAULT_DISPLAY) as Boolean
        } else {
            pm.javaClass.getMethod("isInteractive").invoke(pm) as Boolean
        }
    } catch (t: Throwable) {
        // Unknown counts as awake: a wrong "asleep" would wake a phone in a pocket for nothing.
        true
    }

    private fun userActivity() {
        try {
            val pm = power()
            pm.javaClass.getMethod(
                "userActivity", Int::class.javaPrimitiveType, Long::class.javaPrimitiveType,
                Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
            ).invoke(pm, DEFAULT_DISPLAY, SystemClock.uptimeMillis(), USER_ACTIVITY_EVENT_OTHER, 0)
        } catch (t: Throwable) {
            Log.w(TAG, "userActivity failed", t)
        }
    }

    private fun wakeUp() {
        try {
            val pm = power()
            pm.javaClass.getMethod(
                "wakeUp", Long::class.javaPrimitiveType, Int::class.javaPrimitiveType, String::class.java, String::class.java,
            ).invoke(pm, SystemClock.uptimeMillis(), WAKE_REASON_APPLICATION, "MOTO-HUB mirroring", SHELL_PACKAGE)
        } catch (t: Throwable) {
            Log.w(TAG, "wakeUp failed", t)
        }
    }

    private fun goToSleep() {
        try {
            val pm = power()
            pm.javaClass.getMethod(
                "goToSleep", Long::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
            ).invoke(pm, SystemClock.uptimeMillis(), GO_TO_SLEEP_REASON_APPLICATION, 0)
        } catch (t: Throwable) {
            Log.w(TAG, "goToSleep failed", t)
        }
    }

    /** Unreadable counts as the power key: otherwise the rider could never bring the phone's screen back. */
    private fun sleptByPowerButton(): Boolean = try {
        val pm = power()
        pm.javaClass.getMethod("getLastSleepReason").invoke(pm) as Int == GO_TO_SLEEP_REASON_POWER_BUTTON
    } catch (t: Throwable) {
        true
    }

    private fun power(): Any = powerManager ?: service("power", "android.os.IPowerManager").also { powerManager = it }

    private fun displayManagerService(): Any =
        displayManagerService ?: service("display", "android.hardware.display.IDisplayManager").also { displayManagerService = it }

    private fun service(name: String, stub: String): Any {
        val binder = Class.forName("android.os.ServiceManager").getDeclaredMethod("getService", String::class.java)
            .invoke(null, name) as IBinder
        return Class.forName("$stub\$Stub").getMethod("asInterface", IBinder::class.java).invoke(null, binder)!!
    }

    // ---- Auto brightness: every brightness ramp powers the panel back on, so it is held off meanwhile ----

    private fun holdAutoBrightness() {
        if (shell("settings", "get", "system", "screen_brightness_mode") != "1") return
        // The marker goes first: without it the rider's setting could be lost.
        if (shell("settings", "put", "global", BRIGHTNESS_MARKER, "1") == null) return
        shell("settings", "put", "system", "screen_brightness_mode", "0")
    }

    private fun restoreAutoBrightness() {
        if (shell("settings", "get", "global", BRIGHTNESS_MARKER) != "1") return
        if (shell("settings", "put", "system", "screen_brightness_mode", "1") == null) return
        shell("settings", "delete", "global", BRIGHTNESS_MARKER)
    }

    private fun shell(vararg command: String): String? = try {
        val process = ProcessBuilder(*command).redirectErrorStream(true).start()
        val out = process.inputStream.bufferedReader().readText().trim()
        if (process.waitFor(SHELL_TIMEOUT_S, TimeUnit.SECONDS) && process.exitValue() == 0) out else null
    } catch (t: Throwable) {
        Log.w(TAG, "${command.joinToString(" ")} failed", t)
        null
    }

    /**
     * The caller identity the system checks: a ContextWrapper that says it is com.android.shell,
     * because DisplayManagerService insists the package name belongs to the calling uid (scrcpy's FakeContext).
     */
    private class ShellContext(base: Context) : ContextWrapper(base) {
        override fun getPackageName() = SHELL_PACKAGE
        override fun getOpPackageName() = SHELL_PACKAGE
        override fun getApplicationContext(): Context = this
        override fun getAttributionSource(): AttributionSource =
            AttributionSource.Builder(Process.SHELL_UID).setPackageName(SHELL_PACKAGE).build()

        companion object {
            @Volatile
            private var instance: ShellContext? = null

            fun get(): ShellContext = instance ?: synchronized(this) {
                instance ?: ShellContext(systemContext()).also { instance = it }
            }

            /** ActivityThread.getSystemContext(), with a bare ActivityThread made first when the process has none. */
            @SuppressLint("PrivateApi", "DiscouragedPrivateApi", "BlockedPrivateApi", "SoonBlockedPrivateApi")
            private fun systemContext(): Context {
                val clazz = Class.forName("android.app.ActivityThread")
                if (Looper.getMainLooper() == null) Looper.prepareMainLooper()
                var thread = clazz.getDeclaredMethod("currentActivityThread").invoke(null)
                if (thread == null) {
                    thread = clazz.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
                    clazz.getDeclaredField("sCurrentActivityThread").apply { isAccessible = true }.set(null, thread)
                    clazz.getDeclaredField("mSystemThread").apply { isAccessible = true }.setBoolean(thread, true)
                    runCatching {
                        val controller = Class.forName("android.app.ConfigurationController")
                            .getDeclaredConstructor(Class.forName("android.app.ActivityThreadInternal"))
                            .apply { isAccessible = true }.newInstance(thread)
                        clazz.getDeclaredField("mConfigurationController").apply { isAccessible = true }.set(thread, controller)
                    }
                }
                return clazz.getDeclaredMethod("getSystemContext").invoke(thread) as Context
            }
        }
    }

    private companion object {
        const val TAG = "ScreenOffMirror"
        const val SHELL_PACKAGE = "com.android.shell"
        const val DEFAULT_DISPLAY = 0
        const val KEEP_INTERVAL_MS = 500L
        const val WAKE_WAIT_MS = 500L
        const val PANEL_LIT_WAIT_MS = 1_000L
        const val SHELL_TIMEOUT_S = 5L
        const val USER_ACTIVITY_EVENT_OTHER = 0
        const val WAKE_REASON_APPLICATION = 2
        const val GO_TO_SLEEP_REASON_APPLICATION = 0
        const val GO_TO_SLEEP_REASON_POWER_BUTTON = 4
        const val DISPLAY_STATE_UNKNOWN = 0
        const val DISPLAY_STATE_OFF = 1
        const val SURFACE_POWER_MODE_OFF = 0
        const val SURFACE_POWER_MODE_NORMAL = 2
        const val BRIGHTNESS_MARKER = "motohub_restore_auto_brightness"

        // Tried in NOCTO's order: public first, then plain, then the presentation variant some ROMs want.
        val MIRROR_FLAGS = listOf(
            DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION or
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
        )
    }
}
