package com.example

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExampleUnitTest {

  @Test
  fun `home url uses https chatgpt domain`() {
    assertEquals("https://chatgpt.com/", UrlPolicy.HOME_URL)
  }

  @Test
  fun `chatgpt and openai domains open inside webview`() {
    assertTrue(
        UrlPolicy.shouldOpenInWebView(
            scheme = "https",
            targetHost = "chatgpt.com",
            currentPageHost = "chatgpt.com",
            hasUserGesture = true,
            isPopupWindow = false,
        )
    )
    assertTrue(
        UrlPolicy.shouldOpenInWebView(
            scheme = "https",
            targetHost = "auth.openai.com",
            currentPageHost = "chatgpt.com",
            hasUserGesture = true,
            isPopupWindow = false,
        )
    )
    assertTrue(
        UrlPolicy.shouldOpenInWebView(
            scheme = "https",
            targetHost = "challenges.cloudflare.com",
            currentPageHost = "chatgpt.com",
            hasUserGesture = false,
            isPopupWindow = false,
        )
    )
  }

  @Test
  fun `oauth popups and enterprise sso redirects stay inside webview`() {
    assertTrue(
        UrlPolicy.shouldOpenInWebView(
            scheme = "https",
            targetHost = "accounts.google.com",
            currentPageHost = "auth.openai.com",
            hasUserGesture = true,
            isPopupWindow = true,
        )
    )
    assertTrue(
        UrlPolicy.shouldOpenInWebView(
            scheme = "https",
            targetHost = "sso.company.example",
            currentPageHost = "auth.openai.com",
            hasUserGesture = true,
            isPopupWindow = false,
        )
    )
  }

  @Test
  fun `user-tapped unrelated external https links route externally`() {
    assertFalse(
        UrlPolicy.shouldOpenInWebView(
            scheme = "https",
            targetHost = "en.wikipedia.org",
            currentPageHost = "chatgpt.com",
            hasUserGesture = true,
            isPopupWindow = false,
        )
    )
    assertFalse(
        UrlPolicy.shouldOpenInWebView(
            scheme = "https",
            targetHost = "example.com",
            currentPageHost = "chatgpt.com",
            hasUserGesture = true,
            isPopupWindow = true,
        )
    )
    assertTrue(UrlPolicy.isSafeExternalScheme("https"))
    assertTrue(UrlPolicy.isSafeExternalScheme("mailto"))
    assertTrue(UrlPolicy.isSafeExternalScheme("tel"))
  }

  @Test
  fun `cleartext http and unsafe schemes never open inside webview`() {
    assertFalse(
        UrlPolicy.shouldOpenInWebView(
            scheme = "http",
            targetHost = "chatgpt.com",
            currentPageHost = "chatgpt.com",
            hasUserGesture = false,
            isPopupWindow = false,
        )
    )
    assertFalse(
        UrlPolicy.shouldOpenInWebView(
            scheme = "javascript",
            targetHost = null,
            currentPageHost = "chatgpt.com",
            hasUserGesture = true,
            isPopupWindow = false,
        )
    )
    assertFalse(UrlPolicy.isSafeExternalScheme("file"))
    assertFalse(UrlPolicy.isSafeExternalScheme("javascript"))
    assertFalse(UrlPolicy.isSafeExternalScheme("intent"))
  }
}
