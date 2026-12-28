package com.kilink.next.share

import android.app.Activity
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.database.ContentObserver
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.*
import android.view.*
import android.widget.*
import java.util.concurrent.Executors

/** Share receives only resolved visual tokens from a matching signed KiLink. */
abstract class ThemedActivity : Activity() {
    private val source = Uri.parse("content://com.kilink.next.sharestate/appearance")
    private val worker = Executors.newSingleThreadExecutor()
    private var generation = 0
    private var observing = false
    private var colors: Bundle? = null
    private val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) = refreshTheme()
    }

    override fun onCreate(state: Bundle?) {
        val night = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        if (night == Configuration.UI_MODE_NIGHT_NO) setTheme(android.R.style.Theme_Material_Light_NoActionBar)
        super.onCreate(state)
    }

    override fun onStart() {
        super.onStart()
        if (packageManager.checkSignatures(packageName, "com.kilink.next") != PackageManager.SIGNATURE_MATCH) return
        observing = runCatching { contentResolver.registerContentObserver(source, false, observer) }.isSuccess
        refreshTheme()
    }

    override fun onStop() {
        generation++
        if (observing) contentResolver.unregisterContentObserver(observer)
        observing = false
        super.onStop()
    }

    override fun onDestroy() {
        worker.shutdownNow()
        super.onDestroy()
    }

    private fun refreshTheme() {
        if (worker.isShutdown) return
        val request = ++generation
        worker.execute {
            val palette = runCatching { contentResolver.call(source, "appearance", null, null) }.getOrNull()
                ?: return@execute
            runOnUiThread {
                if (generation == request && !isDestroyed) {
                    colors = palette
                    paint(palette)
                }
            }
        }
    }

    protected fun options(values: List<Any>) = object : ArrayAdapter<Any>(
        this, android.R.layout.simple_spinner_dropdown_item, values
    ) {
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
            super.getView(position, convertView, parent).also { row ->
                colors?.let { (row as TextView).setTextColor(it.getInt("text")) }
            }
        override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View =
            super.getDropDownView(position, convertView, parent).also { row ->
                colors?.let {
                    (row as TextView).setTextColor(it.getInt("text"))
                    row.setBackgroundColor(it.getInt("elevated"))
                }
            }
    }

    @Suppress("DEPRECATION")
    private fun paint(tokens: Bundle) {
        fun color(key: String) = tokens.getInt(key)
        val light = !tokens.getBoolean("dark")
        val radius = tokens.getFloat("radius") * resources.displayMetrics.density
        val bars = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        window.decorView.apply {
            systemUiVisibility = if (light) systemUiVisibility or bars else systemUiVisibility and bars.inv()
            setBackgroundColor(color("canvas"))
        }
        window.statusBarColor = color("canvas")
        window.navigationBarColor = color("canvas")
        val scroll = findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as ScrollView
        val body = scroll.getChildAt(0) as LinearLayout
        val gap = (10 * resources.displayMetrics.density).toInt()
        scroll.setPadding(gap, gap, gap, gap)
        body.background = GradientDrawable().apply {
            cornerRadius = radius
            if (tokens.getBoolean("glass")) colors = intArrayOf(color("elevated"), color("surface"))
            else setColor(color("surface"))
            setStroke(1, color("border"))
        }
        for (i in 0 until body.childCount) {
            when (val item = body.getChildAt(i)) {
                is CheckBox -> {
                    item.setTextColor(color("text"))
                    item.buttonTintList = ColorStateList.valueOf(color("accent"))
                }
                is Button -> {
                    item.setTextColor(color("ink"))
                    item.backgroundTintList = null
                    item.background = RippleDrawable(ColorStateList.valueOf(color("secondary")),
                        GradientDrawable().apply { cornerRadius = radius; setColor(color("accent")) }, null)
                }
                is TextView -> item.setTextColor(color(if (item.textSize < 16 * resources.displayMetrics.density) "secondary" else "text"))
                is Spinner -> {
                    item.backgroundTintList = ColorStateList.valueOf(color("accent"))
                    (item.adapter as? ArrayAdapter<*>)?.notifyDataSetChanged()
                }
            }
        }
    }
}
