package com.example.notifvoice

import android.app.Activity
import android.app.AlertDialog
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Bundle
import android.graphics.Color
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Base64
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import android.location.Location
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import com.google.android.gms.tasks.Tasks
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

const val DEFAULT_KEY = ""
const val DEFAULT_MODEL = "gemini-3.8-flash-lite-tts"
const val DEFAULT_VOICE = "Kore"
const val DEFAULT_EL_MODEL = "eleven_v3"
const val LOG_SEP = "\n--------\n"

// g = Gemini, e = ElevenLabs, p = ফোনের ভয়েস। ক্রম মানে আগেরটা না চললে পরেরটা।
fun normProvider(p: String?): String = when (p) {
    null -> "g_e_p"
    "eleven" -> "e_g_p"
    "gemini" -> "g_p"
    "phone" -> "p"
    else -> p
}

/** নোটিফিকেশনের লেখা অ্যাপের ইনপুট বক্সে দেখানোর সেতু (অ্যাপ খোলা থাকলে সঙ্গে সঙ্গে দেখায়)। */
object InputBus {
    @Volatile
    var listener: ((String) -> Unit)? = null
}

class MainActivity : Activity() {

    private lateinit var prefs: SharedPreferences
    private lateinit var appsSummary: TextView
    private lateinit var logCount: TextView
    private lateinit var logContainer: LinearLayout
    private lateinit var dashView: TextView
    private lateinit var areaStatus: TextView
    private lateinit var testMsgBox: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("cfg", Context.MODE_PRIVATE)

