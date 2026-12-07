package com.example

import android.Manifest
import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.provider.Settings
import android.net.http.SslError
import android.os.Bundle
import android.os.Build
import android.os.Environment
import android.os.Message
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

class MainActivity : ComponentActivity() {

  private lateinit var rootContainer: FrameLayout
  private lateinit var progressBar: ProgressBar
  private lateinit var errorContainer: LinearLayout
  private lateinit var errorTitleView: TextView
  private lateinit var errorMessageView: TextView
  private lateinit var errorActionButton: Button

  private var mainWebView: WebView? = null
  private var popupWebView: WebView? = null

  private var pendingFileCallback: ValueCallback<Array<Uri>>? = null
  private var pendingWebPermissionRequest: PermissionRequest? = null

  private var hasLoadedContent = false
  private var isShowingOfflineError = false
  private var pendingRetryUrl: String? = null
  private var lastCrashElapsedMs = 0L
  private var lastRootBackElapsedMs = 0L

  private lateinit var connectivityManager: ConnectivityManager
  private var networkCallback: ConnectivityManager.NetworkCallback? = null

  private lateinit var fileChooserLauncher: ActivityResultLauncher<Intent>
  private lateinit var mediaPermissionLauncher: ActivityResultLauncher<Array<String>>
  private lateinit var storagePermissionLauncher: ActivityResultLauncher<Array<String>>

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)

    configureEdgeToEdge()
    setupActivityResultLaunchers()
    buildViewHierarchy()
    setContentView(rootContainer)
    requestStoragePermissions()
    applyImmersiveMode()
    setupBackNavigation()
    setupConnectivityMonitoring()

    val webView = createConfiguredWebView(isPopup = false)
    attachMainWebView(webView)

    if (savedInstanceState != null) {
      val restored = webView.restoreState(savedInstanceState)
      if (restored == null) {
        loadInitialPage(webView)
      }
    } else {
      loadInitialPage(webView)
    }
  }

  override fun onResume() {
    super.onResume()
    applyImmersiveMode()
    mainWebView?.onResume()
    mainWebView?.resumeTimers()
    popupWebView?.onResume()
  }

  override fun onPause() {
    CookieManager.getInstance().flush()
    popupWebView?.onPause()
    mainWebView?.onPause()
    mainWebView?.pauseTimers()
    super.onPause()
  }

  override fun onStop() {
    CookieManager.getInstance().flush()
    super.onStop()
  }

  override fun onSaveInstanceState(outState: Bundle) {
    super.onSaveInstanceState(outState)
    mainWebView?.saveState(outState)
  }

  override fun onWindowFocusChanged(hasFocus: Boolean) {
    super.onWindowFocusChanged(hasFocus)
    if (hasFocus) {
      applyImmersiveMode()
    }
  }

  override fun onDestroy() {
    networkCallback?.let { callback ->
      runCatching { connectivityManager.unregisterNetworkCallback(callback) }
    }
    networkCallback = null

    pendingFileCallback?.onReceiveValue(null)
    pendingFileCallback = null
    pendingWebPermissionRequest?.deny()
    pendingWebPermissionRequest = null

    destroyWebView(popupWebView)
    popupWebView = null
    destroyWebView(mainWebView)
    mainWebView = null

    super.onDestroy()
  }

  private fun configureEdgeToEdge() {
    // Keep edge-to-edge so the black root background fills the status-bar/camera area.
    // The WebView itself is inset below the status bar and display cutout.
    WindowCompat.setDecorFitsSystemWindows(window, false)
    window.statusBarColor = Color.TRANSPARENT
  }

  private fun applyImmersiveMode() {
    val controller = WindowInsetsControllerCompat(window, window.decorView)
    controller.systemBarsBehavior =
        WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    controller.isAppearanceLightStatusBars = false
    controller.show(WindowInsetsCompat.Type.statusBars())
    // Preserve the app's existing immersive navigation-bar behavior.
    controller.hide(WindowInsetsCompat.Type.navigationBars())
  }

  private fun setupActivityResultLaunchers() {
    fileChooserLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
          val callback = pendingFileCallback ?: return@registerForActivityResult
          pendingFileCallback = null
          val uris = extractFileChooserUris(result.resultCode, result.data)
          callback.onReceiveValue(uris)
        }

    mediaPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
          val request = pendingWebPermissionRequest ?: return@registerForActivityResult
          pendingWebPermissionRequest = null

          val grantedResources = mutableListOf<String>()
          for (resource in request.resources) {
            when (resource) {
              PermissionRequest.RESOURCE_AUDIO_CAPTURE -> {
                if (grants[Manifest.permission.RECORD_AUDIO] == true ||
                    hasPermission(Manifest.permission.RECORD_AUDIO)) {
                  grantedResources.add(resource)
                }
              }
              PermissionRequest.RESOURCE_VIDEO_CAPTURE -> {
                if (grants[Manifest.permission.CAMERA] == true ||
                    hasPermission(Manifest.permission.CAMERA)) {
                  grantedResources.add(resource)
                }
              }
            }
          }

          if (grantedResources.isNotEmpty()) {
            request.grant(grantedResources.toTypedArray())
          } else {
            request.deny()
          }
        }

    storagePermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
          openAllFilesAccessSettingsIfNeeded()
        }
  }

  private fun requestStoragePermissions() {
    val permissions = when {
      Build.VERSION.SDK_INT >= 33 -> arrayOf(
          Manifest.permission.READ_MEDIA_IMAGES,
          Manifest.permission.READ_MEDIA_VIDEO,
          Manifest.permission.READ_MEDIA_AUDIO,
      )
      Build.VERSION.SDK_INT >= 29 -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
      else -> arrayOf(
          Manifest.permission.READ_EXTERNAL_STORAGE,
          Manifest.permission.WRITE_EXTERNAL_STORAGE,
      )
    }
    val missing = permissions.filterNot { hasPermission(it) }.toTypedArray()
    if (missing.isNotEmpty()) {
      storagePermissionLauncher.launch(missing)
    } else {
      openAllFilesAccessSettingsIfNeeded()
    }
  }

  private fun openAllFilesAccessSettingsIfNeeded() {
    if (Build.VERSION.SDK_INT < 30 || Environment.isExternalStorageManager()) return
    val prefs = getSharedPreferences("storage_permission_prompt", MODE_PRIVATE)
    if (prefs.getBoolean("all_files_settings_opened", false)) return
    prefs.edit().putBoolean("all_files_settings_opened", true).apply()
    val intent = Intent(
        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
        Uri.parse("package:$packageName"),
    )
    runCatching { startActivity(intent) }.onFailure {
      runCatching {
        startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
      }
    }
  }

  private fun buildViewHierarchy()