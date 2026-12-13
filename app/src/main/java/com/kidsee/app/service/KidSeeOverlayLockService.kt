package com.kidsee.app.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.kidsee.core.ui.R
import com.kidsee.core.ui.components.KidSeeMascot
import com.kidsee.core.ui.theme.KidSeeTypography
import com.kidsee.core.ui.theme.WazeWarmWhite
import timber.log.Timber

/**
 * Fullscreen lock overlay that displays over all apps when screen or TV remote
 * is locked by parent or schedule, consuming all touch and hardware/remote keys.
 */
class KidSeeOverlayLockService : Service(), LifecycleOwner, SavedStateRegistryOwner {

    companion object {
        const val EXTRA_LOCK_MODE = "extra_lock_mode"
        const val MODE_SCREEN = "SCREEN"
        const val MODE_REMOTE = "REMOTE"

        var isShowing = false
            private set

        @Volatile
        var currentMode: String = MODE_SCREEN
            private set

        fun show(context: Context, mode: String = MODE_SCREEN) {
            val intent = Intent(context, KidSeeOverlayLockService::class.java).apply {
                putExtra(EXTRA_LOCK_MODE, mode)
            }
            try {
                context.startService(intent)
            } catch (e: Exception) {
                Timber.e(e, "Failed to start KidSeeOverlayLockService")
            }
        }

        fun hide(context: Context) {
            val intent = Intent(context, KidSeeOverlayLockService::class.java)
            context.stopService(intent)
        }
    }

    private var windowManager: WindowManager? = null
    private var overlayView: View? = null

    private val lifecycleRegistry = LifecycleRegistry(this)
    private val savedStateRegistryController = SavedStateRegistryController.create(this)

    override val lifecycle: Lifecycle get() = lifecycleRegistry
    override val savedStateRegistry: SavedStateRegistry get() = savedStateRegistryController.savedStateRegistry

    override fun onCreate() {
        super.onCreate()
        savedStateRegistryController.performRestore(null)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)

        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val requestedMode = intent?.getStringExtra(EXTRA_LOCK_MODE) ?: MODE_SCREEN
        if (overlayView == null || currentMode != requestedMode) {
            currentMode = requestedMode
            removeOverlayView()
            showOverlay(requestedMode)
            isShowing = overlayView != null
        }
        return START_STICKY
    }

    private fun showOverlay(mode: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
            Timber.w("Cannot show lock overlay: ACTION_MANAGE_OVERLAY_PERMISSION not granted")
            return
        }

        val layoutType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        @Suppress("DEPRECATION")
        val flags = WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_FULLSCREEN or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            layoutType,
            flags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
        }

        val rootContainer = object : FrameLayout(this) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                // Consume all TV remote / D-pad / Back / Menu / Volume keys while locked
                if (event.keyCode == KeyEvent.KEYCODE_POWER) {
                    return super.dispatchKeyEvent(event)
                }
                Timber.v("Overlay consumed keyCode=${event.keyCode}")
                return true
            }
        }.apply {
            isFocusable = true
            isFocusableInTouchMode = true
        }

        val composeView = ComposeView(this).apply {
            setViewTreeLifecycleOwner(this@KidSeeOverlayLockService)
            setViewTreeSavedStateRegistryOwner(this@KidSeeOverlayLockService)
            setContent {
                val isRemoteOnly = mode == MODE_REMOTE
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(if (isRemoteOnly) WazeWarmWhite.copy(alpha = 0.94f) else WazeWarmWhite)
                        .pointerInput(Unit) {
                            detectTapGestures { /* Intercept and consume all touches */ }
                        }
                        .padding(32.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    KidSeeMascot(
                        size = 130.dp,
                        isHappy = false,
                        pupilOffsetY = 0.5f
                    )
                    Spacer(modifier = Modifier.height(28.dp))
                    Text(
                        text = stringResource(
                            if (isRemoteOnly) R.string.remote_locked_overlay_title else R.string.lock_overlay_title
                        ),
                        style = KidSeeTypography.headlineLarge.copy(
                            fontWeight = FontWeight.Black,
                            fontSize = 30.sp
                        ),
                        textAlign = TextAlign.Center
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = stringResource(
                            if (isRemoteOnly) R.string.remote_locked_overlay_desc else R.string.lock_overlay_desc
                        ),
                        style = KidSeeTypography.bodyLarge.copy(
                            fontSize = 17.sp,
                            color = Color(0xFF67727E)
                        ),
                        textAlign = TextAlign.Center
                    )
                }
            }
        }

        rootContainer.addView(composeView)
        overlayView = rootContainer
        try {
            windowManager?.addView(overlayView, params)
            rootContainer.requestFocus()
            Timber.d("Lock overlay shown (mode=$mode)")
        } catch (e: Exception) {
            Timber.e(e, "Error showing lock overlay")
            overlayView = null
        }
    }

    private fun removeOverlayView() {
        overlayView?.let {
            try {
                windowManager?.removeView(it)
            } catch (e: Exception) {
                Timber.e(e, "Error removing lock overlay")
            }
            overlayView = null
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        isShowing = false
        removeOverlayView()
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