        val pad = (16 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        val scroll = ScrollView(this)
        scroll.addView(root)

        fun label(t: String) = TextView(this).apply {
            text = t
            textSize = 15f
            setPadding(0, pad, 0, 0)
        }

        val providerValues = listOf("g_e_p", "e_g_p", "g_p", "e_p", "g", "e", "p")
        val providerLabels = listOf(
            "Gemini → ElevenLabs → ফোনের ভয়েস",
            "ElevenLabs → Gemini → ফোনের ভয়েস",
            "Gemini → ফোনের ভয়েস",
            "ElevenLabs → ফোনের ভয়েস",
            "শুধু Gemini (ব্যর্থ হলে চুপ)",
            "শুধু ElevenLabs (ব্যর্থ হলে চুপ)",
            "শুধু ফোনের ভয়েস (অফলাইন)"
        )
        val providerBox = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                providerLabels
            )
            val cur = normProvider(prefs.getString("provider", null))
            setSelection(providerValues.indexOf(cur).coerceAtLeast(0))
        }

        val elKeyBox = EditText(this).apply {
            hint = "ElevenLabs API Key"
            setSingleLine()
            setText(prefs.getString("elKey", ""))
        }
        val elVoiceBox = EditText(this).apply {
            hint = "ElevenLabs Voice ID"
            setSingleLine()
            setText(prefs.getString("elVoice", ""))
        }
        val elModelBox = EditText(this).apply {
            setSingleLine()
            setText(prefs.getString("elModel", DEFAULT_EL_MODEL))
        }

        val keyBoxes = (1..Speaker.SLOTS).map { i ->
            EditText(this).apply {
                hint = "Gemini API Key $i"
                setSingleLine()
                val v = if (i == 1) prefs.getString("key1", prefs.getString("key", DEFAULT_KEY))
                else prefs.getString("key$i", "")
                setText(v)
            }
        }
        val modelBox = EditText(this).apply {
            setSingleLine()
            setText(prefs.getString("model", DEFAULT_MODEL))
        }
        val voices = listOf(
            "Kore", "Puck", "Charon", "Zephyr", "Fenrir", "Leda", "Orus", "Aoede",
            "Callirrhoe", "Autonoe", "Enceladus", "Iapetus", "Umbriel", "Algieba",
            "Despina", "Erinome", "Algenib", "Rasalgethi", "Laomedeia", "Achernar",
            "Alnilam", "Schedar", "Gacrux", "Pulcherrima", "Achird", "Zubenelgenubi",
            "Vindemiatrix", "Sadachbia", "Sadaltager", "Sulafat"
        )
        val voiceBox = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                voices
            )
            val cur = prefs.getString("voice", DEFAULT_VOICE)
            setSelection(voices.indexOf(cur).coerceAtLeast(0))
        }
        appsSummary = TextView(this).apply { textSize = 14f }

        val volumeLabel = label("")
        val volumeBar = SeekBar(this).apply {
            max = 100
            progress = prefs.getInt("voiceVolume", Speaker.DEFAULT_VOICE_VOLUME)
                .coerceIn(0, 100)
        }
        fun showVolume() {
            volumeLabel.text = "গলার আওয়াজ: ${volumeBar.progress}% " +
                "(ফোনের ভলিউম যাই থাকুক, সর্বোচ্চ আওয়াজের এই শতাংশই বাজবে। " +
                "ব্লুটুথ কানেক্ট থাকলে ইউটিউবের মতো মিডিয়া সাউন্ডে বাজবে, " +
                "ব্লুটুথ বন্ধ হলে আগের মতো রিংটোন সাউন্ডে ফিরে যাবে)"
        }
        showVolume()
        volumeBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                showVolume()
                prefs.edit().putInt("voiceVolume", value).apply()
            }
            override fun onStartTrackingTouch(bar: SeekBar?) {}
            override fun onStopTrackingTouch(bar: SeekBar?) {}
        })

        val accessBtn = Button(this).apply {
            text = "১. নোটিফিকেশন অ্যাক্সেস চালু করুন"
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            }
        }
        val pickBtn = Button(this).apply {
            text = "২. অ্যাপ বেছে নিন"
            setOnClickListener { pickApps() }
        }
        val saveBtn = Button(this).apply {
            text = "৩. সেটিংস সেভ করুন"
            setOnClickListener {
                val ed = prefs.edit()
                ed.putString("provider", providerValues[providerBox.selectedItemPosition])
                ed.putString("elKey", elKeyBox.text.toString().trim())
                ed.putString("elVoice", elVoiceBox.text.toString().trim())
                ed.putString("elModel", elModelBox.text.toString().trim())
                ed.remove("coolEL")
                keyBoxes.forEachIndexed { idx, box ->
                    ed.putString("key${idx + 1}", box.text.toString().trim())
                    ed.remove("cool${idx + 1}")
                }
                ed.putString("model", modelBox.text.toString().trim())
                ed.putString("voice", voiceBox.selectedItem.toString())
                ed.putInt("voiceVolume", volumeBar.progress)
                ed.putInt("lastSlot", 1)
                ed.apply()
                Toast.makeText(this@MainActivity, "সেভ হয়েছে", Toast.LENGTH_SHORT).show()
                renderDashboard()
            }
        }
        val testBtn = Button(this).apply {
            text = "৪. ভয়েস পরীক্ষা করুন"
            setOnClickListener {
                saveBtn.performClick()
                val msg = "আসসালামু আলাইকুম। এটি একটি পরীক্ষামূলক বার্তা।"
                val ctx = this@MainActivity
                if (Speaker.planOf(ctx) == listOf('p')) {
                    phoneSpeak(msg)
                    Toast.makeText(ctx, "ফোনের ভয়েসে চলছে", Toast.LENGTH_SHORT).show()
                } else {
                    Thread {
                        val f = Speaker.fetch(ctx, msg)
                        val pcm = f.pcm
                        val phone = Speaker.allowPhone(ctx)
                        val text = if (pcm != null) {
                            "পরীক্ষা সফল (${f.source}, ${f.ms / 100 / 10.0} সেকেন্ড)" +
                                (if (f.fail.isNotBlank()) "\nআগে ব্যর্থ: ${f.fail}" else "")
                        } else if (phone) {
                            "অনলাইন ভয়েস ব্যর্থ, ফোনের ভয়েসে পড়া হচ্ছে: ${f.error}"
                        } else {
                            "ব্যর্থ: ${f.error}"
                        }
                        runOnUiThread {
                            Toast.makeText(ctx, text, Toast.LENGTH_LONG).show()
                            if (pcm == null && phone) phoneSpeak(msg)
                        }
                        if (pcm != null) Speaker.play(ctx, pcm, f.rate)
                    }.start()
                }
            }
        }
        testMsgBox = EditText(this).apply {
            setText(
                prefs.getString(
                    "inbox",
                    "আসসালামু আলাইকুম। আপনার একটি নতুন বার্তা এসেছে, নোটিফিকেশন ঠিকঠাক কাজ করছে।"
                )
            )
        }
        val notifTestBtn = Button(this).apply {
            text = "৫. নোটিফিকেশন পাঠিয়ে পরীক্ষা করুন"
            setOnClickListener {
                saveBtn.performClick()
                sendTestNotification(testMsgBox.text.toString())
            }
        }
        logCount = TextView(this).apply { textSize = 13f }
        logContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val clearLogBtn = Button(this).apply {
            text = "লগ মুছুন"
            setOnClickListener {
                prefs.edit().remove("lastLog").apply()
                renderLog()
            }
        }
        dashView = TextView(this).apply { textSize = 13f }
        val dashRefreshBtn = Button(this).apply {
            text = "ড্যাশবোর্ড রিফ্রেশ করুন"
            setOnClickListener { renderDashboard() }
        }
        areaStatus = TextView(this).apply { textSize = 13f }
        val setAreaBtn = Button(this).apply {
            text = "এরিয়া সেট করুন (এই জায়গাটাকে কেন্দ্র ধরুন)"
            setOnClickListener { setAreaCenter() }
        }
        val areaToggleBtn = Button(this).apply {
            text = "এরিয়া চালু/বন্ধ করুন"
            setOnClickListener {
                val on = !prefs.getBoolean("areaOn", false)
                prefs.edit().putBoolean("areaOn", on).apply()
                if (on) {
                    AreaCheck.schedule(this@MainActivity)
                    AreaCheck.checkNow(this@MainActivity)
                } else {
                    AreaCheck.cancel(this@MainActivity)
                }
                renderArea()
            }
        }
        val areaCheckBtn = Button(this).apply {
            text = "এখনই এরিয়া চেক করুন"
            setOnClickListener {
                AreaCheck.checkNow(this@MainActivity)
                Toast.makeText(this@MainActivity, "চেক চলছে, একটু পর দেখুন", Toast.LENGTH_SHORT).show()
                areaStatus.postDelayed({ renderArea() }, 10000)
            }
        }

        root.addView(label("কোন ভয়েস ব্যবহার হবে (ক্রম: আগেরটা না চললে পরেরটা। \"শুধু\" বেছে নিলে ব্যর্থ হলে আর কিছু পড়া হবে না)"))
        root.addView(providerBox)
        root.addView(label("ElevenLabs API Key"))
        root.addView(elKeyBox)
        root.addView(label("ElevenLabs Voice ID (ElevenLabs-এর Voices পাতা থেকে কপি করুন)"))
        root.addView(elVoiceBox)
        root.addView(label("ElevenLabs মডেল (বাংলার জন্য eleven_v3)"))
        root.addView(elModelBox)
        root.addView(label("Gemini API Key ১-৯ (একটা একবার ব্যবহার হলে পরেরটায় যাবে, ৯-এর পর আবার ১-এ। দরকার নেই এমন ঘর ফাঁকা রাখুন)"))
        keyBoxes.forEach { root.addView(it) }
        root.addView(label("Gemini মডেল (যেমন gemini-3.8-flash-lite-tts)"))
        root.addView(modelBox)
        root.addView(label("Gemini ভয়েস"))
        root.addView(voiceBox)
        root.addView(volumeLabel)
        root.addView(volumeBar)
        root.addView(label("কোন অ্যাপের নোটিফিকেশন পড়া হবে"))
        root.addView(appsSummary)
        root.addView(accessBtn)
        root.addView(pickBtn)
        root.addView(saveBtn)
        root.addView(testBtn)
        root.addView(label("ইনপুট বক্স: নোটিফিকেশনের লেখা এখানে এসে বসে, সেখান থেকেই পড়া হয়। চাইলে নিজেও লিখে পরীক্ষা করতে পারেন"))
        root.addView(testMsgBox)
        root.addView(notifTestBtn)
        root.addView(label("শেষ নোটিফিকেশনের হিসাব (নতুনটা উপরে, অ্যাপে ফিরে এলে নতুন হয়)"))
        root.addView(logCount)
        root.addView(logContainer)
        root.addView(clearLogBtn)
        root.addView(label("ব্যবহারের ড্যাশবোর্ড (প্রতি Gemini API Key)"))
        root.addView(label("সীমা প্রতি Key: RPM ৩, TPM ১০,০০০, RPD ১০। টোকেন API থেকে পাওয়া গেলে সেটা, না পেলে লেখার দৈর্ঘ্য থেকে আনুমানিক।"))
        root.addView(dashView)
        root.addView(dashRefreshBtn)
        root.addView(label("এরিয়া: নির্দিষ্ট জায়গার বাইরে গেলে পড়া বন্ধ থাকবে"))
        root.addView(label("৩০ মিনিট পর পর লোকেশন চেক হবে, কেন্দ্র থেকে ৬০০ মিটারের বাইরে গেলে পড়া বন্ধ থাকবে, ফিরে এলে আবার চালু হবে। ইন্টারনেট লাগে না, GPS দিয়েই চলে, ম্যাপের দরকার নেই।"))
        root.addView(areaStatus)
        root.addView(setAreaBtn)
        root.addView(areaToggleBtn)
        root.addView(areaCheckBtn)

        setContentView(scroll)
        refreshSummary()
        if (prefs.getBoolean("areaOn", false)) AreaCheck.schedule(this)
    }

    override fun onPause() {
        InputBus.listener = null
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        prefs.getString("inbox", null)?.let { testMsgBox.setText(it) }
        InputBus.listener = { t -> runOnUiThread { testMsgBox.setText(t) } }
        renderLog()
        renderDashboard()
        renderArea()
    }

    private fun renderLog() {
        val items = prefs.getString("lastLog", "").orEmpty()
            .split(LOG_SEP)
            .map { it.trim() }
            .filter { it.isNotBlank() }
        logCount.text = if (items.isEmpty()) {
            "এখনো কোনো নোটিফিকেশন পড়া হয়নি"
        } else {
            "মোট ${items.size}টা নোটিফিকেশন"
        }
        logContainer.removeAllViews()
        if (items.isEmpty()) return
        val pad = (10 * resources.displayMetrics.density).toInt()
        for (entry in items) {
            val v = TextView(this).apply {
                text = entry
                textSize = 13f
                setPadding(pad, pad, pad, pad)
                setBackgroundColor(Color.parseColor("#F1F1F1"))
            }
            logContainer.addView(v)
            val spacer = TextView(this).apply {
                textSize = 4f
                text = ""
            }
            logContainer.addView(spacer)
        }
    }

    private fun renderDashboard() {
        val today = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())
        val dayDate = prefs.getString("dayDate", "")
        val now = System.currentTimeMillis()
        val minEntries = prefs.getString("usageMin", "").orEmpty()
            .split(";").mapNotNull {
                val p = it.split(":")
                if (p.size == 3) Triple(p[0].toIntOrNull() ?: return@mapNotNull null, p[1].toLongOrNull() ?: return@mapNotNull null, p[2].toIntOrNull() ?: 0) else null
            }.filter { now - it.second < 60_000 }
        val next = prefs.getInt("lastSlot", 1)
        val lines = ArrayList<String>()
        for (i in 1..Speaker.SLOTS) {
            val key = prefs.getString("key$i", "").orEmpty().trim()
            if (key.isEmpty()) {
                lines.add("Key $i: বসানো হয়নি")
                continue
            }
            val day = if (dayDate == today) prefs.getInt("dayCount$i", 0) else 0
            val minReq = minEntries.count { it.first == i }
            val minTok = minEntries.filter { it.first == i }.sumOf { it.third }
            val cool = prefs.getLong("cool$i", 0L) > now
            val mark = if (i == next) " ← পরেরবার এইটা" else ""
            lines.add("Key $i: আজ $day/10, গত ১ মিনিটে $minReq/৩ অনুরোধ, $minTok/১০,০০০ টোকেন, " + (if (cool) "বিশ্রামে" else "চালু") + mark)
        }
        dashView.text = lines.joinToString("\n")
    }

    private fun phoneSpeak(msg: String) {
        var engine: TextToSpeech? = null
        engine = TextToSpeech(this) { st ->
            if (st == TextToSpeech.SUCCESS) {
                engine?.setAudioAttributes(Speaker.outAttrs(this))
                engine?.language = Locale("bn", "BD")
                engine?.speak(msg, TextToSpeech.QUEUE_FLUSH, Speaker.ttsParams(this), "t")
            }
        }
    }

    private fun sendTestNotification(text: String) {
        if (text.isBlank()) {
            Toast.makeText(this, "আগে বার্তা লিখুন", Toast.LENGTH_SHORT).show()
            return
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
            Toast.makeText(this, "অনুমতি দিন, তারপর আবার চাপুন", Toast.LENGTH_LONG).show()
            return
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channelId = "nv_test"
        nm.createNotificationChannel(
            NotificationChannel(channelId, "পরীক্ষার নোটিফিকেশন", NotificationManager.IMPORTANCE_LOW)
        )
        val n = Notification.Builder(this, channelId)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Notif Voice পরীক্ষা")
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .build()
        nm.notify((System.currentTimeMillis() % 100000).toInt(), n)
        Toast.makeText(this, "নোটিফিকেশন পাঠানো হয়েছে", Toast.LENGTH_SHORT).show()
    }

    private fun refreshSummary() {
        val pm = packageManager
        val set = prefs.getStringSet("apps", emptySet()) ?: emptySet()
        appsSummary.text = if (set.isEmpty()) {
            "কোনো অ্যাপ বাছা হয়নি"
        } else {
            set.joinToString(", ") { pkg ->
                try {
                    pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
                } catch (e: Exception) {
                    pkg
                }
            }
        }
    }

    private fun pickApps() {
        val pm = packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(intent, 0)
            .map { it.activityInfo.packageName to it.loadLabel(pm).toString() }
            .distinctBy { it.first }
            .sortedBy { it.second.lowercase() }

        val selected = (prefs.getStringSet("apps", emptySet()) ?: emptySet()).toMutableSet()
        val checked = BooleanArray(apps.size) { selected.contains(apps[it].first) }

        AlertDialog.Builder(this)
            .setTitle("অ্যাপ বেছে নিন")
            .setMultiChoiceItems(
                apps.map { it.second }.toTypedArray(), checked
            ) { _, i, isChecked ->
                if (isChecked) selected.add(apps[i].first) else selected.remove(apps[i].first)
            }
            .setPositiveButton("ঠিক আছে") { _, _ ->
                prefs.edit().putStringSet("apps", selected).apply()
                refreshSummary()
            }
            .setNegativeButton("বাতিল", null)
            .show()
    }

    private fun renderArea() {
        val on = prefs.getBoolean("areaOn", false)
        val lat = prefs.getString("areaLat", null)?.toDoubleOrNull()
        val radius = prefs.getInt("areaRadius", AreaCheck.RADIUS_M)
        val lastCheck = prefs.getLong("areaLastCheck", 0L)
        val lastDist = prefs.getInt("areaLastDist", -1)
        val timeStr = if (lastCheck > 0) SimpleDateFormat("dd/MM HH:mm", Locale.US).format(Date(lastCheck)) else "এখনো চেক হয়নি"
        areaStatus.text = when {
            !on -> "এরিয়া বন্ধ আছে। চালু করলে ৩০ মিনিট পর পর চেক হবে, $radius মিটারের বাইরে গেলে পড়া বন্ধ থাকবে।"
            lat == null -> "এরিয়া চালু আছে, কিন্তু কেন্দ্র সেট করা হয়নি। উপরের বোতাম চেপে এই জায়গাটাকে কেন্দ্র করুন।"
            else -> {
                val inside = prefs.getBoolean("areaInside", true)
                "এরিয়া চালু আছে ($radius মিটার)। এখন: " + (if (inside) "ভেতরে আছো" else "বাইরে আছো") +
                    "\nশেষ চেক: $timeStr" + (if (lastDist >= 0) ", কেন্দ্র থেকে দূরত্ব: $lastDist মিটার" else "")
            }
        }
    }

    /** এই জায়গাটাকেই এরিয়ার কেন্দ্র ধরা: GPS থেকে নতুন লোকেশন নিয়ে সেভ করা। */
    private fun setAreaCenter() {
        if (checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(
                arrayOf(
                    android.Manifest.permission.ACCESS_FINE_LOCATION,
                    android.Manifest.permission.ACCESS_COARSE_LOCATION
                ), 2
            )
            Toast.makeText(this, "লোকেশন অনুমতি দিন, তারপর আবার চাপুন", Toast.LENGTH_LONG).show()
            return
        }
        Toast.makeText(this, "লোকেশন নেওয়া হচ্ছে...", Toast.LENGTH_SHORT).show()
        Thread {
            val client = LocationServices.getFusedLocationProviderClient(this)
            val loc: Location? = try {
                Tasks.await(
                    client.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, CancellationTokenSource().token),
                    25, TimeUnit.SECONDS
                )
            } catch (e: Exception) {
                null
            } ?: try {
                Tasks.await(client.lastLocation, 10, TimeUnit.SECONDS)
            } catch (e: Exception) {
                null
            }
            runOnUiThread {
                if (loc == null) {
                    Toast.makeText(this, "লোকেশন পাওয়া যায়নি, GPS চালু করে আবার চাপুন", Toast.LENGTH_LONG).show()
                    return@runOnUiThread
                }
                prefs.edit()
                    .putString("areaLat", loc.latitude.toString())
                    .putString("areaLng", loc.longitude.toString())
                    .putInt("areaRadius", AreaCheck.RADIUS_M)
                    .putBoolean("areaOn", true)
                    .putBoolean("areaInside", true)
                    .putLong("areaLastCheck", System.currentTimeMillis())
                    .putInt("areaLastDist", 0)
                    .apply()
                AreaCheck.schedule(this)
                AreaCheck.checkNow(this)
                if (Build.VERSION.SDK_INT >= 29 &&
                    checkSelfPermission(android.Manifest.permission.ACCESS_BACKGROUND_LOCATION) != PackageManager.PERMISSION_GRANTED
                ) {
                    requestPermissions(arrayOf(android.Manifest.permission.ACCESS_BACKGROUND_LOCATION), 3)
                }
                Toast.makeText(this, "এরিয়া সেট হয়েছে, ৬০০ মিটার", Toast.LENGTH_SHORT).show()
                renderArea()
            }
        }.start()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 2 && grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            setAreaCenter()
        } else if (requestCode == 3) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                Toast.makeText(this, "ব্যাকগ্রাউন্ড লোকেশন চালু হয়েছে", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "ব্যাকগ্রাউন্ড লোকেশন না দিলে ৩০ মিনিটের চেক চলবে না, সেটিংস থেকে লোকেশন সবসময় দিন", Toast.LENGTH_LONG).show()
            }
        }
    }
}

