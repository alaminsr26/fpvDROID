package com.fpvdroid.app

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.concurrent.thread

/**
 * The USB 2 test build's only screen. It leaves the adapter at USB 2 and finds out two things: whether this phone
 * takes 5 MS/s from it without a break, and what an analog VTX looks like at that rate (short recordings, one .zip in
 * Download/fpvDROID). There is no live picture.
 */
class Usb2TestActivity : Activity() {
    private lateinit var usb: UsbManager
    private lateinit var channel: Spinner
    private lateinit var start: Button
    private lateinit var share: Button
    private lateinit var text: TextView
    private val channels = Channels.bands.flatMap { Channels.of(it.first) }
    private var result: Uri? = null
    @Volatile private var busy = false
    @Volatile private var gone = false

    private val answer = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (i.action != PERMISSION || busy) return
            val d = adapter()
            if (d != null && usb.hasPermission(d)) run(d)
            else say("Izin USB ditolak. Tekan MULAI TES lagi, lalu pilih OK/Izinkan.")
        }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        usb = getSystemService(UsbManager::class.java)
        val pad = (16 * resources.displayMetrics.density).toInt()
        channel = Spinner(this).apply {
            adapter = ArrayAdapter(this@Usb2TestActivity, android.R.layout.simple_spinner_dropdown_item,
                channels.map { "${it.band}${it.number}  -  ${it.mhz} MHz" })
        }
        start = Button(this).apply { this.text = "MULAI TES"; setOnClickListener { begin() } }
        share = Button(this).apply { this.text = "BAGIKAN HASIL"; isEnabled = false; setOnClickListener { send() } }
        text = TextView(this).apply { textSize = 16f; setTextIsSelectable(true); setPadding(0, pad, 0, 0) }
        setContentView(ScrollView(this).apply {
            fitsSystemWindows = true
            addView(LinearLayout(this@Usb2TestActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(pad, pad, pad, pad)
                addView(TextView(this@Usb2TestActivity).apply { this.text = "Tes USB 2 (analog)"; textSize = 22f })
                addView(TextView(this@Usb2TestActivity).apply { this.text = "Channel VTX:"; setPadding(0, pad, 0, 0) })
                addView(channel); addView(start); addView(share); addView(text)
            })
        })
        say("1. Nyalakan VTX analog, jarak 2 sampai 5 meter dari HP.\n2. Pilih channel yang sama dengan VTX.\n" +
            "3. Colok dongle ke HP.\n4. Tekan MULAI TES dan tunggu sekitar 1 menit.\n\n" +
            "Aplikasi ini belum menampilkan video.")
        val f = IntentFilter(PERMISSION)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(answer, f, Context.RECEIVER_NOT_EXPORTED)
        else @Suppress("UnspecifiedRegisterReceiverFlag") registerReceiver(answer, f)
    }

    override fun onDestroy() {
        gone = true
        unregisterReceiver(answer)
        super.onDestroy()
    }

    private fun say(s: String) = runOnUiThread { text.text = s }

    private fun adapter(): UsbDevice? = usb.deviceList.values.firstOrNull { (it.vendorId to it.productId) in IDS }

    private fun begin() {
        if (busy) return
        val d = adapter()
        if (d == null) {
            val seen = usb.deviceList.values.joinToString { "%04x:%04x".format(it.vendorId, it.productId) }
            say("Dongle tidak terbaca. Cabut, colok lagi, dan aktifkan OTG di pengaturan HP kalau ada.\n" +
                "USB yang terlihat: ${seen.ifEmpty { "tidak ada" }}")
            return
        }
        if (usb.hasPermission(d)) return run(d)
        say("Menunggu izin USB. Pilih OK/Izinkan di layar.")
        val ask = Intent(PERMISSION).setPackage(packageName)
        val mutable = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        usb.requestPermission(d, PendingIntent.getBroadcast(this, 0, ask, mutable))
    }

    private fun run(d: UsbDevice) {
        if (busy) return
        busy = true
        start.isEnabled = false
        share.isEnabled = false
        result = null
        val ch = channels[channel.selectedItemPosition]
        thread(name = "usb2test") {
            var conn: UsbDeviceConnection? = null
            try {
                conn = checkNotNull(usb.openDevice(d)) { "Dongle sedang dipakai aplikasi lain. Tutup fpvDROID dulu." }
                test(conn, d, ch)
            } catch (e: Throwable) {
                say("GAGAL: ${e.message ?: e}\n\nCabut dongle, colok lagi, lalu ulangi. Kalau tetap gagal, kirim screenshot ini.")
            } finally {
                runCatching { Native.close() }
                conn?.close()
                busy = false
                runOnUiThread { start.isEnabled = true; share.isEnabled = result != null }
            }
        }
    }

    private fun test(conn: UsbDeviceConnection, d: UsbDevice, ch: Channel) {
        val dir = checkNotNull(getExternalFilesDir(null)) { "Penyimpanan HP tidak tersedia." }
        val log = File(dir, "usb2test.log")
        Native.init(log.absolutePath)
        say("Menyalakan dongle, tunggu sekitar 5 detik...")
        val err = Native.open(conn.fileDescriptor)
        check(err.isEmpty()) { "dongle tidak mau menyala ($err)" }
        val hz = ch.mhz * 1e6
        val usb3 = Native.superspeed()

        Native.setGain(30.0)
        val speed = stream("Langkah 1 dari 3: tes kecepatan USB", RATE_5, SPEED_S, hz)
        val share = if (speed.optDouble("expected") > 0) 100.0 * speed.optDouble("banks") / speed.optDouble("expected") else 0.0
        val steady = !speed.optBoolean("gapped") && speed.optInt("seq_gaps") == 0 && speed.optInt("stream_runs") == 1

        val made = mutableListOf<File>()
        for ((n, gain) in GAINS.withIndex()) {
            Native.setGain(gain)
            made += capture("Langkah 2 dari 3: merekam sinyal (${n + 1} dari ${GAINS.size})", File(dir, "rate5-gain${gain.toInt()}"), RATE_5, 0.3, hz)
        }
        Native.setGain(GAINS[1])
        made += capture("Langkah 3 dari 3: merekam pembanding", File(dir, "rate20-gain${GAINS[1].toInt()}"), RATE_20, 0.1, hz)

        say("Menyimpan hasil...")
        val verdict = when {
            steady && share > 99 -> "LULUS: HP kuat menerima 5 MS/s tanpa putus."
            speed.optBoolean("gapped") -> "BELUM CUKUP: USB HP lebih lambat dari 5 MS/s, data diterima terputus-putus."
            else -> "KURANG STABIL: data 5 MS/s kadang hilang."
        }
        val report = JSONObject().put("phone", "${Build.MANUFACTURER} ${Build.MODEL}").put("android", Build.VERSION.RELEASE)
            .put("adapter", "%04x:%04x".format(d.vendorId, d.productId)).put("usb3", usb3).put("channel", "${ch.band}${ch.number}")
            .put("mhz", ch.mhz).put("verdict", verdict).put("speed", speed)
        val name = "fpvdroid-usb2-${SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())}.zip"
        val uri = save(name, report, log, made)
        runOnUiThread { result = uri }
        say("$verdict\n\nData diterima: ${"%.1f".format(share)}%\nData hilang: ${speed.optInt("seq_gaps")} kali\n" +
            "Sambungan: ${if (usb3) "USB 3" else "USB 2"}\n\nSELESAI. File: Download/fpvDROID/$name\n" +
            "Tekan BAGIKAN HASIL dan kirim file itu ke Claude.")
    }

    /** A stream test at [rate], waited for: the radio's own result of it. */
    private fun stream(what: String, rate: Int, seconds: Double, hz: Double, done: () -> Boolean = { false }): JSONObject {
        val id = Native.streamTestAt(rate, seconds, hz)
        val end = SystemClock.elapsedRealtime() + (seconds * 1000).toLong() + 15_000
        var last: JSONObject? = null
        while (SystemClock.elapsedRealtime() < end) {
            check(!gone) { "aplikasi ditutup" }
            val s = JSONObject(Native.status())
            s.optJSONObject("test")?.takeIf { it.optInt("id") == id }?.let { last = it }
            if (last?.optBoolean("done") == true || done()) break
            say("$what...\n${"%.0f".format(last?.optDouble("seconds") ?: 0.0)} detik. Jangan cabut dongle.")
            Thread.sleep(300)
        }
        return checkNotNull(last) { "dongle menyala tapi tidak mengirim data" }
    }

    /** [seconds] of samples recorded at [rate]: the files it made. */
    private fun capture(what: String, prefix: File, rate: Int, seconds: Double, hz: Double): List<File> {
        val all = listOf(".cs16", "_b.cs16", ".json", ".seq").map { File(prefix.path + it) }
        all.forEach { it.delete() }
        Native.record(seconds, prefix.path)
        fun ended() = RecordingProgress(JSONObject(Native.recording())).last == prefix.path
        stream(what, rate, CAPTURE_S, hz) { ended() }
        if (!ended()) Native.record(0.0, "")   // took none of it: not to be taken up by the next test
        all[1].delete()   // antenna B: not needed, and half the size
        return all.filter { it.exists() }
    }

    private fun save(name: String, report: JSONObject, log: File, files: List<File>): Uri {
        var at: Uri? = null
        DevFolder.SHARED.put(this, name, "application/zip") { uri ->
            at = uri
            val out = checkNotNull(contentResolver.openOutputStream(uri)) { "file hasil tidak bisa dibuat" }
            ZipOutputStream(out.buffered(1 shl 20)).use { zip ->
                zip.setLevel(Deflater.BEST_SPEED)
                fun entry(n: String, write: () -> Unit) { zip.putNextEntry(ZipEntry(n)); write(); zip.closeEntry() }
                entry("report.json") { zip.write(report.toString(2).toByteArray()) }
                for (f in files + log) if (f.exists()) entry(f.name) { f.inputStream().use { it.copyTo(zip) } }
            }
        }
        files.forEach { it.delete() }
        return checkNotNull(at)
    }

    private fun send() {
        val uri = result ?: return
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("application/zip")
            .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Bagikan hasil"))
    }

    private companion object {
        const val PERMISSION = "com.fpvdroid.usb2test.PERMISSION"
        const val RATE_5 = 4    // 80 MS/s >> 4
        const val RATE_20 = 2
        const val SPEED_S = 20.0
        const val CAPTURE_S = 6.0
        val GAINS = listOf(5.0, 20.0, 35.0)
        /** res/xml/device_filter.xml's. */
        val IDS = setOf(0x2357 to 0x0115, 0x2357 to 0x0116, 0x2357 to 0x012d, 0x2357 to 0x0138, 0x0bda to 0xb812)
    }
}
