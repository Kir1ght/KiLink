package com.kilink.next.share

import android.app.Activity
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import android.widget.*

class MainActivity : Activity() {
    private lateinit var interfaces: Spinner
    private lateinit var refresh: Button
    private lateinit var consent: CheckBox
    private lateinit var toggle: Button
    private lateinit var status: TextView
    private var session: Session? = null
    private val permission = "android.permission.ACCESS_LOCAL_NETWORK"

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(FLAG_SECURE)
        val padding = (20 * resources.displayMetrics.density).toInt()
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding, padding, padding)
        }
        setContentView(ScrollView(this).apply {
            fitsSystemWindows = true
            addView(content)
        })
        fun label(value: String, size: Float = 16f) = TextView(this).apply {
            textSize = size
            text = value
            setPadding(0, padding / 2, 0, padding / 2)
            content.addView(this)
        }
        label("KiLink · Раздача", 24f)
        content.addView(Button(this).apply {
            text = "Проверка утечек без раздачи"
            setOnClickListener { startActivity(android.content.Intent(this@MainActivity,LeakActivity::class.java)) }
        })
        label("1. Включите VPN KiLink (VK или Xray) и защищённую точку доступа Wi-Fi вручную.\n" +
            "2. Подключите клиент и выберите адрес его шлюза.\n" +
            "3. Запустите раздачу и вручную настройте SOCKS5 с DNS через прокси на клиенте.")
        interfaces = Spinner(this).also { content.addView(it) }
        refresh = Button(this).apply {
            text = "Обновить список"
            setOnClickListener { reload() }
            content.addView(this)
        }
        label("Только TCP к публичным IPv4. SOCKS5 передаёт пароль без шифрования. Используйте только доверенную сеть. Экран останется включённым. При уходе с экрана или потере VPN раздача остановится.", 14f)
        consent = CheckBox(this).apply {
            text = "Это моя точка доступа. Разрешаю клиентам этой подсети пользоваться VPN по паролю."
            content.addView(this)
        }
        toggle = Button(this).apply {
            setOnClickListener { if (session == null) begin() else finishSession("Остановлено") }
            content.addView(this)
        }
        status = label("", 18f)
        finishSession("")
        reload()
    }

    private fun reload() {
        consent.isChecked = false
        val items = runCatching { candidates(requireNotNull(getSystemService(ConnectivityManager::class.java))) }
            .getOrDefault(emptyList())
        interfaces.adapter = ArrayAdapter<Any>(this, android.R.layout.simple_spinner_dropdown_item,
            listOf<Any>("Выберите шлюз…") + items)
        status.text = if (items.isEmpty()) "Адрес точки доступа не найден" else ""
    }

    private fun begin() {
        if (Build.VERSION.SDK_INT >= 37 && checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
            status.text = "Разрешите доступ к локальной сети и снова нажмите «Запустить»."
            requestPermissions(arrayOf(permission), 1)
            return
        }
        val lan = interfaces.selectedItem as? Lan
        if (lan == null || !consent.isChecked) {
            status.text = "Выберите шлюз и подтвердите доступ"
            return
        }
        interfaces.isEnabled = false
        refresh.isEnabled = false
        consent.isEnabled = false
        toggle.text = "Остановить"
        status.text = "Проверка KiLink и VPN…"
        lateinit var current: Session
        current = Session(applicationContext, lan, { port, password ->
            runOnUiThread {
                if (session === current) {
                    window.addFlags(FLAG_KEEP_SCREEN_ON)
                    status.text = "SOCKS5  ${lan.ip.hostAddress}:$port\nЛогин: kilink\nПароль: $password"
                }
            }
        }, {
            runOnUiThread {
                if (session === current) finishSession("Раздача отключена. Проверьте KiLink, VPN и точку доступа.")
            }
        })
        session = current
        current.start()
    }

    private fun finishSession(message: String) {
        val old = session
        session = null
        old?.close()
        window.clearFlags(FLAG_KEEP_SCREEN_ON)
        interfaces.isEnabled = true
        refresh.isEnabled = true
        consent.isEnabled = true
        consent.isChecked = false
        toggle.text = "Запустить"
        status.text = message
    }

    override fun onPause() {
        if (session != null) finishSession("Остановлено")
        super.onPause()
    }
}