object Speaker {

    private const val SAMPLE_RATE = 24000
    private const val BUDGET_MS = 15000L
    const val SLOTS = 9

    /** fetch-এর ফল। error == null মানে সফল (pcm আছে)। */
    class Fetched(
        val pcm: ByteArray?,
        val rate: Int,
        val source: String,
        val ms: Long,
        val fail: String,
        val error: String?
    )

    private class Got(val pcm: ByteArray?, val rate: Int, val source: String, val error: String?)

    private class Result(val pcm: ByteArray?, val error: String?, val code: Int, val restMs: Long, val tokens: Int = 0)

    /** সেটিং থেকে ভয়েসের ক্রম, যেমন [g, e, p]। */
    fun planOf(ctx: Context): List<Char> {
        val prefs = ctx.getSharedPreferences("cfg", Context.MODE_PRIVATE)
        val norm = normProvider(prefs.getString("provider", null))
        return norm.split("_").filter { it.isNotEmpty() }.map { it[0] }
    }

    /** ফোনের ভয়েস ব্যাকআপ হিসেবে আছে কি না। */
    fun allowPhone(ctx: Context): Boolean = 'p' in planOf(ctx)

    /**
     * ব্লুটুথ অডিও ডিভাইস কানেক্ট থাকলে ইউটিউবের মতো মিডিয়া সাউন্ডে বাজে,
     * না থাকলে আগের মতোই রিংটোন স্ট্রিমে। প্রতিবার বাজানোর সময় যাচাই হয়,
     * তাই ব্লুটুথ বন্ধ হলেই নিজে থেকে আগের আচরণে ফিরে যায়।
     */
    fun outAttrs(ctx: Context): AudioAttributes {
        return if (btConnected(ctx)) {
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        } else {
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
        }
    }

