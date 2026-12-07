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
    val requested = when {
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
    val missing = requested.filterNot(::hasPermission).toTypedArray()
    if (missing.isNotEmpty()) storagePermissionLauncher.launch(missing)
    else openAllFilesAccessSettingsIfNeeded()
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
      runCatching { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
    }
  }

  private fun buildViewHierarchy() {
    val surfaceColor = ContextCompat.getColor(this, R.color.surface_dark)
    val primaryTextColor = ContextCompat.getColor(this, R.color.text_primary)
    val secondaryTextColor = ContextCompat.getColor(this, R.color.text_secondary)
    val accentColor = ContextCompat.getColor(this, R.color.accent_emerald)

    rootContainer =
        FrameLayout(this).apply {
          layoutParams =
              ViewGroup.LayoutParams(
                  ViewGroup.LayoutParams.MATCH_PARENT,
                  ViewGroup.LayoutParams.MATCH_PARENT,
              )
          // This black background is visible behind the transparent status bar and camera cutout.
          setBackgroundColor(Color.BLACK)
        }

    // Keep app content below the status bar/camera cutout while handling the keyboard.
    ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { view, insets ->
      val statusBarTop = insets.getInsets(WindowInsetsCompat.Type.statusBars()).top
      val cutoutTop = insets.getInsets(WindowInsetsCompat.Type.displayCutout()).top
      val imeBottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
      view.setPadding(0, maxOf(statusBarTop, cutoutTop), 0, imeBottom)
      insets
    }

    val density = resources.displayMetrics.density
    val progressHeightPx = (2f * density).toInt().coerceAtLeast(1)
    progressBar =
        ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
          layoutParams =
              FrameLayout.LayoutParams(
                  FrameLayout.LayoutParams.MATCH_PARENT,
                  progressHeightPx,
                  Gravity.TOP,
              )
          max = 100
          isIndeterminate = false
          visibility = View.GONE
        }

    errorTitleView =
        TextView(this).apply {
          setTextColor(primaryTextColor)
          setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
          gravity = Gravity.CENTER
        }

    errorMessageView =
        TextView(this).apply {
          setTextColor(secondaryTextColor)
          setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
          gravity = Gravity.CENTER
          val topPad = (8f * density).toInt()
          val bottomPad = (20f * density).toInt()
          setPadding(0, topPad, 0, bottomPad)
        }

    val minTouchPx = (48f * density).toInt()
    val horizontalPad = (24f * density).toInt()
    errorActionButton =
        Button(this).apply {
          minHeight = minTouchPx
          minWidth = minTouchPx * 2
          setPadding(horizontalPad, 0, horizontalPad, 0)
          setTextColor(Color.WHITE)
          setBackgroundColor(accentColor)
          setOnClickListener { retryFromError() }
        }

    val containerPad = (32f * density).toInt()
    errorContainer =
        LinearLayout(this).apply {
          layoutParams =
              FrameLayout.LayoutParams(
                  FrameLayout.LayoutParams.MATCH_PARENT,
                  FrameLayout.LayoutParams.MATCH_PARENT,
              )
          orientation = LinearLayout.VERTICAL
          gravity = Gravity.CENTER
          setPadding(containerPad, containerPad, containerPad, containerPad)
          setBackgroundColor(surfaceColor)
          visibility = View.GONE
          addView(errorTitleView)
          addView(errorMessageView)
          addView(errorActionButton)
        }

    rootContainer.addView(errorContainer)
    rootContainer.addView(progressBar)
  }

  private fun attachMainWebView(webView: WebView) {
    mainWebView = webView
    rootContainer.addView(
        webView,
        0,
        FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT,
        ),
    )
  }

  private fun loadInitialPage(webView: WebView) {
    if (!isNetworkAvailable()) {
      showErrorState(
          titleRes = R.string.offline_title,
          messageRes = R.string.offline_message,
          buttonRes = R.string.retry,
          retryUrl = UrlPolicy.HOME_URL,
          offline = true,
      )
      return
    }
    hideErrorState()
    webView.loadUrl(UrlPolicy.HOME_URL)
  }

  @SuppressLint("SetJavaScriptEnabled")
  private fun createConfiguredWebView(isPopup: Boolean): WebView {
    val webView =
        WebView(this).apply {
          contentDescription = getString(R.string.webview_content_description)
          setBackgroundColor(ContextCompat.getColor(context, R.color.surface_dark))
          isVerticalScrollBarEnabled = true
          isHorizontalScrollBarEnabled = false
          overScrollMode = View.OVER_SCROLL_NEVER
        }

    val cookieManager = CookieManager.getInstance()
    cookieManager.setAcceptCookie(true)
    cookieManager.setAcceptThirdPartyCookies(webView, true)

    webView.settings.apply {
      javaScriptEnabled = true
      domStorageEnabled = true
      @Suppress("DEPRECATION")
      databaseEnabled = true
      cacheMode = WebSettings.LOAD_DEFAULT
      useWideViewPort = true
      loadWithOverviewMode = true
      setSupportZoom(true)
      builtInZoomControls = true
      displayZoomControls = false
      mediaPlaybackRequiresUserGesture = false
      allowFileAccess = false
      allowContentAccess = true
      mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
      setSupportMultipleWindows(true)
      javaScriptCanOpenWindowsAutomatically = true
    }

    webView.setDownloadListener { url, userAgent, contentDisposition, mimetype, _ ->
      handleDownload(url, userAgent, contentDisposition, mimetype)
    }

    if (!isPopup) {
      webView.addJavascriptInterface(BlobDownloadBridge(this), "AndroidBlobDownloader")
    }

    webView.webViewClient = createWebViewClient(isPopup)
    webView.webChromeClient = createWebChromeClient(isPopup)
    return webView
  }

  private fun createWebViewClient(isPopup: Boolean): WebViewClient {
    return object : WebViewClient() {
      override fun shouldOverrideUrlLoading(
          view: WebView?,
          request: WebResourceRequest?,
      ): Boolean {
        val uri = request?.url ?: return false

        // Ask Google's official OAuth page to show its account chooser.
        // Preserve the original encoded query string: rebuilding it with
        // getQueryParameter()/appendQueryParameter() can corrupt '+' in scope values.
        if (uri.host.equals("accounts.google.com", ignoreCase = true) &&
            uri.getQueryParameter("prompt").isNullOrBlank() &&
            !uri.getQueryParameter("client_id").isNullOrBlank()) {
          val updatedUri = uri.buildUpon()
              .appendQueryParameter("prompt", "select_account")
              .build()
          view?.loadUrl(updatedUri.toString())
          return true
        }

        val currentHost = view?.url?.let { Uri.parse(it).host }
        val hasGesture = request.hasGesture()

        if (UrlPolicy.shouldOpenInWebView(uri, currentHost, hasGesture, isPopup)) {
          return false
        }

        if (UrlPolicy.isSafeExternalUri(uri)) {
          openExternalUri(uri)
          if (isPopup) {
            closePopupWebView()
          }
        }
        return true
      }

      override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
        super.onPageStarted(view, url, favicon)
        if (!isPopup && view != null) {
          if (isTrustedChatGptUrl(url)) {
            view.addJavascriptInterface(BlobDownloadBridge(this@MainActivity), "AndroidBlobDownloader")
          } else {
            view.removeJavascriptInterface("AndroidBlobDownloader")
          }
        }
        if (!isPopup) {
          progressBar.visibility = View.VISIBLE
          progressBar.progress = 10
        }
      }

      override fun onPageCommitVisible(view: WebView?, url: String?) {
        super.onPageCommitVisible(view, url)
        if (!isPopup) {
          hasLoadedContent = true
          hideErrorState()
        }
      }

      override fun onPageFinished(view: WebView?, url: String?) {
        super.onPageFinished(view, url)
        CookieManager.getInstance().flush()
        if (!isPopup && view != null && isTrustedChatGptUrl(url)) {
          installBlobDownloadScript(view)
        }
        if (!isPopup) {
          progressBar.visibility = View.GONE
          if (url != null && !url.startsWith("about:")) {
            hasLoadedContent = true
          }
        }
      }

      override fun onReceivedError(
          view: WebView?,
          request: WebResourceRequest?,
          error: WebResourceError?,
      ) {
        super.onReceivedError(view, request, error)
        if (request?.isForMainFrame != true || isPopup) return

        progressBar.visibility = View.GONE
        val failedUrl = request.url?.toString() ?: UrlPolicy.HOME_URL
        val offline = !isNetworkAvailable() || isConnectivityError(error?.errorCode)
        showErrorState(
            titleRes = if (offline) R.string.offline_title else R.string.page_error_title,
            messageRes = if (offline) R.string.offline_message else R.string.page_error_message,
            buttonRes = R.string.retry,
            retryUrl = failedUrl,
            offline = offline,
        )
      }

      override fun onReceivedSslError(
          view: WebView?,
          handler: SslErrorHandler?,
          error: SslError?,
      ) {
        handler?.cancel()
        if (isPopup) {
          closePopupWebView()
          return
        }
        if (!hasLoadedContent || error?.url == view?.url) {
          progressBar.visibility = View.GONE
          showErrorState(
              titleRes = R.string.ssl_error_title,
              messageRes = R.string.ssl_error_message,
              buttonRes = R.string.reload,
              retryUrl = UrlPolicy.HOME_URL,
              offline = false,
          )
        }
      }

      override fun onRenderProcessGone(
          view: WebView?,
          detail: RenderProcessGoneDetail?,
      ): Boolean {
        if (isPopup) {
          closePopupWebView()
          return true
        }
        val lastUrl = view?.url ?: UrlPolicy.HOME_URL
        destroyWebView(mainWebView)
        mainWebView = null

        val now = SystemClock.elapsedRealtime()
        val canAutoRecover = (now - lastCrashElapsedMs) > 10_000L
        lastCrashElapsedMs = now

        val replacement = createConfiguredWebView(isPopup = false)
        attachMainWebView(replacement)

        if (canAutoRecover && isNetworkAvailable()) {
          replacement.loadUrl(lastUrl)
        } else {
          showErrorState(
              titleRes = R.string.renderer_crashed_title,
              messageRes = R.string.renderer_crashed_message,
              buttonRes = R.string.reload,
              retryUrl = lastUrl,
              offline = false,
          )
        }
        return true
      }
    }
  }

  private fun createWebChromeClient(isPopup: Boolean): WebChromeClient {
    return object : WebChromeClient() {
      override fun onProgressChanged(view: WebView?, newProgress: Int) {
        super.onProgressChanged(view, newProgress)
        if (!isPopup && errorContainer.visibility != View.VISIBLE) {
          if (newProgress in 1..99) {
            progressBar.visibility = View.VISIBLE
            progressBar.progress = newProgress
          } else {
            progressBar.visibility = View.GONE
          }
        }
      }

      override fun onCreateWindow(
          view: WebView?,
          isDialog: Boolean,
          isUserGesture: Boolean,
          resultMsg: Message?,
      ): Boolean {
        if (isPopup) return false

        // If user tapped a direct external link with target="_blank", route directly to browser.
        val hitTest = view?.hitTestResult
        if (isUserGesture &&
            (hitTest?.type == WebView.HitTestResult.SRC_ANCHOR_TYPE ||
                hitTest?.type == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE)) {
          val extraUrl = hitTest.extra
          if (!extraUrl.isNullOrBlank()) {
            val uri = Uri.parse(extraUrl)
            val currentHost = view.url?.let { Uri.parse(it).host }
            if (!UrlPolicy.shouldOpenInWebView(uri, currentHost, hasUserGesture = true, isPopupWindow = false)) {
              if (UrlPolicy.isSafeExternalUri(uri)) {
                openExternalUri(uri)
              }
              return false
            }
          }
        }

        val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
        closePopupWebView()

        val childWebView = createConfiguredWebView(isPopup = true)
        popupWebView = childWebView
        rootContainer.addView(
            childWebView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        transport.webView = childWebView
        resultMsg.sendToTarget()
        return true
      }

      override fun onCloseWindow(window: WebView?) {
        super.onCloseWindow(window)
        if (window == popupWebView) {
          closePopupWebView()
        }
      }

      override fun onShowFileChooser(
          webView: WebView?,
          filePathCallback: ValueCallback<Array<Uri>>?,
          fileChooserParams: FileChooserParams?,
      ): Boolean {
        pendingFileCallback?.onReceiveValue(null)
        pendingFileCallback = filePathCallback ?: return false

        val intent =
            try {
              fileChooserParams?.createIntent()
            } catch (_: Exception) {
              null
            }
                ?: Intent(Intent.ACTION_GET_CONTENT).apply {
                  addCategory(Intent.CATEGORY_OPENABLE)
                  type = "*/*"
                }

        return try {
          fileChooserLauncher.launch(intent)
          true
        } catch (_: ActivityNotFoundException) {
          pendingFileCallback?.onReceiveValue(null)
          pendingFileCallback = null
          false
        }
      }

      override fun onPermissionRequest(request: PermissionRequest?) {
        if (request == null) return
        val neededAndroidPermissions = mutableListOf<String>()
        val immediatelyGranted = mutableListOf<String>()

        for (resource in request.resources) {
          when (resource) {
            PermissionRequest.RESOURCE_AUDIO_CAPTURE -> {
              if (hasPermission(Manifest.permission.RECORD_AUDIO)) {
                immediatelyGranted.add(resource)
              } else {
                neededAndroidPermissions.add(Manifest.permission.RECORD_AUDIO)
              }
            }
            PermissionRequest.RESOURCE_VIDEO_CAPTURE -> {
              if (hasPermission(Manifest.permission.CAMERA)) {
                immediatelyGranted.add(resource)
              } else {
                neededAndroidPermissions.add(Manifest.permission.CAMERA)
              }
            }
          }
        }

        if (neededAndroidPermissions.isEmpty()) {
          if (immediatelyGranted.isNotEmpty()) {
            request.grant(immediatelyGranted.toTypedArray())
          } else {
            request.deny()
          }
          return
        }

        pendingWebPermissionRequest?.deny()
        pendingWebPermissionRequest = request
        mediaPermissionLauncher.launch(neededAndroidPermissions.distinct().toTypedArray())
      }

      override fun onPermissionRequestCanceled(request: PermissionRequest?) {
        if (request == pendingWebPermissionRequest) {
          pendingWebPermissionRequest = null
        }
      }
    }
  }

  private fun setupBackNavigation() {
    onBackPressedDispatcher.addCallback(
        this,
        object : OnBackPressedCallback(true) {
          override fun handleOnBackPressed() {
            val popup = popupWebView
            if (popup != null) {
              if (popup.canGoBack()) {
                popup.goBack()
              } else {
                closePopupWebView()
              }
              return
            }

            val webView = mainWebView
            if (webView != null && webView.canGoBack()) {
              webView.goBack()
              return
            }

            // Prevent single accidental edge-swipe from closing the app when at root.
            val now = SystemClock.elapsedRealtime()
            if (now - lastRootBackElapsedMs < 1500L) {
              moveTaskToBack(true)
            } else {
              lastRootBackElapsedMs = now
            }
          }
        },
    )
  }

  private fun setupConnectivityMonitoring() {
    connectivityManager =
        getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    val callback =
        object : ConnectivityManager.NetworkCallback() {
          override fun onAvailable(network: Network) {
            runOnUiThread {
              if (isShowingOfflineError) {
                retryFromError()
              }
            }
          }

          override fun onLost(network: Network) {
            runOnUiThread {
              if (!isNetworkAvailable() && !hasLoadedContent) {
                showErrorState(
                    titleRes = R.string.offline_title,
                    messageRes = R.string.offline_message,
                    buttonRes = R.string.retry,
                    retryUrl = pendingRetryUrl ?: mainWebView?.url ?: UrlPolicy.HOME_URL,
                    offline = true,
                )
              }
            }
          }
        }
    networkCallback = callback
    runCatching { connectivityManager.registerDefaultNetworkCallback(callback) }
  }

  private fun isNetworkAvailable(): Boolean {
    val activeNetwork = connectivityManager.activeNetwork ?: return false
    val capabilities = connectivityManager.getNetworkCapabilities(activeNetwork) ?: return false
    return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
  }

  private fun showErrorState(
      titleRes: Int,
      messageRes: Int,
      buttonRes: Int,
      retryUrl: String,
      offline: Boolean,
  ) {
    pendingRetryUrl = retryUrl
    isShowingOfflineError = offline
    errorTitleView.setText(titleRes)
    errorMessageView.setText(messageRes)
    errorActionButton.setText(buttonRes)
    errorContainer.visibility = View.VISIBLE
    mainWebView?.visibility = View.INVISIBLE
  }

  private fun hideErrorState() {
    isShowingOfflineError = false
    errorContainer.visibility = View.GONE
    mainWebView?.visibility = View.VISIBLE
  }

  private fun retryFromError() {
    if (!isNetworkAvailable()) {
      showErrorState(
          titleRes = R.string.offline_title,
          messageRes = R.string.offline_message,
          buttonRes = R.string.retry,
          retryUrl = pendingRetryUrl ?: UrlPolicy.HOME_URL,
          offline = true,
      )
      return
    }
    val targetUrl = pendingRetryUrl ?: mainWebView?.url ?: UrlPolicy.HOME_URL
    hideErrorState()
    mainWebView?.loadUrl(targetUrl)
  }

  private fun closePopupWebView() {
    val popup = popupWebView ?: return
    popupWebView = null
    destroyWebView(popup)
  }

  private fun destroyWebView(webView: WebView?) {
    if (webView == null) return
    (webView.parent as? ViewGroup)?.removeView(webView)
    webView.stopLoading()
    webView.webChromeClient = null
    webView.removeAllViews()
    webView.destroy()
  }

  private fun isTrustedChatGptUrl(url: String?): Boolean {
    val host = url?.let { Uri.parse(it).host } ?: return false
    return host.equals("chatgpt.com", true) || host.endsWith(".chatgpt.com", true) ||
        host.equals("openai.com", true) || host.endsWith(".openai.com", true) ||
        host.equals("oaiusercontent.com", true) || host.endsWith(".oaiusercontent.com", true)
  }

  private fun installBlobDownloadScript(webView: WebView) {
    webView.evaluateJavascript(
        """
        (function() {
          if (window.__chatgptNativeBlobDownloadsInstalled) return;
          window.__chatgptNativeBlobDownloadsInstalled = true;

          var bridge = window.AndroidBlobDownloader;
          if (!bridge) return;
          var originalAnchorClick = HTMLAnchorElement.prototype.click;

          function saveBlobUrl(href, name) {
            if (!href || (!href.startsWith('blob:') && !href.startsWith('data:'))) return false;
            fetch(href, { credentials: 'include' })
              .then(function(response) {
                if (!response.ok) throw new Error('Download request failed: ' + response.status);
                return response.blob();
              })
              .then(async function(blob) {
                if (!blob || blob.size === 0) throw new Error('Empty download');
                bridge.beginDownload(name || 'chatgpt-download', blob.type || 'application/octet-stream');
                var bytes = new Uint8Array(await blob.arrayBuffer());
                var chunkSize = 128 * 1024;
                for (var offset = 0; offset < bytes.length; offset += chunkSize) {
                  var part = bytes.subarray(offset, Math.min(offset + chunkSize, bytes.length));
                  var binary = '';
                  for (var i = 0; i < part.length; i++) binary += String.fromCharCode(part[i]);
                  bridge.appendDownloadChunk(btoa(binary));
                }
                bridge.finishDownload();
              })
              .catch(function(error) {
                try { bridge.cancelDownload(); } catch (_) {}
                console.error('Native ChatGPT download failed', error);
              });
            return true;
          }

          HTMLAnchorElement.prototype.click = function() {
            var href = this.href || this.getAttribute('href') || '';
            var name = this.getAttribute('download') || 'chatgpt-download';
            if (saveBlobUrl(href, name)) return;
            return originalAnchorClick.call(this);
          };

          document.addEventListener('click', function(event) {
            var path = typeof event.composedPath === 'function' ? event.composedPath() : [];
            var anchor = null;
            for (var i = 0; i < path.length; i++) {
              if (path[i] && path[i].tagName === 'A') { anchor = path[i]; break; }
            }
            if (!anchor && event.target && event.target.closest) anchor = event.target.closest('a');
            if (!anchor) return;
            var href = anchor.href || anchor.getAttribute('href') || '';
            if (!href.startsWith('blob:') && !href.startsWith('data:')) return;
            event.preventDefault();
            event.stopPropagation();
            if (event.stopImmediatePropagation) event.stopImmediatePropagation();
            saveBlobUrl(href, anchor.getAttribute('download') || 'chatgpt-download');
          }, true);
        })();
        """.trimIndent(),
        null
    )
  }

  private fun openExternalUri(uri: Uri) {
    val intent =
        Intent(Intent.ACTION_VIEW, uri).apply {
          addCategory(Intent.CATEGORY_BROWSABLE)
          addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    runCatching { startActivity(intent) }
  }

  private fun handleDownload(
      url: String?,
      userAgent: String?,
      contentDisposition: String?,
      mimetype: String?,
  ) {
    if (url.isNullOrBlank()) return
    val uri = Uri.parse(url)
    if (!UrlPolicy.isHttpsUrl(uri)) return

    try {
      val fileName = URLUtil.guessFileName(url, contentDisposition, mimetype)
      val extension = fileName.substringAfterLast('.', "").lowercase()
      val resolvedMime = mimetype?.substringBefore(";")?.lowercase()
      val isImage = resolvedMime?.startsWith("image/") == true ||
          extension in setOf("png", "jpg", "jpeg", "webp", "gif", "heic")
      val isVideo = resolvedMime?.startsWith("video/") == true ||
          extension in setOf("mp4", "webm", "mov", "m4v")
      val publicDirectory = when {
        isImage -> Environment.DIRECTORY_PICTURES + "/ChatGPT"
        isVideo -> Environment.DIRECTORY_MOVIES + "/ChatGPT"
        else -> Environment.DIRECTORY_DOWNLOADS + "/ChatGPT"
      }
      val request =
          DownloadManager.Request(uri).apply {
            if (!resolvedMime.isNullOrBlank()) setMimeType(resolvedMime)
            val cookie = CookieManager.getInstance().getCookie(url)
            if (!cookie.isNullOrBlank()) addRequestHeader("Cookie", cookie)
            if (!userAgent.isNullOrBlank()) addRequestHeader("User-Agent", userAgent)
            setTitle(fileName)
            setDescription("Downloading from ChatGPT")
            setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            setDestinationInExternalPublicDir(publicDirectory, fileName)
          }
      val dm = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
      dm.enqueue(request)
      Toast.makeText(this, "Download started: $fileName", Toast.LENGTH_SHORT).show()
    } catch (error: Exception) {
      Toast.makeText(this, "Couldn't start download", Toast.LENGTH_SHORT).show()
      openExternalUri(uri)
    }
  }

  private fun extractFileChooserUris(resultCode: Int, data: Intent?): Array<Uri>? {
    if (resultCode != RESULT_OK || data == null) return null
    val clipData = data.clipData
    if (clipData != null && clipData.itemCount > 0) {
      return Array(clipData.itemCount) { index -> clipData.getItemAt(index).uri }
    }
    return WebChromeClient.FileChooserParams.parseResult(resultCode, data)
  }

  private fun hasPermission(permission: String): Boolean {
    return ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
  }

  private fun isConnectivityError(errorCode: Int?): Boolean {
    return errorCode == WebViewClient.ERROR_HOST_LOOKUP ||
        errorCode == WebViewClient.ERROR_CONNECT ||
        errorCode == WebViewClient.ERROR_TIMEOUT ||
        errorCode == WebViewClient.ERROR_IO
  }
}
