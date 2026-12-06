package com.cmf.voxbridge

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {

    private lateinit var statusTv: TextView
    private lateinit var tailscaleEt: EditText
    private lateinit var localAiEt: EditText
    private lateinit var macEt: EditText
    private lateinit var keyEt: EditText
    private lateinit var logTv: TextView
    private lateinit var toggleBtn: Button

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { startBridgeService() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val p = getSharedPreferences(VoxBleService.PREFS, Context.MODE_PRIVATE)

        val rootScroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0D1017"))
            isFillViewport = true
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dp(18)
            setPadding(pad, dp(28), pad, pad)
        }
        rootScroll.addView(col)

        // Header
        col.addView(TextView(this).apply {
            text = "CMF Watch Pro 2 • Vox Bridge"
            textSize = 21f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#FF5A1F"))
        })
        statusTv = TextView(this).apply {
            text = "Status: Stopped"
            textSize = 15f
            setTextColor(Color.parseColor("#34D399"))
            setPadding(0, dp(6), 0, dp(14))
        }
        col.addView(statusTv)

        // Primary Controls Card
        val ctrlCard = makeCard()
        toggleBtn = makeButton("Start Watch Bridge", "#FF5A1F") {
            saveInputs()
            if (BridgeBus.running.value) {
                val i = Intent(this, VoxBleService::class.java).setAction(VoxBleService.ACTION_STOP)
                startService(i)
            } else {
                ensurePermsAndStart()
            }
        }
        ctrlCard.addView(toggleBtn)

        val syncBtn = makeButton("1-Tap Sync Config from Tailscale PC", "#1E293B") {
            saveInputs()
            syncFromTailscalePc()
        }
        (syncBtn.layoutParams as LinearLayout.LayoutParams).topMargin = dp(10)
        ctrlCard.addView(syncBtn)

        val testBtn = makeButton("Send Test Message to Watch", "#1E293B") {
            saveInputs()
            val i = Intent(this, VoxBleService::class.java).setAction(VoxBleService.ACTION_TEST_MSG)
            startService(i)
        }
        (testBtn.layoutParams as LinearLayout.LayoutParams).topMargin = dp(10)
        ctrlCard.addView(testBtn)

        val otaAppBtn = makeButton("Update Watch vox.wp2app Over Phone BLE", "#0284C7") {
            saveInputs()
            val i = Intent(this, VoxBleService::class.java).setAction(VoxBleService.ACTION_UPDATE_WATCH_APP)
            startService(i)
        }
        (otaAppBtn.layoutParams as LinearLayout.LayoutParams).topMargin = dp(10)
        ctrlCard.addView(otaAppBtn)
        col.addView(ctrlCard)

        // Settings Card
        val cfgCard = makeCard()
        tailscaleEt = addField(cfgCard, "Home PC Tailscale URL", p.getString("tailscale_url", "") ?: "")
        localAiEt = addField(cfgCard, "Phone Offline LLM URL (Ollama / PocketPal)", p.getString("local_ai_url", "http://127.0.0.1:11434") ?: "")
        macEt = addField(cfgCard, "CMF Watch BLE MAC", p.getString("watch_mac", "") ?: "")
        keyEt = addField(cfgCard, "Channel Key K (32-hex, auto-fetched if blank)", p.getString("channel_key", "") ?: "")
        col.addView(cfgCard)

        // Live Log Card
        val logCard = makeCard()
        logCard.addView(TextView(this).apply {
            text = "Live Watch ↔ Phone ↔ Tailscale Log"
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#94A3B8"))
        })
        logTv = TextView(this).apply {
            text = "Ready. Tap '1-Tap Sync' or 'Start Watch Bridge'."
            textSize = 12.5f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#E2E8F0"))
            setPadding(0, dp(8), 0, 0)
        }
        logCard.addView(logTv)
        col.addView(logCard)

        setContentView(rootScroll)

        lifecycleScope.launch {
            BridgeBus.running.collect { on ->
                toggleBtn.text = if (on) "Stop Watch Bridge" else "Start Watch Bridge"
                toggleBtn.background = roundedBg(if (on) "#DC2626" else "#FF5A1F", 12)
            }
        }
        lifecycleScope.launch {
            BridgeBus.status.collect { s -> statusTv.text = "Status: $s" }
        }
        lifecycleScope.launch {
            BridgeBus.logs.collect { items ->
                if (items.isNotEmpty()) logTv.text = items.joinToString("\n")
            }
        }
    }

    override fun onPause() {
        saveInputs()
        super.onPause()
    }

    private fun saveInputs() {
        getSharedPreferences(VoxBleService.PREFS, Context.MODE_PRIVATE).edit()
            .putString("tailscale_url", tailscaleEt.text.toString().trim())
            .putString("local_ai_url", localAiEt.text.toString().trim())
            .putString("watch_mac", macEt.text.toString().trim())
            .putString("channel_key", keyEt.text.toString().trim())
            .apply()
    }

    private fun syncFromTailscalePc() {
        val base = tailscaleEt.text.toString().trim().trimEnd('/')
        if (base.isEmpty()) return
        BridgeBus.log("Syncing watch config from $base/v1/bootstrap ...")
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val c = OkHttpClient.Builder().connectTimeout(3, TimeUnit.SECONDS).build()
                    val r = Request.Builder().url("$base/v1/bootstrap").get().build()
                    c.newCall(r).execute().use { resp ->
                        if (!resp.isSuccessful) error("HTTP ${resp.code}")
                        JSONObject(resp.body?.string() ?: "{}")
                    }
                }
            }
            result.onSuccess { j ->
                val mac = j.optString("watch_mac", "")
                val key = j.optString("channel_key_hex", "")
                val prov = j.optString("provider", "")
                if (mac.isNotEmpty()) macEt.setText(mac)
                if (key.length == 32) keyEt.setText(key)
                saveInputs()
                BridgeBus.log("Synced from PC! Provider=$prov, MAC=$mac, Key=${if (key.length == 32) "loaded" else "auto-via-BLE"}")
            }.onFailure { e ->
                BridgeBus.log("Could not reach $base (${e.message}). Ensure Tailscale + PC Vox Server are running.")
            }
        }
    }

    private fun ensurePermsAndStart() {
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            needed += Manifest.permission.BLUETOOTH_CONNECT
            needed += Manifest.permission.BLUETOOTH_SCAN
        } else {
            needed += Manifest.permission.ACCESS_FINE_LOCATION
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            needed += Manifest.permission.POST_NOTIFICATIONS
        }
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            startBridgeService()
        } else {
            permLauncher.launch(missing.toTypedArray())
        }
    }

    private fun startBridgeService() {
        val intent = Intent(this, VoxBleService::class.java).setAction(VoxBleService.ACTION_START)
        ContextCompat.startForegroundService(this, intent)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun roundedBg(hex: String, radiusDp: Int, strokeHex: String? = null): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(hex))
            cornerRadius = dp(radiusDp).toFloat()
            if (strokeHex != null) setStroke(dp(1), Color.parseColor(strokeHex))
        }
    }

    private fun makeCard(): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg("#161B26", 16, "#262F42")
            val p = dp(16)
            setPadding(p, p, p, p)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        }
    }

    private fun makeButton(label: String, hex: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            isAllCaps = false
            setTextColor(Color.WHITE)
            textSize = 15f
            background = roundedBg(hex, 12)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(48)
            )
            setOnClickListener { onClick() }
        }
    }

    private fun addField(parent: LinearLayout, label: String, initial: String): EditText {
        parent.addView(TextView(this).apply {
            text = label
            textSize = 12.5f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, dp(6), 0, dp(4))
        })
        return EditText(this).apply {
            setText(initial)
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#475569"))
            textSize = 14f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            background = roundedBg("#0D1017", 8, "#334155")
            setPadding(dp(12), dp(10), dp(12), dp(10))
            parent.addView(this)
        }
    }
}