    /**
     * বাজানো বন্ধ থাকলে true: তখন কিছুই পড়া হবে না, API-ও ডাকা হবে না।
     * ব্লুটুথ মোডে মিডিয়া ভলিউম শূন্য হলে বন্ধ (রিংটোন সাইলেন্ট থাকলেও চলবে)।
     * ব্লুটুথ ছাড়া আগের নিয়ম: রিংটোন সাইলেন্ট/ভাইব্রেট বা ভলিউম শূন্য হলে বন্ধ।
     */
    fun isMuted(ctx: Context): Boolean {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (btConnected(ctx)) {
            return am.getStreamVolume(AudioManager.STREAM_MUSIC) == 0
        }
        if (am.ringerMode != AudioManager.RINGER_MODE_NORMAL) return true
        return am.getStreamVolume(AudioManager.STREAM_RING) == 0
    }

    /** গলার আওয়াজের ডিফল্ট শতাংশ (সর্বোচ্চ আওয়াজের শতাংশ)। */
    const val DEFAULT_VOICE_VOLUME = 40

    /**
     * সেটিংসের শতাংশকে এমন gain-এ বদলায় যাতে আওয়াজটা সর্বোচ্চ আওয়াজের
     * ওই শতাংশই থাকে, ফোনের ভলিউম যত বেশিই থাকুক না কেন।
     * ব্লুটুথ মোডে হিসাবটা মিডিয়া ভলিউমের সাথে, নইলে রিং ভলিউমের সাথে।
     * ফোনের ভলিউম সেট করা শতাংশের চেয়ে কম থাকলে gain ১-এ আটকে থাকে,
     * তখন আওয়াজ ফোনের ভলিউমের চেয়ে বেশি হতে পারে না।
     */
    fun voiceGain(ctx: Context): Float {
        val prefs = ctx.getSharedPreferences("cfg", Context.MODE_PRIVATE)
        val pct = prefs.getInt("voiceVolume", DEFAULT_VOICE_VOLUME).coerceIn(0, 100)
        val desired = pct / 100f
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val stream = if (btConnected(ctx)) AudioManager.STREAM_MUSIC
            else AudioManager.STREAM_RING
        val cur = am.getStreamVolume(stream)
        val max = am.getStreamMaxVolume(stream)
        if (cur <= 0 || max <= 0) return 0f
        val streamFraction = cur.toFloat() / max.toFloat()
        return minOf(1f, desired / streamFraction)
    }

