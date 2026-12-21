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
import kotlin.math.abs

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
    private lateinit var startUsb: Button
    /** The test asked for is the link's alone: no VTX needed. */
    private var usbOnly = false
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
            else say("Izin USB ditolak. Tekan tombol tes lagi, lalu pilih OK/Izinkan.")
        }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        usb = getSystemService(UsbManager::class.java)
        val pad = (16 * resources.displayMetrics.density).toInt()
        channel = Spinner(this).apply {
            adapter = ArrayAdapter(this@Usb2TestActivity, android.R.layout.simple_spinner_dropdown_item,
                listOf("Otomatis (cari sendiri)") + channels.map { "${it.band}${it.number}  -  ${it.mhz} MHz" })
        }
        start = Button(this).apply { this.text = "MULAI TES (perlu VTX)"; setOnClickListener { usbOnly = false; begin() } }
        startUsb = Button(this).apply { this.text = "TES USB SAJA (tanpa VTX)"; setOnClickListener { usbOnly = true; begin() } }
        share = Button(this).apply { this.text = "BAGIKAN HASIL"; isEnabled = false; setOnClickListener { send() } }
        text = TextView(this).apply { textSize = 16f; setTextIsSelectable(true); setPadding(0, pad, 0, 0) }
        setContentView(ScrollView(this).apply {
            fitsSystemWindows = true
            addView(LinearLayout(this@Usb2TestActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(pad, pad, pad, pad)
                addView(TextView(this@Usb2TestActivity).apply { this.text = "Tes USB 2 (analog) v3"; textSize = 22f })
                addView(TextView(this@Usb2TestActivity).apply { this.text = "Channel VTX:"; setPadding(0, pad, 0, 0) })
                addView(channel); addView(start); addView(startUsb); addView(share); addView(text)
            })
        })
        say("BELUM ADA VTX? Colok dongle, lalu tekan TES USB SAJA. Lamanya sekitar 1 menit.\n\nSUDAH ADA VTX:\n1. Nyalakan VTX analog, jarak 2 sampai 5 meter dari HP.\n2. Biarkan channel di Otomatis, atau pilih channel VTX sendiri.\n" +
            "3. Colok dongle ke HP.\n4. Tekan MULAI TES dan tunggu sekitar 1,5 menit.\n\n" +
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
        startUsb.isEnabled = false
        share.isEnabled = false
        result = null
        val alone = usbOnly
        val ch = channels.getOrNull(channel.selectedItemPosition - 1)   // null: found by the test
        thread(name = "usb2test") {
            var conn: UsbDeviceConnection? = null
            try {
                conn = checkNotNull(usb.openDevice(d)) { "Dongle sedang dipakai aplikasi lain. Tutup fpvDROID dulu." }
                test(conn, d, ch, alone)
            } catch (e: Throwable) {
                say("GAGAL: ${e.message ?: e}\n\nCabut dongle, colok lagi, lalu ulangi. Kalau tetap gagal, kirim screenshot ini.")
            } finally {
                runCatching { Native.close() }
                conn?.close()
                busy = false
                runOnUiThread { start.isEnabled = true; startUsb.isEnabled = true; share.isEnabled = result != null }
            }
        }
    }

    private fun test(conn: UsbDeviceConnection, d: UsbDevice, picked: Channel?, alone: Boolean) {
        val dir = checkNotNull(getExternalFilesDir(null)) { "Penyimpanan HP tidak tersedia." }
        val log = File(dir, "usb2test.log")
        Native.init(log.absolutePath)
        say("Menyalakan dongle, tunggu sekitar 5 detik...")
        val err = Native.open(conn.fileDescriptor)
        check(err.isEmpty()) { "dongle tidak mau menyala ($err)" }
        val usb3 = Native.superspeed()
        val levels = JSONObject()
        // (alone: any channel does, the samples come as fast with nothing on the air)
        val ch = if (alone) Channels.of('R')[3] else find(picked, levels)
        val hz = ch.mhz * 1e6

        Native.setGain(30.0)
        val speed = stream(if (alone) "Tes kecepatan USB" else "Langkah 2 dari 3: tes kecepatan USB", RATE_5, if (alone) ALONE_S else SPEED_S, hz)
        val share = if (speed.optDouble("expected") > 0) 100.0 * speed.optDouble("banks") / speed.optDouble("expected") else 0.0
        val steady = !speed.optBoolean("gapped") && speed.optInt("seq_gaps") == 0 && speed.optInt("stream_runs") == 1

        val made = mutableListOf<File>()
        // beside the carrier too: 5 MHz off, the chip's DC point is off the picture, and 5 MS/s folds it back on itself
        for ((n, shot) in (if (alone) emptyList() else SHOTS).withIndex()) {
            val (rate, gain, off) = shot
            Native.setGain(gain)
            val name = "rate${if (rate == RATE_5) 5 else 20}-gain${gain.toInt()}-off${off.toInt()}"
            made += capture("Langkah 3 dari 3: merekam sinyal ${ch.band}${ch.number} (${n + 1} dari ${SHOTS.size})", File(dir, name),
                rate, if (rate == RATE_5) 0.25 else 0.1, hz + off * 1e6)
        }

        say("Menyimpan hasil...")
        val verdict = when {
            steady && share > 99 -> "LULUS: HP kuat menerima 5 MS/s tanpa putus."
            speed.optBoolean("gapped") -> "BELUM CUKUP: USB HP lebih lambat dari 5 MS/s, data diterima terputus-putus."
            else -> "KURANG STABIL: data 5 MS/s kadang hilang."
        }
        val report = JSONObject().put("phone", "${Build.MANUFACTURER} ${Build.MODEL}").put("android", Build.VERSION.RELEASE)
            .put("adapter", "%04x:%04x".format(d.vendorId, d.productId)).put("usb3", usb3).put("channel", "${ch.band}${ch.number}")
            .put("mhz", ch.mhz).put("verdict", verdict).put("speed", speed).put("levels", levels).put("auto", picked == null).put("usb_only", alone)
        val name = "fpvdroid-usb2-${SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())}.zip"
        val uri = save(name, report, log, made)
        runOnUiThread { result = uri }
        say("$verdict\n\n${if (alone) "Tes USB saja, 60 detik" else "VTX: ${ch.band}${ch.number} (${ch.mhz} MHz)"}\nData diterima: ${"%.1f".format(share)}%\nData hilang: ${speed.optInt("seq_gaps")} kali\n" +
            "Restart: ${speed.optInt("stream_runs") - 1} kali\nWaktu kirim: ${"%.0f".format(speed.optDouble("ship_us"))} dari 1618 us\n" +
            "Sambungan: ${if (usb3) "USB 3" else "USB 2"}\n\nSELESAI. File: Download/fpvDROID/$name\n" +
            "Kirim screenshot ini, atau tekan BAGIKAN HASIL.")
    }

    /** The channel the VTX is on: [picked], once it is seen to be there; none picked, the strongest signal that never pauses. */
    private fun find(picked: Channel?, levels: JSONObject): Channel {
        Native.setGain(20.0)
        fun look(mhz: Double, what: String): JSONObject = stream(what, RATE_20, 0.4, mhz * 1e6)
        if (picked != null) {
            val level = look(picked.mhz + 5.0, "Langkah 1 dari 3: mengecek sinyal di ${picked.band}${picked.number}").optDouble("level")
            levels.put("${picked.mhz}", level)
            check(level >= LEAST_LEVEL) { "sinyal VTX tidak terdeteksi di ${picked.band}${picked.number} (level ${"%.1f".format(level)}).\n" +
                "Cek VTX sudah menyala, atau pilih Otomatis." }
            return picked
        }
        val steps = (5365..5950 step 15).toList()
        var best = 0.0
        var at = 0.0
        for ((n, mhz) in steps.withIndex()) {
            val r = look(mhz.toDouble(), "Langkah 1 dari 3: mencari VTX, $mhz MHz (${n + 1} dari ${steps.size})")
            val level = r.optDouble("level")
            levels.put("$mhz", level)
            if (level > best) { best = level; at = r.optDouble("carrier_mhz") }
        }
        check(best >= LEAST_LEVEL) { "VTX tidak ditemukan di semua channel (level tertinggi ${"%.1f".format(best)}).\n" +
            "Cek VTX sudah menyala dan antenanya terpasang, lalu dekatkan ke 2 meter." }
        // once more, near it: the chip's DC point beside the carrier, and its mean frequency from the middle of the band
        val again = look(at + 5.0, "Langkah 1 dari 3: memastikan channel VTX")
        levels.put("carrier_mhz", again.optDouble("carrier_mhz")).put("carrier_first_mhz", at)
        return channels.minBy { abs(it.mhz - again.optDouble("carrier_mhz")) }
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
            say("$what...\nTunggu, jangan cabut dongle." + if (seconds > 10) "\n${"%.0f".format(last?.optDouble("seconds") ?: 0.0)} dari ${seconds.toInt()} detik" else "")
            Thread.sleep(if (seconds < 1) 100 else 300)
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
        const val ALONE_S = 60.0
        const val CAPTURE_S = 6.0
        /** The recordings: rate, gain (dB), MHz beside the carrier. */
        val SHOTS = listOf(Triple(RATE_5, 20.0, 0.0), Triple(RATE_5, 5.0, 5.0), Triple(RATE_5, 20.0, 5.0),
            Triple(RATE_5, 35.0, 5.0), Triple(RATE_20, 20.0, 5.0))
        /** Noise alone reads 3.5 at 20 dB (a T3U Plus on a Poco F5). */
        const val LEAST_LEVEL = 8.0
        /** res/xml/device_filter.xml's. */
        val IDS = setOf(0x2357 to 0x0115, 0x2357 to 0x0116, 0x2357 to 0x012d, 0x2357 to 0x0138, 0x0bda to 0xb812)
    }
}
