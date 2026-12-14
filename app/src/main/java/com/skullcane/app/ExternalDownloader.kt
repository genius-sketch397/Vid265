package com.skullcane.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.webkit.CookieManager
import android.widget.Toast

/** Hands a link over to the 1DM+ download manager app (or 1DM if that is what is installed). */
object ExternalDownloader {

    private val PACKAGES = listOf(
        "idm.internet.download.manager.plus",
        "idm.internet.download.manager"
    )

    fun intentFor(url: String, referer: String?, ua: String?): List<Intent> {
        val headers = Bundle()
        if (!referer.isNullOrBlank()) headers.putString("Referer", referer)
        if (!ua.isNullOrBlank()) headers.putString("User-Agent", ua)
        CookieManager.getInstance().getCookie(url)?.let { headers.putString("Cookie", it) }
        return PACKAGES.map { pkg ->
            Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                setPackage(pkg)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                // Browser-style extras; apps that understand them can reuse the page's session.
                putExtra("com.android.browser.headers", headers)
                if (!referer.isNullOrBlank()) putExtra(Intent.EXTRA_REFERRER, Uri.parse(referer))
            }
        }
    }

    /** Returns true if 1DM+ accepted the link. */
    fun send(ctx: Context, url: String, referer: String?, ua: String?): Boolean {
        for (intent in intentFor(url, referer, ua)) {
            try {
                ctx.startActivity(intent)
                return true
            } catch (e: Exception) {
                // try the next package
            }
        }
        Toast.makeText(ctx, R.string.dm_not_installed, Toast.LENGTH_LONG).show()
        return false
    }
}