    /** ফোনের TTS-এর জন্য একই gain, Bundle আকারে। */
    fun ttsParams(ctx: Context): Bundle {
        return Bundle().apply {
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, voiceGain(ctx))
        }
    }

    /** ব্যবহারের হিসাব রাখা: দিনের হিসাব আর গত ১ মিনিটের হিসাব। */
    @Synchronized
    fun recordUsage(ctx: Context, slot: Int, tokens: Int) {
        val prefs = ctx.getSharedPreferences("cfg", Context.MODE_PRIVATE)
        val today = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())
        val ed = prefs.edit()
        val dateChanged = prefs.getString("dayDate", "") != today
        if (dateChanged) {
            ed.putString("dayDate", today)
            for (i in 1..SLOTS) ed.putInt("dayCount$i", 0)
        }
        ed.putInt("dayCount$slot", if (dateChanged) 1 else prefs.getInt("dayCount$slot", 0) + 1)
        val now = System.currentTimeMillis()
        val kept = prefs.getString("usageMin", "").orEmpty()
            .split(";").filter { it.isNotBlank() }
            .filter {
                val ts = it.split(":").getOrNull(1)?.toLongOrNull() ?: 0L
                now - ts < 60_000
            }.takeLast(200)
        ed.putString("usageMin", (kept + "$slot:$now:$tokens").joinToString(";"))
        ed.apply()
    }

    /**
     * ব্লুটুথ অডিও আউটপুট ডিভাইস কানেক্ট আছে কি না। শুধু ব্লুটুথ অন থাকলেই
     * হবে না, কানে শোনার ডিভাইসটা সত্যিই কানেক্ট থাকতে হবে। ডিভাইসের নাম
     * পড়া হয় না, তাই আলাদা ব্লুটুথ অনুমতি লাগে না।
     */
    fun btConnected(ctx: Context): Boolean = btDevice(ctx) != null

    /**
     * মিডিয়া বাজাতে পারে এমন ব্লুটুথ আউটপুট থাকলে সেটা, নইলে null।
     * SCO (কল অডিও) এখানে ধরা হয় না: SCO সংযোগ চালু না থাকলে ওই পথে
     * মিডিয়া পাঠালে কোনো শব্দ হয় না, আর হেডসেট কানেক্ট থাকলে A2DP-র
     * পাশাপাশি SCO ডিভাইসটাও তালিকায় থাকে। অগ্রাধিকার A2DP, তারপর
     * BLE হেডসেট/স্পিকার, শেষে হিয়ারিং এইড।
     */
    private fun btDevice(ctx: Context): AudioDeviceInfo? {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val outs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val order = ArrayList<Int>()
        order.add(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)
        if (Build.VERSION.SDK_INT >= 31) {
            order.add(AudioDeviceInfo.TYPE_BLE_HEADSET)
            order.add(AudioDeviceInfo.TYPE_BLE_SPEAKER)
        }
        if (Build.VERSION.SDK_INT >= 28) order.add(AudioDeviceInfo.TYPE_HEARING_AID)
        for (type in order) {
            val dev = outs.firstOrNull { it.type == type }
            if (dev != null) return dev
        }
        return null
    }

    /** লগের জন্য এক লাইন: মোড, স্লাইডার, স্ট্রিম ভলিউম আর gain। */
    fun diag(ctx: Context): String {
        val prefs = ctx.getSharedPreferences("cfg", Context.MODE_PRIVATE)
        val pct = prefs.getInt("voiceVolume", DEFAULT_VOICE_VOLUME).coerceIn(0, 100)
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val bt = btConnected(ctx)
        val stream = if (bt) AudioManager.STREAM_MUSIC else AudioManager.STREAM_RING
        val cur = am.getStreamVolume(stream)
        val max = am.getStreamMaxVolume(stream)
        val gain = String.format(Locale.US, "%.2f", voiceGain(ctx))
        return "মোড: ${if (bt) "ব্লুটুথ মিডিয়া" else "রিংটোন"}, " +
            "গলার আওয়াজ $pct%, ভলিউম $cur/$max, gain $gain"
    }

    /**
     * শুধু অডিও আনে, বাজায় না। ব্যাকগ্রাউন্ড থ্রেডে চালাতে হবে।
     * একাধিক নোটিফিকেশনের অডিও একসাথে আনা যায়, বাজানো আলাদা ধাপে (play)।
     */
    fun fetch(ctx: Context, text: String): Fetched {
        val t0 = System.currentTimeMillis()
        val errs = ArrayList<String>()
        for (step in planOf(ctx)) {
            when (step) {
                'g' -> {
                    val g = fetchGemini(ctx, text)
                    val pcm = g.pcm
                    if (pcm != null) {
                        return Fetched(
                            pcm, g.rate, g.source,
                            System.currentTimeMillis() - t0, errs.joinToString(" | "), null
                        )
                    }
                    errs.add("Gemini: ${g.error}")
                }
                'e' -> {
                    val g = fetchEleven(ctx, text)
                    val pcm = g.pcm
                    if (pcm != null) {
                        return Fetched(
                            pcm, g.rate, g.source,
                            System.currentTimeMillis() - t0, errs.joinToString(" | "), null
                        )
                    }
                    errs.add("ElevenLabs: ${g.error}")
                }
                'p' -> {
                    val all = errs.joinToString(" | ")
                    return Fetched(
                        null, 0, "", System.currentTimeMillis() - t0, all,
                        if (errs.isEmpty()) "ফোনের ভয়েস" else all
                    )
                }
            }
        }
        val all = errs.joinToString(" | ")
        return Fetched(
            null, 0, "", System.currentTimeMillis() - t0, all,
            all.ifEmpty { "কোনো ভয়েস বাছা নেই" }
        )
    }

    private fun restFor(code: Int, resp: String): Long = when (code) {
        429 -> {
            if (resp.contains("PerDay", ignoreCase = true)) {
                30 * 60 * 1000L
            } else {
                // মিনিটের সীমা: Google যত সেকেন্ড বলে ততই বিশ্রাম, না বললে ১ মিনিট
                val m = Regex("\"retryDelay\"\\s*:\\s*\"(\\d+)").find(resp)
                val s = m?.groupValues?.get(1)?.toLongOrNull() ?: 60L
                (minOf(s, 600L) + 1L) * 1000L
            }
        }
        401, 403 -> 30 * 60 * 1000L
        else -> 0L
    }

    private fun fetchEleven(ctx: Context, text: String): Got {
        val prefs = ctx.getSharedPreferences("cfg", Context.MODE_PRIVATE)
        val key = prefs.getString("elKey", "").orEmpty().trim()
        val voice = prefs.getString("elVoice", "").orEmpty().trim()
        val model = prefs.getString("elModel", DEFAULT_EL_MODEL).orEmpty().trim()
            .ifEmpty { DEFAULT_EL_MODEL }
        if (key.isEmpty()) return Got(null, 0, "", "ElevenLabs key দেওয়া হয়নি")
        if (voice.isEmpty()) return Got(null, 0, "", "Voice ID দেওয়া হয়নি")
        if (prefs.getLong("coolEL", 0L) > System.currentTimeMillis()) {
            return Got(null, 0, "", "কিছুক্ষণের জন্য বন্ধ")
        }

        var conn: HttpURLConnection? = null
        return try {
            val body = JSONObject().apply {
                put("text", text)
                put("model_id", model)
                put("language_code", "bn")
            }
            val url = URL("https://api.elevenlabs.io/v1/text-to-speech/$voice?output_format=pcm_24000")
            val c = url.openConnection() as HttpURLConnection
            conn = c
            c.requestMethod = "POST"
            c.connectTimeout = 5000
            c.readTimeout = 12000
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.setRequestProperty("xi-api-key", key)
            c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }

            val code = c.responseCode
            if (code !in 200..299) {
                val resp = c.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                val msg = try {
                    JSONObject(resp).getJSONObject("detail").getString("message")
                } catch (e: Exception) {
                    resp.take(100)
                }
                if (code == 401 || code == 402 || code == 429) {
                    // ৪২৯ মানে একসাথে অনেক অনুরোধ, অল্প বিশ্রামই যথেষ্ট
                    val rest = if (code == 429) 20 * 1000L else 5 * 60 * 1000L
                    prefs.edit().putLong("coolEL", System.currentTimeMillis() + rest).apply()
                }
                return Got(null, 0, "", "ত্রুটি $code: ${msg.take(80)}")
            }
            val pcm = c.inputStream.readBytes()
            Got(pcm, SAMPLE_RATE, "ElevenLabs", null)
        } catch (e: IOException) {
            Got(null, 0, "", "ইন্টারনেট ত্রুটি: ${e.message}")
        } catch (e: Exception) {
            Got(null, 0, "", "ত্রুটি: ${e.message}")
        } finally {
            conn?.disconnect()
        }
    }

    private fun fetchGemini(ctx: Context, text: String): Got {
        val t0 = System.currentTimeMillis()
        val prefs = ctx.getSharedPreferences("cfg", Context.MODE_PRIVATE)
        val model = prefs.getString("model", DEFAULT_MODEL).orEmpty().trim().ifEmpty { DEFAULT_MODEL }
        val voice = prefs.getString("voice", DEFAULT_VOICE).orEmpty().ifEmpty { DEFAULT_VOICE }

        val all = (1..SLOTS).mapNotNull { i ->
            val k = prefs.getString(
                "key$i",
                if (i == 1) prefs.getString("key", DEFAULT_KEY) else ""
            ).orEmpty().trim()
            if (k.isEmpty()) null else i to k
        }
        if (all.isEmpty()) return Got(null, 0, "", "API key দেওয়া হয়নি")

        val slots = all.filter { prefs.getLong("cool${it.first}", 0L) <= t0 }
        if (slots.isEmpty()) return Got(null, 0, "", "সব key কিছুক্ষণের জন্য বন্ধ (কোটা শেষ)")

        val start = prefs.getInt("lastSlot", 1)
        val ordered = slots.sortedBy { (it.first - start + SLOTS) % SLOTS }

        val errors = ArrayList<String>()
        outer@ for ((slot, key) in ordered) {
            var attempt = 0
            while (attempt < 2) {
                attempt++
                val remaining = BUDGET_MS - (System.currentTimeMillis() - t0)
                if (remaining < 3000) {
                    errors.add("সময় শেষ")
                    break@outer
                }
                val r: Result = try {
                    request(key, model, voice, text, minOf(remaining, 20000L).toInt())
                } catch (e: IOException) {
                    recordUsage(ctx, slot, (text.length + 3) / 4)
                    return Got(null, 0, "", "ইন্টারনেট ত্রুটি: ${e.message}")
                } catch (e: Exception) {
                    Result(null, "ত্রুটি: ${e.message}", 0, 0L)
                }
                recordUsage(ctx, slot, if (r.tokens > 0) r.tokens else (text.length + 3) / 4)
                val raw = r.pcm
                if (raw != null) {
                    val (data, rate) = decodeAudio(raw)
                    // একবার ব্যবহারের পর পরের Key-তে যাওয়া, ৯-এর পর আবার ১-এ
                    prefs.edit().putInt("lastSlot", slot % SLOTS + 1).apply()
                    return Got(data, rate, "Gemini key $slot", null)
                }
                errors.add("key $slot: ${r.error}")
                if (r.restMs > 0) {
                    prefs.edit().putLong("cool$slot", System.currentTimeMillis() + r.restMs).apply()
                    continue@outer
                }
                // সার্ভারের সাময়িক ত্রুটি বা অডিও না আসা: একই key-তে আরেকবার চেষ্টা
                val retryable = r.code == 0 || r.code == 500 || r.code == 503
                if (!retryable) continue@outer
            }
        }
        return Got(null, 0, "", errors.joinToString(" | "))
    }

    private fun request(key: String, model: String, voice: String, text: String, readMs: Int): Result {
        val body = JSONObject().apply {
            put("contents", JSONArray().put(JSONObject().apply {
                put("parts", JSONArray().put(JSONObject().put("text", text)))
            }))
            put("generationConfig", JSONObject().apply {
                put("responseModalities", JSONArray().put("AUDIO"))
                put("speechConfig", JSONObject().apply {
                    put("voiceConfig", JSONObject().apply {
                        put("prebuiltVoiceConfig", JSONObject().put("voiceName", voice))
                    })
                })
            })
        }

        val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent")
        val conn = url.openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 5000
            conn.readTimeout = readMs
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("x-goog-api-key", key)
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val resp = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                val msg = try {
                    JSONObject(resp).getJSONObject("error").getString("message")
                } catch (e: Exception) {
                    resp.take(100)
                }
                return Result(null, "ত্রুটি $code: ${msg.take(80)}", code, restFor(code, resp))
            }

            val root = JSONObject(resp)
            val cand = root.optJSONArray("candidates")?.optJSONObject(0)
            val parts = cand?.optJSONObject("content")?.optJSONArray("parts")
            var b64: String? = null
            if (parts != null) {
                for (i in 0 until parts.length()) {
                    val d = parts.optJSONObject(i)?.optJSONObject("inlineData")?.optString("data")
                    if (!d.isNullOrEmpty()) {
                        b64 = d
                        break
                    }
                }
            }
            if (b64 == null) {
                val reason = cand?.optString("finishReason").orEmpty()
                val block = root.optJSONObject("promptFeedback")?.optString("blockReason").orEmpty()
                return Result(null, "অডিও আসেনি ($reason $block)".trim(), 0, 0L)
            }
            val tokens = root.optJSONObject("usageMetadata")?.optInt("totalTokenCount", 0) ?: 0
            return Result(Base64.decode(b64, Base64.DEFAULT), null, code, 0L, tokens)
        } finally {
            conn.disconnect()
        }
    }

    /** WAV হেডার থাকলে সরিয়ে শুধু অডিও অংশ আর স্যাম্পল রেট দেয়। */
    private fun decodeAudio(raw: ByteArray): Pair<ByteArray, Int> {
        var rate = SAMPLE_RATE
        var data = raw
        if (raw.size > 44 &&
            String(raw, 0, 4, Charsets.US_ASCII) == "RIFF" &&
            String(raw, 8, 4, Charsets.US_ASCII) == "WAVE"
        ) {
            var pos = 12
            while (pos + 8 <= raw.size) {
                val id = String(raw, pos, 4, Charsets.US_ASCII)
                val size = (raw[pos + 4].toInt() and 0xFF) or
                    ((raw[pos + 5].toInt() and 0xFF) shl 8) or
                    ((raw[pos + 6].toInt() and 0xFF) shl 16) or
                    ((raw[pos + 7].toInt() and 0xFF) shl 24)
                if (id == "fmt " && pos + 16 <= raw.size) {
                    rate = (raw[pos + 12].toInt() and 0xFF) or
                        ((raw[pos + 13].toInt() and 0xFF) shl 8) or
                        ((raw[pos + 14].toInt() and 0xFF) shl 16) or
                        ((raw[pos + 15].toInt() and 0xFF) shl 24)
                } else if (id == "data") {
                    val start = pos + 8
                    val end = if (size < 0 || start + size > raw.size) raw.size else start + size
                    data = raw.copyOfRange(start, end)
                    break
                }
                pos += 8 + size + (size and 1)
            }
        }
        if (rate < 8000 || rate > 48000) rate = SAMPLE_RATE
        return Pair(data, rate)
    }

    /** কাঁচা ১৬-বিট মোনো অডিও বাজায় (শেষ না হওয়া পর্যন্ত অপেক্ষা করে)। শেষে ০.১ সেকেন্ড নীরবতা যোগ করে। */
    fun play(ctx: Context, data: ByteArray, rate: Int) {
        if (isMuted(ctx)) return
        val padded = data.copyOf((data.size / 2) * 2 + (rate / 10) * 2)
        val minBuf = AudioTrack.getMinBufferSize(
            rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val track = AudioTrack.Builder()
            .setAudioAttributes(outAttrs(ctx))
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(rate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(minBuf, 4096))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        // কোনো ডিভাইস জোর করে বসানো হয় না: ব্লুটুথ মোডে Android নিজেই
        // ইউটিউবের মতো মিডিয়া রুট বেছে নেয়। SCO ডিভাইস জোর করে বসালে
        // SCO সংযোগ ছাড়া পুরো শব্দটাই নীরব হয়ে যায়।
        track.setVolume(voiceGain(ctx))
        try {
            track.play()
            track.write(padded, 0, padded.size)
            val totalFrames = padded.size / 2
            val deadline = System.currentTimeMillis() + (totalFrames * 1000L / rate) + 3000
            while (track.playbackHeadPosition < totalFrames && System.currentTimeMillis() < deadline) {
                Thread.sleep(100)
            }
            track.stop()
        } finally {
            track.release()
        }
    }
}

