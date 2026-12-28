package com.example.tracereader

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 96, 48, 48)
        }
        layout.addView(TextView(this).apply {
            text = "Trace Reader\n\n" +
                "1. Tap the button below.\n" +
                "2. Find Trace Reader in the installed services list and turn it on.\n" +
                "3. If Android asks, allow restricted settings first.\n" +
                "4. Open a reading app and tap Highlight at the top right."
            textSize = 16f
        })
        layout.addView(Button(this).apply {
            text = "Open accessibility settings"
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        })
        setContentView(layout)
    }
}