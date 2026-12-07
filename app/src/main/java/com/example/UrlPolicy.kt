package com.example

import android.net.Uri
import java.util.Locale

internal object UrlPolicy {
  const val HOME_URL = "https://chatgpt.com/"

  private val internalAndAuthExactOrSuffixHosts =
      setOf(
          "chatgpt.com",
          "openai.com",
          "oaistatic.com",
          "oaiusercontent.com",
          "auth0.com",
          "accounts.google.com",
          "accounts.youtube.com",
          "myaccount.google.com",
          "apis.google.com",
          "gstatic.com",
          "appleid.apple.com",
          "idmsa.apple.com",
          "login.microsoftonline.com",
          "login.live.com",
          "account.live.com",
          "msftauth.net",
          "msauth.net",
          "challenges.cloudflare.com",
          "arkoselabs.com",
          "funcaptcha.com",
          "recaptcha.net",
      )

  private val authFlowExactOrSuffixHosts =
      setOf(
          "auth.openai.com",
          "auth0.openai.com",
          "auth0.com",
          "accounts.google.com",
          "appleid.apple.com",
          "idmsa.apple.com",
          "login.microsoftonline.com",
          "login.live.com",
          "account.live.com",
          "challenges.cloudflare.com",
      )

  fun isHttpsUrl(uri: Uri?): Boolean = isHttpsScheme(uri?.scheme)

  fun isHttpsScheme(scheme: String?): Boolean =
      scheme?.equals("https", ignoreCase = true) == true

  fun isSafeExternalUri(uri: Uri?): Boolean = isSafeExternalScheme(uri?.scheme)

  fun isSafeExternalScheme(scheme: String?): Boolean {
    val normalized = scheme?.lowercase(Locale.ROOT) ?: return false
    return normalized == "https" ||
        normalized == "http" ||
        normalized == "mailto" ||
        normalized == "tel"
  }

  fun isInternalOrAuthHost(host: String?): Boolean {
    val normalized = host?.lowercase(Locale.ROOT)?.trimEnd('.') ?: return false
    if (matchesAnyHost(normalized, internalAndAuthExactOrSuffixHosts)) return true
    return normalized == "github.com"
  }

  fun isAuthFlowHost(host: String?): Boolean {
    val normalized = host?.lowercase(Locale.ROOT)?.trimEnd('.') ?: return false
    return matchesAnyHost(normalized, authFlowExactOrSuffixHosts)
  }

  fun shouldOpenInWebView(
      targetUri: Uri?,
      currentPageHost: String?,
      hasUserGesture: Boolean,
      isPopupWindow: Boolean,
  ): Boolean {
    return shouldOpenInWebView(
        scheme = targetUri?.scheme,
        targetHost = targetUri?.host,
        currentPageHost = currentPageHost,
        hasUserGesture = hasUserGesture,
        isPopupWindow = isPopupWindow,
    )
  }

  /**
   * Decides whether a URL should stay inside the WebView.
   * - Cleartext HTTP and non-HTTP schemes are never loaded in WebView.
   * - ChatGPT, OpenAI, and recognized OAuth/CAPTCHA domains stay in WebView.
   * - Popup windows (OAuth) and non-gesture redirects stay in WebView.
   * - Redirects initiated from an authentication domain (e.g. enterprise SSO) stay in WebView.
   * - Explicit user taps on unrelated external links open in the external browser.
   */
  fun shouldOpenInWebView(
      scheme: String?,
      targetHost: String?,
      currentPageHost: String?,
      hasUserGesture: Boolean,
      isPopupWindow: Boolean,
  ): Boolean {
    if (!isHttpsScheme(scheme)) return false
    if (isInternalOrAuthHost(targetHost)) return true
    if (!hasUserGesture) return true
    // Keep OAuth/SSO redirects in the authentication WebView, but do not trap
    // ordinary external links just because they used target="_blank".
    if (isAuthFlowHost(currentPageHost)) return true
    return false
  }

  private fun matchesAnyHost(host: String, domains: Set<String>): Boolean {
    return domains.any { domain -> host == domain || host.endsWith(".$domain") }
  }
}