/**
 * এরিয়া চেক: ৩০ মিনিট পর পর GPS লোকেশন নিয়ে কেন্দ্র থেকে দূরত্ব মাপে।
 * ইন্টারনেট লাগে না, ম্যাপও লাগে না, শুধু GPS আর দূরত্বের হিসাব।
 * লোকেশন না পাওয়া গেলে আগের অবস্থাই থাকে (পড়া চালু থাকে), যাতে ভুলে সব বন্ধ না হয়।
 */
object AreaCheck {
    const val RADIUS_M = 600
    const val INTERVAL_MIN = 30L

    fun schedule(ctx: Context) {
        val req = PeriodicWorkRequestBuilder<AreaCheckWorker>(INTERVAL_MIN, TimeUnit.MINUTES).build()
        WorkManager.getInstance(ctx).enqueueUniquePeriodicWork(
            "area-check", ExistingPeriodicWorkPolicy.UPDATE, req
        )
    }

    fun checkNow(ctx: Context) {
        WorkManager.getInstance(ctx).enqueue(OneTimeWorkRequestBuilder<AreaCheckWorker>().build())
    }

    fun cancel(ctx: Context) {
        WorkManager.getInstance(ctx).cancelUniqueWork("area-check")
    }

    /** এরিয়া চালু আছে, কেন্দ্র সেট আছে, আর শেষ চেক অনুযায়ী বাইরে আছি কি না। */
    fun isOutside(ctx: Context): Boolean {
        val prefs = ctx.getSharedPreferences("cfg", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("areaOn", false)) return false
        if (prefs.getString("areaLat", null)?.toDoubleOrNull() == null) return false
        if (prefs.getString("areaLng", null)?.toDoubleOrNull() == null) return false
        return !prefs.getBoolean("areaInside", true)
    }
}

