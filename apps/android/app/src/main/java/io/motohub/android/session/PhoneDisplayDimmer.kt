// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors.
// Part of MOTO-HUB. Free software under the GNU AGPL v3; see LICENSE.
package io.motohub.android.session

import io.motohub.android.i18n.motoHubText

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.WindowManager

internal enum class DimAttachStart {
    PROCEED,
    ALREADY_ATTACHED,
    REJECTED
}

internal enum class DimAttachCompletion {
    ATTACHED,
    REMOVE_IMMEDIATELY
}

/**
 * Pure concurrency coordinator for [PhoneDisplayDimmer].
 *
 * Synchronizes overlay visibility, in-flight attachment, and terminal teardown without holding
 * the lock across `WindowManager` IPC. If `stopSession()` calls [close] from an IO thread while
 * the main thread is mid-`addView()`, [completeAttach] instructs the main thread to detach the
 * just-added overlay immediately rather than leaving it stuck on screen.
 */
internal class DisplayDimmerState<T : Any> {
    private val lock = Any()
    private var activeOverlay: T? = null
    private var attaching = false
    private var cancelAttach = false
    private var closed = false

    val isDimmed: Boolean
        get() = synchronized(lock) { !closed && activeOverlay != null }

    fun beginAttach(): DimAttachStart = synchronized(lock) {
        when {
            closed -> DimAttachStart.REJECTED
            activeOverlay != null -> DimAttachStart.ALREADY_ATTACHED
            attaching -> DimAttachStart.REJECTED
            else -> {
                attaching = true
                cancelAttach = false
                DimAttachStart.PROCEED
            }
        }
    }

    fun completeAttach(overlay: T): DimAttachCompletion = synchronized(lock) {
        attaching = false
        if (closed || cancelAttach) {
            cancelAttach = false
            DimAttachCompletion.REMOVE_IMMEDIATELY
        } else {
            activeOverlay = overlay
            DimAttachCompletion.ATTACHED
        }
    }

    fun failAttach() {
        synchronized(lock) {
            attaching = false
            cancelAttach = false
        }
    }

    fun restore(): T? = synchronized(lock) {
        if (attaching) {
            cancelAttach = true
        }
        val existing = activeOverlay
        activeOverlay = null
        existing
    }

    fun close(): T? = synchronized(lock) {
        closed = true
        if (attaching) {
            cancelAttach = true
        }
        val existing = activeOverlay
        activeOverlay = null
        existing
    }
}

/**
 * Keeps the physical panel at a usable minimum brightness without changing captured pixels.
 * The overlay never receives touch events, so the notification shade and the app remain usable.
 */
class PhoneDisplayDimmer(context: Context) {
    private val appContext = context.applicationContext
    private val windowManager = appContext.getSystemService(WindowManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val state = DisplayDimmerState<View>()

    val isDimmed: Boolean
        get() = state.isDimmed

    fun dim(): Boolean {
        if (Looper.myLooper() != Looper.getMainLooper()) return false
        when (state.beginAttach()) {
            DimAttachStart.ALREADY_ATTACHED -> return true
            DimAttachStart.REJECTED -> return false
            DimAttachStart.PROCEED -> Unit
        }
        if (!canDim(appContext)) {
            state.failAttach()
            return false
        }

        val view = View(appContext).apply {
            setBackgroundColor(Color.TRANSPARENT)
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
            PixelFormat.TRANSLUCENT
        ).apply {
            // Keep the overlay transparent so projection frames are unchanged. A non-zero alpha
            // keeps the brightness request active without blocking notification-shade gestures.
            alpha = OVERLAY_ALPHA
            screenBrightness = MIN_DIM_BRIGHTNESS
            buttonBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            title = motoHubText("MOTO-HUB display dimmer")
        }

        val added = runCatching {
            windowManager.addView(view, params)
            true
        }.getOrDefault(false)

        if (!added) {
            state.failAttach()
            return false
        }

        return when (state.completeAttach(view)) {
            DimAttachCompletion.ATTACHED -> true
            DimAttachCompletion.REMOVE_IMMEDIATELY -> {
                removeOverlay(view)
                false
            }
        }
    }

    fun restore() {
        val view = state.restore() ?: return
        detachOnMainThread(view)
    }

    /**
     * Permanently disables this dimmer and detaches any active or in-flight overlay.
     * Safe to invoke from any thread (including `ProjectionSessionService.stopSession()` on IO).
     */
    fun close() {
        val view = state.close() ?: return
        detachOnMainThread(view)
    }

    private fun detachOnMainThread(view: View) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            removeOverlay(view)
        } else {
            mainHandler.post { removeOverlay(view) }
        }
    }

    private fun removeOverlay(view: View) {
        runCatching { windowManager.removeViewImmediate(view) }
    }

    companion object {
        private const val OVERLAY_ALPHA = 0.01f
        private const val MIN_DIM_BRIGHTNESS = 0.01f

        fun canDim(context: Context): Boolean = Settings.canDrawOverlays(context)
    }
}

object PhoneDisplayDimPreferences {
    private const val PREFS_NAME = "phone_display"
    private const val KEY_AUTO_DIM = "auto_dim"

    fun isEnabled(context: Context): Boolean = context.getSharedPreferences(
        PREFS_NAME,
        Context.MODE_PRIVATE
    ).getBoolean(KEY_AUTO_DIM, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_AUTO_DIM, enabled)
            .apply()
    }
}