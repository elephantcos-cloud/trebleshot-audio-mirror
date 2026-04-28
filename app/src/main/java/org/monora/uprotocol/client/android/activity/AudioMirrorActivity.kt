package org.monora.uprotocol.client.android.activity

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar
import androidx.core.content.ContextCompat
import com.google.android.material.tabs.TabLayout
import com.google.zxing.BarcodeFormat
import org.monora.android.codescanner.BarcodeEncoder
import org.monora.android.codescanner.CodeScanner
import org.monora.android.codescanner.CodeScannerView
import org.monora.uprotocol.client.android.R
import org.monora.uprotocol.client.android.service.AudioPlaybackService
import org.monora.uprotocol.client.android.service.AudioStreamService
import java.net.Inet4Address
import java.net.NetworkInterface

class AudioMirrorActivity : AppCompatActivity() {

    // Server views
    private lateinit var serverLayout: LinearLayout
    private lateinit var qrImageView: ImageView
    private lateinit var serverStatusText: TextView
    private lateinit var startStopBtn: Button

    // Client views
    private lateinit var clientLayout: FrameLayout
    private lateinit var scannerView: CodeScannerView
    private lateinit var listeningLayout: LinearLayout
    private lateinit var listeningStatusText: TextView
    private lateinit var disconnectBtn: Button
    private lateinit var scanInstructionText: TextView

    private var codeScanner: CodeScanner? = null
    private var isServerRunning = false
    private var isClientConnected = false

    private val mediaProjectionManager by lazy {
        getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
    }

