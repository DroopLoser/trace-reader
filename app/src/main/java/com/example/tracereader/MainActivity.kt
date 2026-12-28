package com.example.tracereader

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

class MainActivity : Activity() {

    companion object {
        const val PREFS = "trace_reader"
        const val KEY = "reading_apps"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        val selected = HashSet(
            prefs.getStringSet(KEY, ReaderAccessibilityService.DEFAULT_APPS)
                ?: ReaderAccessibilityService.DEFAULT_APPS
        )

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 80, 40, 40)
        }
        root.addView(TextView(this).apply {
            text = "1. Turn on Trace Reader under Accessibility.\n" +
                "2. Tick the apps where highlighting should work."
            textSize = 15f
        })
        root.addView(Button(this).apply {
            text = "Open accessibility settings"
            setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        })
        root.addView(TextView(this).apply {
            text = "\nReading apps"
            textSize = 17f
        })

        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val pm = packageManager
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        pm.queryIntentActivities(launcher, 0)
            .map { it.activityInfo.packageName to it.loadLabel(pm).toString() }
            .distinctBy { it.first }
            .sortedBy { it.second.lowercase() }
            .forEach { (pkg, label) ->
                list.addView(CheckBox(this).apply {
                    text = "$label\n$pkg"
                    isChecked = pkg in selected
                    setOnCheckedChangeListener { _, on ->
                        if (on) selected.add(pkg) else selected.remove(pkg)
                        prefs.edit().putStringSet(KEY, HashSet(selected)).apply()
                    }
                })
            }

        val scroll = ScrollView(this).apply { addView(list) }
        root.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        setContentView(root)
    }
}
