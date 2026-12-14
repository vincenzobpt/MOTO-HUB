// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors.
// Part of MOTO-HUB. Free software under the GNU AGPL v3; see LICENSE.
package io.motohub.android.shizuku

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.util.Log
import android.view.Surface
import io.motohub.android.BuildConfig
import io.motohub.android.session.ProjectionEventLog
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku

/**
 * The app side of mirroring with the phone's screen off: Shizuku's state, its permission, and the
 * shell-uid [ScreenOffMirrorService] that copies the phone's screen while the phone stays dark.
 */
object ScreenOffMirror {

    private const val TAG = "ScreenOffMirror"
    private const val REQUEST_CODE = 0x4d49
    private const val BIND_TIMEOUT_MS = 8_000L

    /** Shizuku runs (with or without our permission): the rider can be offered the choice. */
    fun available(): Boolean = running()

    /** Shizuku runs and lets MOTO-HUB use it. */
    fun ready(): Boolean = running() && granted()

    /** Shows Shizuku's permission dialog; [onResult] gets the answer on the main thread. */
    fun requestPermission(onResult: (Boolean) -> Unit) {
        if (ready()) {
            onResult(true)
            return
        }
        val listener = object : Shizuku.OnRequestPermissionResultListener {
            override fun onRequestPermissionResult(requestCode: Int, grantResult: Int) {
                if (requestCode != REQUEST_CODE) return
                Shizuku.removeRequestPermissionResultListener(this)
                onResult(grantResult == PackageManager.PERMISSION_GRANTED)
            }
        }
        try {
            Shizuku.addRequestPermissionResultListener(listener)
            Shizuku.requestPermission(REQUEST_CODE)
        } catch (t: Throwable) {
            Shizuku.removeRequestPermissionResultListener(listener)
            Log.w(TAG, "Shizuku permission request failed", t)
            onResult(false)
        }
    }

    @Volatile
    private var service: IScreenOffMirror? = null
    private var waiting: CompletableDeferred<IScreenOffMirror?>? = null
    private val bindLock = Mutex()

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val bound = binder?.takeIf { it.pingBinder() }?.let(IScreenOffMirror.Stub::asInterface)
            service = bound
            waiting?.complete(bound)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
        }
    }

    /**
     * The copy of the phone's screen drawing into [surface]; [onLost] runs once if Shizuku's process dies
     * with it. Null when Shizuku is not ready or the system refused.
     */
    suspend fun open(
        context: Context,
        surface: Surface,
        width: Int,
        height: Int,
        densityDpi: Int,
        onLost: () -> Unit,
    ): AutoCloseable? = withContext(Dispatchers.IO) {
        if (!ready()) {
            ProjectionEventLog.warning("SHIZUKU", "Shizuku is not ready for mirroring with the phone screen off.")
            return@withContext null
        }
        try {
            val svc = bind(context) ?: run {
                ProjectionEventLog.warning("SHIZUKU", "The Shizuku service did not connect within ${BIND_TIMEOUT_MS / 1000} s.")
                return@withContext null
            }
            if (!svc.start(surface, width, height, densityDpi)) {
                ProjectionEventLog.warning("SHIZUKU", "The system refused the copy of the phone's screen.")
                return@withContext null
            }
            val death = IBinder.DeathRecipient { onLost() }
            svc.asBinder().linkToDeath(death, 0)
            val closed = AtomicBoolean(false)
            AutoCloseable {
                if (closed.compareAndSet(false, true)) {
                    runCatching { svc.asBinder().unlinkToDeath(death, 0) }
                    runCatching { svc.stop() }.onFailure { Log.w(TAG, "stop failed", it) }
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (t: Throwable) {
            ProjectionEventLog.error("SHIZUKU", "Mirroring with the phone screen off did not start.", t)
            null
        }
    }

    private suspend fun bind(context: Context): IScreenOffMirror? = bindLock.withLock {
        service?.takeIf { it.asBinder().isBinderAlive }?.let { return it }
        val pending = CompletableDeferred<IScreenOffMirror?>()
        waiting = pending
        Shizuku.bindUserService(userServiceArgs(context), connection)
        withTimeoutOrNull(BIND_TIMEOUT_MS) { pending.await() }
    }

    // version = versionCode: a new APK must not be served by the old build's still-running process.
    private fun userServiceArgs(context: Context) = Shizuku.UserServiceArgs(
        ComponentName(context.packageName, ScreenOffMirrorService::class.java.name),
    )
        .processNameSuffix("screenoff")
        .daemon(false)
        .version(BuildConfig.VERSION_CODE)

    private fun running(): Boolean = try {
        Shizuku.pingBinder() && !Shizuku.isPreV11()
    } catch (t: Throwable) {
        false
    }

    private fun granted(): Boolean = try {
        Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    } catch (t: Throwable) {
        false
    }
}