    private val requestCameraPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            startScanner()
        } else {
            Toast.makeText(this, R.string.camera_permission_notice, Toast.LENGTH_SHORT).show()
        }
    }

    private val requestAudioPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                requestMediaProjection.launch(mediaProjectionManager.createScreenCaptureIntent())
            } else {
                startStreamingWithMic()
            }
        } else {
            Toast.makeText(this, R.string.audio_mirror_permission_denied, Toast.LENGTH_SHORT).show()
        }
    }

    private val requestMediaProjection = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK && result.data != null) {
            startStreamingWithProjection(result.resultCode, result.data!!)
        } else {
            Toast.makeText(this, R.string.audio_mirror_projection_denied, Toast.LENGTH_SHORT).show()
        }
    }

    private val streamStatusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val status = intent.getStringExtra(AudioStreamService.EXTRA_STATUS) ?: return
            runOnUiThread {
                when (status) {
                    AudioStreamService.STATUS_WAITING -> {
                        isServerRunning = true
                        serverStatusText.text = getString(R.string.audio_mirror_waiting_client)
                        startStopBtn.text = getString(R.string.stop)
                    }
                    AudioStreamService.STATUS_CONNECTED -> {
                        serverStatusText.text = getString(R.string.audio_mirror_client_connected)
                    }
                    AudioStreamService.STATUS_STOPPED -> {
                        isServerRunning = false
                        serverStatusText.text = getString(R.string.audio_mirror_stopped)
                        startStopBtn.text = getString(R.string.audio_mirror_start_streaming)
                        qrImageView.setImageBitmap(null)
                        qrImageView.visibility = View.GONE
                    }
                }
            }
        }
    }

    private val playStatusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val status = intent.getStringExtra(AudioPlaybackService.EXTRA_STATUS) ?: return
            runOnUiThread {
                when (status) {
                    AudioPlaybackService.STATUS_CONNECTING -> {
                        listeningStatusText.text = getString(R.string.audio_mirror_connecting)
                    }
                    AudioPlaybackService.STATUS_CONNECTED -> {
                        isClientConnected = true
                        showListeningState(true)
                        listeningStatusText.text = getString(R.string.audio_mirror_now_listening)
                    }
                    AudioPlaybackService.STATUS_STOPPED -> {
                        isClientConnected = false
                        showListeningState(false)
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_audio_mirror)

        val toolbar = findViewById<Toolbar>(R.id.toolbar)
        setSupportActionBar(toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.audio_mirror)

        // Server views
        serverLayout = findViewById(R.id.serverLayout)
        qrImageView = findViewById(R.id.qrImage)
        serverStatusText = findViewById(R.id.serverStatusText)
        startStopBtn = findViewById(R.id.startStopBtn)

        // Client views
        clientLayout = findViewById(R.id.clientLayout)
        scannerView = findViewById(R.id.scannerView)
        listeningLayout = findViewById(R.id.listeningLayout)
        listeningStatusText = findViewById(R.id.listeningStatusText)
        disconnectBtn = findViewById(R.id.disconnectBtn)
        scanInstructionText = findViewById(R.id.scanInstructionText)

        // Tabs
        val tabLayout = findViewById<TabLayout>(R.id.tabLayout)
        tabLayout.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                if (tab.position == 0) showServerMode() else showClientMode()
            }
            override fun onTabUnselected(tab: TabLayout.Tab?) {}
            override fun onTabReselected(tab: TabLayout.Tab?) {}
        })

        // Buttons
        startStopBtn.setOnClickListener {
            if (isServerRunning) {
                stopStreaming()
            } else {
                requestAudioAndStartStreaming()
            }
        }

        disconnectBtn.setOnClickListener {
            stopListening()
        }

        showServerMode()
        setupScanner()
    }

    override fun onResume() {
        super.onResume()
        val streamFilter = IntentFilter(AudioStreamService.ACTION_STATUS)
        val playFilter = IntentFilter(AudioPlaybackService.ACTION_STATUS)
        registerReceiver(streamStatusReceiver, streamFilter)
        registerReceiver(playStatusReceiver, playFilter)

        if (clientLayout.visibility == View.VISIBLE && !isClientConnected) {
            resumeScannerIfPermitted()
        }
    }

    override fun onPause() {
        super.onPause()
        unregisterReceiver(streamStatusReceiver)
        unregisterReceiver(playStatusReceiver)
        codeScanner?.releaseResources()
    }

    override fun onSupportNavigateUp(): Boolean {
        onBackPressed()
        return true
    }

    private fun setupScanner() {
        codeScanner = CodeScanner(this, scannerView, {
            runOnUiThread {
                handleQrScan(it.text)
            }
        })
    }

    private fun showServerMode() {
        serverLayout.visibility = View.VISIBLE
        clientLayout.visibility = View.GONE
        codeScanner?.releaseResources()
    }

    private fun showClientMode() {
        serverLayout.visibility = View.GONE
        clientLayout.visibility = View.VISIBLE
        if (isClientConnected) {
            showListeningState(true)
        } else {
            showListeningState(false)
            resumeScannerIfPermitted()
        }
    }

    private fun showListeningState(listening: Boolean) {
        if (listening) {
            scannerView.visibility = View.GONE
            scanInstructionText.visibility = View.GONE
            listeningLayout.visibility = View.VISIBLE
            codeScanner?.releaseResources()
        } else {
            scannerView.visibility = View.VISIBLE
            scanInstructionText.visibility = View.VISIBLE
            listeningLayout.visibility = View.GONE
            resumeScannerIfPermitted()
        }
    }

    private fun resumeScannerIfPermitted() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            == PackageManager.PERMISSION_GRANTED
        ) {
            codeScanner?.startPreview()
        }
    }

    private fun startScanner() {
        codeScanner?.startPreview()
    }

    private fun requestAudioAndStartStreaming() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            requestAudioPermission.launch(Manifest.permission.RECORD_AUDIO)
        } else {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                requestMediaProjection.launch(mediaProjectionManager.createScreenCaptureIntent())
            } else {
                startStreamingWithMic()
            }
        }
    }

    private fun startStreamingWithProjection(resultCode: Int, data: Intent) {
        val ip = getLocalIpAddress()
        val intent = Intent(this, AudioStreamService::class.java).apply {
            putExtra(AudioStreamService.EXTRA_RESULT_CODE, resultCode)
            putExtra(AudioStreamService.EXTRA_DATA, data)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        isServerRunning = true
        startStopBtn.text = getString(R.string.stop)
        serverStatusText.text = getString(R.string.audio_mirror_starting)
        showQrCode(ip, AudioStreamService.PORT)
    }

    private fun startStreamingWithMic() {
        val ip = getLocalIpAddress()
        val intent = Intent(this, AudioStreamService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        isServerRunning = true
        startStopBtn.text = getString(R.string.stop)
        serverStatusText.text = getString(R.string.audio_mirror_starting)
        showQrCode(ip, AudioStreamService.PORT)
    }

    private fun stopStreaming() {
        val intent = Intent(this, AudioStreamService::class.java).apply {
            action = AudioStreamService.ACTION_STOP
        }
        startService(intent)
        isServerRunning = false
        startStopBtn.text = getString(R.string.audio_mirror_start_streaming)
        serverStatusText.text = getString(R.string.audio_mirror_stopped)
        qrImageView.setImageBitmap(null)
        qrImageView.visibility = View.GONE
    }

    private fun stopListening() {
        val intent = Intent(this, AudioPlaybackService::class.java).apply {
            action = AudioPlaybackService.ACTION_STOP
        }
        startService(intent)
        isClientConnected = false
        showListeningState(false)
    }

    private fun showQrCode(ip: String, port: Int) {
        val content = "audiomirror;$ip;$port"
        try {
            val encoder = BarcodeEncoder()
            val size = resources.getDimensionPixelSize(R.dimen.qr_code_size)
            val matrix = encoder.encode(content, BarcodeFormat.QR_CODE, size, size)
            val bitmap = encoder.createBitmap(matrix)
            qrImageView.setImageBitmap(bitmap)
            qrImageView.visibility = View.VISIBLE
        } catch (e: Exception) {
            Toast.makeText(this, "QR code error: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun handleQrScan(code: String) {
        codeScanner?.releaseResources()
        try {
            val parts = code.split(";")
            if (parts.size >= 3 && parts[0] == "audiomirror") {
                val ip = parts[1]
                val port = parts[2].toInt()
                connectToStream(ip, port)
            } else {
                Toast.makeText(this, R.string.audio_mirror_invalid_qr, Toast.LENGTH_SHORT).show()
                codeScanner?.startPreview()
            }
        } catch (e: Exception) {
            Toast.makeText(this, R.string.audio_mirror_invalid_qr, Toast.LENGTH_SHORT).show()
            codeScanner?.startPreview()
        }
    }

    private fun connectToStream(ip: String, port: Int) {
        listeningStatusText.text = getString(R.string.audio_mirror_connecting)
        showListeningState(true)

        val intent = Intent(this, AudioPlaybackService::class.java).apply {
            putExtra(AudioPlaybackService.EXTRA_HOST, ip)
            putExtra(AudioPlaybackService.EXTRA_PORT, port)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    private fun getLocalIpAddress(): String {
        try {
            val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val ipInt = wifiManager.connectionInfo.ipAddress
            if (ipInt != 0) {
                return String.format(
                    "%d.%d.%d.%d",
                    ipInt and 0xff,
                    ipInt shr 8 and 0xff,
                    ipInt shr 16 and 0xff,
                    ipInt shr 24 and 0xff
                )
            }
            // Fallback: iterate network interfaces
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                val addresses = iface.inetAddresses
                while (addresses.hasMoreElements()) {
                    val addr = addresses.nextElement()
                    if (!addr.isLoopbackAddress && addr is Inet4Address) {
                        return addr.hostAddress ?: continue
                    }
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return "127.0.0.1"
    }

    companion object {
        private const val TAG = "AudioMirrorActivity"
    }
}
