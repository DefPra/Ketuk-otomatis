package com.warung.hint

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private val reqProjection = 1001
    private val reqNotif = 1002
    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val pad = (24 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.gravity = Gravity.CENTER
        root.setPadding(pad, pad, pad, pad)

        val info = TextView(this)
        info.text = "Warung Hint\n\nTekan MULAI, beri izin, lalu buka game (mode latihan). " +
            "Lingkaran kuning menunjuk barang yang harus diketuk, dengan angka sisa jumlahnya."
        info.textSize = 16f
        info.gravity = Gravity.CENTER

        status = TextView(this)
        status.gravity = Gravity.CENTER
        status.setPadding(0, pad / 2, 0, pad / 2)

        AutoPrefs.load(this)
        val autoCheck = CheckBox(this)
        autoCheck.text = "Ketuk otomatis (hanya mode latihan)"
        autoCheck.isChecked = AutoPrefs.enabled
        autoCheck.setOnCheckedChangeListener { _, checked ->
            AutoPrefs.set(this, checked)
        }

        val accBtn = Button(this)
        accBtn.text = "BUKA PENGATURAN AKSESIBILITAS"
        accBtn.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        val startBtn = Button(this)
        startBtn.text = "MULAI"
        startBtn.setOnClickListener { start() }

        val stopBtn = Button(this)
        stopBtn.text = "BERHENTI"
        stopBtn.setOnClickListener {
            stopService(Intent(this, CaptureService::class.java))
            Toast.makeText(this, "Dihentikan", Toast.LENGTH_SHORT).show()
        }

        root.addView(info)
        root.addView(status)
        root.addView(autoCheck)
        root.addView(accBtn)
        root.addView(startBtn)
        root.addView(stopBtn)
        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        status.text = if (AutoTapService.instance != null) {
            "Aksesibilitas: AKTIF (ketuk otomatis siap)"
        } else {
            "Aksesibilitas: belum aktif (hanya perlu untuk ketuk otomatis)"
        }
    }

    private fun start() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(
                this,
                "Izinkan 'Tampil di atas aplikasi lain', lalu kembali dan tekan MULAI lagi",
                Toast.LENGTH_LONG
            ).show()
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
            return
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), reqNotif)
            return
        }
        askProjection()
    }

    private fun askProjection() {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        startActivityForResult(mpm.createScreenCaptureIntent(), reqProjection)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == reqNotif) askProjection()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == reqProjection) {
            if (resultCode == RESULT_OK && data != null) {
                val i = Intent(this, CaptureService::class.java)
                i.putExtra(CaptureService.EXTRA_CODE, resultCode)
                i.putExtra(CaptureService.EXTRA_DATA, data)
                startForegroundService(i)
                Toast.makeText(this, "Aktif. Buka game sekarang.", Toast.LENGTH_LONG).show()
                moveTaskToBack(true)
            } else {
                Toast.makeText(this, "Izin rekam layar ditolak", Toast.LENGTH_LONG).show()
            }
        }
    }
}