class AreaCheckWorker(appCtx: Context, params: WorkerParameters) : Worker(appCtx, params) {
    override fun doWork(): Result {
        val prefs = applicationContext.getSharedPreferences("cfg", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("areaOn", false)) return Result.success()
        val lat = prefs.getString("areaLat", null)?.toDoubleOrNull() ?: return Result.success()
        val lng = prefs.getString("areaLng", null)?.toDoubleOrNull() ?: return Result.success()
        val radius = prefs.getInt("areaRadius", AreaCheck.RADIUS_M)
        val client = LocationServices.getFusedLocationProviderClient(applicationContext)
        // আগে নতুন লোকেশন চাওয়া (পুরনো লোকেশন ধরে ভুল সিদ্ধান্ত যাতে না হয়)
        val fresh: Location? = try {
            Tasks.await(
                client.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, CancellationTokenSource().token),
                25, TimeUnit.SECONDS
            )
        } catch (e: Exception) {
            null
        }
        // নতুন লোকেশন না পেলে ৪০ মিনিটের ভেতরের শেষ লোকেশন চলবে, তার চেয়ে পুরনো হলে নয়
        val use: Location? = fresh ?: try {
            val last = Tasks.await(client.lastLocation, 10, TimeUnit.SECONDS)
            if (last != null && System.currentTimeMillis() - last.time < 40 * 60 * 1000L) last else null
        } catch (e: Exception) {
            null
        }
        if (use == null) return Result.success()
        val res = FloatArray(1)
        Location.distanceBetween(lat, lng, use.latitude, use.longitude, res)
        prefs.edit()
            .putBoolean("areaInside", res[0] <= radius)
            .putLong("areaLastCheck", System.currentTimeMillis())
            .putInt("areaLastDist", res[0].toInt())
            .apply()
        return Result.success()
    }
}

class NotifVoiceService : NotificationListenerService() {

    // অডিও আনা একসাথে (২টা পর্যন্ত), বাজানো এক এক করে নোটিফিকেশনের ক্রমে
    private val fetchPool = Executors.newFixedThreadPool(2)
    private val playPool = Executors.newSingleThreadExecutor()

    @Volatile
    private var tts: TextToSpeech? = null

    @Volatile
    private var ttsDone: CountDownLatch? = null

    private val dedupeLock = Any()
    private var lastText = ""
    private var lastTime = 0L

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        val prefs = getSharedPreferences("cfg", Context.MODE_PRIVATE)
        val apps = prefs.getStringSet("apps", emptySet()) ?: emptySet()
        // নিজের অ্যাপের পরীক্ষার নোটিফিকেশনও ধরবে
        if (sbn.packageName !in apps && sbn.packageName != packageName) return

        val n = sbn.notification
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return

        val extras = n.extras
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val body = extractBody(extras).take(120)
        val message = body.ifBlank { title }
        if (message.isBlank()) return

