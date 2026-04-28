package org.monora.uprotocol.client.android.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import org.monora.uprotocol.client.android.R
import org.monora.uprotocol.client.android.activity.AudioMirrorActivity
import java.io.IOException
import java.net.Socket

class AudioPlaybackService : Service() {

    private var socket: Socket? = null
    private var audioTrack: AudioTrack? = null
    private var playbackThread: Thread? = null
    private var isRunning = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        val host = intent?.getStringExtra(EXTRA_HOST) ?: run {
            stopSelf()
            return START_NOT_STICKY
        }
        val port = intent.getIntExtra(EXTRA_PORT, AudioStreamService.PORT)

        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification(host))

        startPlayback(host, port)
        return START_STICKY
    }

    private fun startPlayback(host: String, port: Int) {
        isRunning = true
        playbackThread = Thread {
            try {
                broadcastStatus(STATUS_CONNECTING)
                val sock = Socket(host, port)
                socket = sock
                Log.d(TAG, "Connected to $host:$port")
                broadcastStatus(STATUS_CONNECTED)

                val inputStream = sock.getInputStream()

                // Read channel count header (1 byte)
                val channelCount = inputStream.read()
                if (channelCount == -1) {
                    Log.e(TAG, "Failed to read channel count")
                    broadcastStatus(STATUS_STOPPED)
                    return@Thread
                }

                val sampleRate = 44100
                val channelConfig = if (channelCount == 2)
                    AudioFormat.CHANNEL_OUT_STEREO
                else
                    AudioFormat.CHANNEL_OUT_MONO
                val encoding = AudioFormat.ENCODING_PCM_16BIT
                val bufferSize = AudioTrack.getMinBufferSize(sampleRate, channelConfig, encoding)
                    .coerceAtLeast(4096)

                val track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(encoding)
                            .setSampleRate(sampleRate)
                            .setChannelMask(channelConfig)
                            .build()
                    )
                    .setBufferSizeInBytes(bufferSize)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()

                audioTrack = track
                track.play()

                val buffer = ByteArray(bufferSize)
                while (isRunning && !sock.isClosed) {
                    val bytesRead = inputStream.read(buffer, 0, buffer.size)
                    if (bytesRead == -1) {
                        Log.d(TAG, "Stream ended")
                        break
                    }
                    if (bytesRead > 0) {
                        track.write(buffer, 0, bytesRead)
                    }
                }
            } catch (e: IOException) {
                Log.e(TAG, "Playback error", e)
            } catch (e: Exception) {
                Log.e(TAG, "Unexpected error", e)
            } finally {
                try { audioTrack?.stop() } catch (_: Exception) {}
                try { audioTrack?.release() } catch (_: Exception) {}
                audioTrack = null
                try { socket?.close() } catch (_: Exception) {}
                broadcastStatus(STATUS_STOPPED)
                if (isRunning) stopSelf()
            }
        }.also { it.start() }
    }

    private fun broadcastStatus(status: String) {
        val intent = Intent(ACTION_STATUS)
        intent.putExtra(EXTRA_STATUS, status)
        sendBroadcast(intent)
    }

    override fun onDestroy() {
        super.onDestroy()
        isRunning = false
        try { audioTrack?.stop() } catch (_: Exception) {}
        try { audioTrack?.release() } catch (_: Exception) {}
        try { socket?.close() } catch (_: Exception) {}
        playbackThread?.interrupt()
        broadcastStatus(STATUS_STOPPED)
        Log.d(TAG, "Service destroyed")
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Audio Playback",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Audio Mirror playback service"
            }
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(host: String): Notification {
        val stopIntent = Intent(this, AudioPlaybackService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this, 0, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val openIntent = Intent(this, AudioMirrorActivity::class.java)
        val openPendingIntent = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.audio_mirror_listening))
            .setContentText(getString(R.string.audio_mirror_listening_desc, host))
            .setSmallIcon(R.drawable.ic_trebleshot)
            .setContentIntent(openPendingIntent)
            .addAction(0, getString(R.string.stop), stopPendingIntent)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val TAG = "AudioPlaybackService"
        const val CHANNEL_ID = "audio_mirror_play"
        const val NOTIFICATION_ID = 7891

        const val EXTRA_HOST = "host"
        const val EXTRA_PORT = "port"
        const val EXTRA_STATUS = "status"

        const val ACTION_STOP = "org.monora.uprotocol.client.android.action.AUDIO_PLAY_STOP"
        const val ACTION_STATUS = "org.monora.uprotocol.client.android.action.AUDIO_PLAY_STATUS"

        const val STATUS_CONNECTING = "connecting"
        const val STATUS_CONNECTED = "connected"
        const val STATUS_STOPPED = "stopped"
    }
}
