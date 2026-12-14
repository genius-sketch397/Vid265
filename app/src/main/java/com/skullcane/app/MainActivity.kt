package com.skullcane.app

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity

/** Opens the single configured test site in the built-in stream-detecting browser. */
class MainActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        BrowserActivity.start(this, TEST_SITE)
        finish()
    }

    companion object {
        const val TEST_SITE = "https://movieboxhd.net/"
    }
}