        // "on a voice call" লেখা থাকলে একদম বাদ, কখনো পড়া হবে না (API-ও ডাকা হবে না)
        if (message.contains("on a voice call", ignoreCase = true)) {
            val t = SimpleDateFormat("dd/MM HH:mm", Locale.US).format(Date())
            saveLog("$t  অ্যাপ: ${sbn.packageName}\nবার্তা: ${message.take(100)}\nফলাফল: 'on a voice call' থাকায় ব্লক করা হয়েছে, পড়া হয়নি")
            return
        }

        // বাজানো বন্ধ থাকলে কিছুই পড়া হবে না (API-ও ডাকা হবে না):
        // ব্লুটুথে মিডিয়া ভলিউম শূন্য, নইলে রিংটোন সাইলেন্ট/ভলিউম শূন্য
        if (Speaker.isMuted(this)) {
            val t = SimpleDateFormat("dd/MM HH:mm", Locale.US).format(Date())
            val why = if (Speaker.btConnected(this)) "মিডিয়া ভলিউম শূন্য"
                else "রিংটোন সাইলেন্ট/ভলিউম শূন্য"
            saveLog("$t  অ্যাপ: ${sbn.packageName}\nবার্তা: ${message.take(100)}\nফলাফল: $why, তাই পড়া হয়নি")
            return
        }

        // এরিয়ার বাইরে থাকলে পড়া হবে না (API-ও ডাকা হবে না), লেখাটা শুধু ইনপুট বক্সে থাকবে
        if (AreaCheck.isOutside(this)) {
            prefs.edit().putString("inbox", message).apply()
            InputBus.listener?.invoke(message)
            val t = SimpleDateFormat("dd/MM HH:mm", Locale.US).format(Date())
            saveLog("$t  অ্যাপ: ${sbn.packageName}\nবার্তা: ${message.take(100)}\nফলাফল: এরিয়ার বাইরে থাকায় পড়া হয়নি")
            return
        }

        // একই লেখা ১০ সেকেন্ডের মধ্যে আবার এলে বাদ
        val nowT = System.currentTimeMillis()
        synchronized(dedupeLock) {
            if (message == lastText && nowT - lastTime < 10000) return
            lastText = message
            lastTime = nowT
        }

        // নোটিফিকেশনের লেখা ইনপুট বক্সে বসানো (অ্যাপ খোলা থাকলে সঙ্গে সঙ্গে দেখা যায়)
        prefs.edit().putString("inbox", message).apply()
        InputBus.listener?.invoke(message)

        val pkg = sbn.packageName
        val phoneOnly = Speaker.planOf(this) == listOf('p')
        val fut: Future<Speaker.Fetched>? = if (phoneOnly) {
            null
        } else {
            fetchPool.submit(Callable<Speaker.Fetched> { Speaker.fetch(this, message) })
        }

        playPool.execute {
            var result: String
            val diag = Speaker.diag(this)
            try {
                if (fut == null) {
                    speakPhone(message)
                    result = "ফোনের ভয়েস (বাছাই অনুযায়ী)"
                } else {
                    val f = try {
                        fut.get()
                    } catch (e: Exception) {
                        Speaker.Fetched(null, 0, "", 0L, "", "ত্রুটি: ${e.message}")
                    }
                    val pcm = f.pcm
                    val waited = System.currentTimeMillis() - nowT
                    if (pcm != null) {
                        Speaker.play(this, pcm, f.rate)
                        result = "${f.source}\nসময়: ${String.format(Locale.US, "%.1f সেকেন্ড", f.ms / 1000.0)}" +
                            (if (f.fail.isNotBlank()) "\nআগে ব্যর্থ: ${f.fail}" else "")
                    } else if (Speaker.allowPhone(this)) {
                        speakPhone(message)
                        result = "ব্যর্থ: ${f.error} → ফোনের ভয়েস"
                    } else {
                        result = "ব্যর্থ: ${f.error}"
                    }
                }
            } catch (e: Exception) {
                result = "ত্রুটি: ${e.message}"
            }
            val time = SimpleDateFormat("dd/MM HH:mm", Locale.US).format(Date())
            saveLog(
                "$time  অ্যাপ: $pkg\nবার্তা: ${message.take(100)}\nফলাফল: $result\n$diag"
            )
        }
    }

    private fun saveLog(entry: String) {
        val p = getSharedPreferences("cfg", Context.MODE_PRIVATE)
        val old = p.getString("lastLog", "").orEmpty()
        val items = if (old.isBlank()) emptyList() else old.split(LOG_SEP)
        val all = (listOf(entry) + items).take(6)
        p.edit().putString("lastLog", all.joinToString(LOG_SEP)).apply()
    }

    private fun extractBody(extras: android.os.Bundle): String {
        val c = ArrayList<String>()
        extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.let { c.add(it) }
        extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.let { c.add(it) }
        extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.let { lines ->
            c.add(lines.joinToString(". "))
        }
        val msgs = extras.getParcelableArray(Notification.EXTRA_MESSAGES)
        if (msgs != null) {
            val last = msgs.mapNotNull {
                (it as? android.os.Bundle)?.getCharSequence("text")?.toString()
            }.takeLast(2).joinToString(". ")
            c.add(last)
        }
        return c.filter { it.isNotBlank() }.maxByOrNull { it.length } ?: ""
    }

    /** ফোনের ভয়েস তৈরি (একবারই)। ব্যাকগ্রাউন্ড থ্রেডে চালাতে হবে। */
    private fun ensureTts(): TextToSpeech? {
        tts?.let { return it }
        val latch = CountDownLatch(1)
        val ok = AtomicBoolean(false)
        val engine = TextToSpeech(applicationContext) { st ->
            ok.set(st == TextToSpeech.SUCCESS)
            latch.countDown()
        }
        latch.await(5, TimeUnit.SECONDS)
        if (!ok.get()) {
            engine.shutdown()
            return null
        }
        engine.language = Locale("bn", "BD")
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) {
                ttsDone?.countDown()
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                ttsDone?.countDown()
            }

            override fun onStop(utteranceId: String?, interrupted: Boolean) {
                ttsDone?.countDown()
            }
        })
        tts = engine
        return engine
    }

    /** ফোনের ভয়েসে পড়ে, শেষ হওয়া পর্যন্ত অপেক্ষা করে (যাতে পরের অডিওর সাথে মিশে না যায়)। */
    private fun speakPhone(text: String) {
        if (Speaker.isMuted(this)) return
        val engine = ensureTts() ?: return
        engine.setAudioAttributes(Speaker.outAttrs(this))
        val latch = CountDownLatch(1)
        ttsDone = latch
        val r = engine.speak(text, TextToSpeech.QUEUE_FLUSH, Speaker.ttsParams(this), "nv")
        if (r != TextToSpeech.SUCCESS) return
        latch.await(30, TimeUnit.SECONDS)
    }

    override fun onDestroy() {
        tts?.shutdown()
        fetchPool.shutdownNow()
        playPool.shutdownNow()
        super.onDestroy()
    }
}
