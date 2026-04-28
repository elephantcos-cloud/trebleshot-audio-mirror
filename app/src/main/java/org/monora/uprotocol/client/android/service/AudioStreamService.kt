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
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import org.monora.uprotocol.client.android.R
import org.monora.uprotocol.client.android.activity.AudioMirrorActivity
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket

class AudioStreamService : Service() {

    private var serverSocket: ServerSocket? = null
    private var clientSocket: Socket? = null
    private var audioRecord: AudioRecord? = null
    private var mediaProjection: MediaProjection? = null

    private var serverThread: Thread? = null
    private var streamThread: Thread? = null

    private var isRunning = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification())

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, -1) ?: -1
        val data = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
            intent?.getParcelableExtra<Intent>(EXTRA_DATA) else null

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && resultCode != -1 && data != null) {
            val projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            mediaProjection = projectionManager.getMediaProjection(resultCode, data)
            startServerWithSystemAudio()
        } else {
            startServerWithMic()
        }

        return START_STICKY
    }

    private fun startServerWithSystemAudio() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            isRunning = true
            serverThread = Thread {
                try {
                    serverSocket = ServerSocket(PORT)
                    Log.d(TAG, "Server started on port $PORT")
                    broadcastStatus(STATUS_WAITING)

                    while (isRunning) {
                        try {
                            val socket = serverSocket?.accept() ?: break
                            clientSocket = socket
                            Log.d(TAG, "Client connected: ${socket.inetAddress.hostAddress}")
                            broadcastStatus(STATUS_CONNECTED)
                            streamSystemAudio(socket)
                        } catch (e: IOException) {
                            if (isRunning) Log.e(TAG, "Accept error", e)
                        }
                    }
                } catch (e: IOException) {
                    Log.e(TAG, "Server error", e)
                } finally {
                    broadcastStatus(STATUS_STOPPED)
                }
            }.also { it.start() }
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun streamSystemAudio(socket: Socket) {
        val projection = mediaProjection ?: return
        val sampleRate = 44100
        val channelConfig = AudioFormat.CHANNEL_IN_STEREO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val bufferSize = AudioRecord.getMinBufferSize(sampleRate, channelConfig, encoding).coerceAtLeast(4096)

        val config = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()

        val record = AudioRecord.Builder()
            .setAudioPlaybackCaptureConfig(config)
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(encoding)
                    .setSampleRate(sampleRate)
                    .setChannelMask(channelConfig)
                    .build()
            )
            .setBufferSizeInBytes(bufferSize)
            .build()

        audioRecord = record
        record.startRecording()

        streamThread = Thread {
            try {
                val outputStream = socket.getOutputStream()
                outputStream.write(2) // channel count header
                outputStream.flush()

                val buffer = ByteArray(bufferSize)
                while (isRunning && !socket.isClosed) {
                    val bytesRead = record.read(buffer, 0, buffer.size)
                    if (bytesRead > 0) {
                        try {
                            outputStream.write(buffer, 0, bytesRead)
                            outputStream.flush()
                        } catch (e: IOException) {
                            Log.d(TAG, "Client disconnected")
                            break
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Stream error", e)
            } finally {
                record.stop()
                record.release()
                audioRecord = null
                try { socket.close() } catch (_: Exception) {}
                broadcastStatus(STATUS_WAITING)
            }
        }.also { it.start() }
    }

    private fun startServerWithMic() {
        isRunning = true
        serverThread = Thread {
            try {
                serverSocket = ServerSocket(PORT)
                Log.d(TAG, "Mic server started on port $PORT")
                broadcastStatus(STATUS_WAITING)

                while (isRunning) {
                    try {
                        val socket = serverSocket?.accept() ?: break
                        clientSocket = socket
                        broadcastStatus(STATUS_CONNECTED)
                        streamMicAudio(socket)
                    } catch (e: IOException) {
                        if (isRunning) Log.e(TAG, "Accept error", e)
                    }
                }
            } catch (e: IOException) {
                Log.e(TAG, "Server error", e)
            } finally {
                broadcastStatus(STATUS_STOPPED)
            }
        }.also { it.start() }
    }

    private fun streamMicAudio(socket: Socket) {
        val sampleRate = 44100
        val channelConfig = AudioFormat.CHANNEL_IN_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val bufferSize = AudioRecord.getMinBufferSize(sampleRate, channelConfig, encoding).coerceAtLeast(4096)

        @Suppress("MissingPermission")
        val record = AudioRecord(
            android.media.MediaRecorder.AudioSource.MIC,
            sampleRate,
            channelConfig,
            encoding,
            bufferSize
        )

        audioRecord = record
        record.startRecording()

        streamThread = Thread {
            try {
                val outputStream = socket.getOutputStream()
                outputStream.write(1) // channel count header (mono)
                outputStream.flush()

                val buffer = ByteArray(bufferSize)
                while (isRunning && !socket.isClosed) {
                    val bytesRead = record.read(buffer, 0, buffer.size)
                    if (bytesRead > 0) {
                        try {
                            outputStream.write(buffer, 0, bytesRead)
                            outputStream.flush()
                        } catch (e: IOException) {
                            Log.d(TAG, "Client disconnected")
                            break
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Stream error", e)
            } finally {
                record.stop()
                record.release()
                audioRecord = null
                try { socket.close() } catch (_: Exception) {}
                broadcastStatus(STATUS_WAITING)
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
        try { audioRecord?.stop() } catch (_: Exception) {}
        try { audioRecord?.release() } catch (_: Exception) {}
        try { clientSocket?.close() } catch (_: Exception) {}
        try { serverSocket?.close() } catch (_: Exception) {}
        try { mediaProjection?.stop() } catch (_: Exception) {}
        serverThread?.interrupt()
        streamThread?.interrupt()
        broadcastStatus(STATUS_STOPPED)
        Log.d(TAG, "Service destroyed")
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Audio Streaming",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Audio Mirror streaming service"
            }
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val stopIntent = Intent(this, AudioStreamService::class.java).apply {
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
            .setContentTitle(getString(R.string.audio_mirror_streaming))
            .setContentText(getString(R.string.audio_mirror_streaming_desc))
            .setSmallIcon(R.drawable.ic_trebleshot)
            .setContentIntent(openPendingIntent)
            .addAction(0, getString(R.string.stop), stopPendingIntent)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val TAG = "AudioStreamService"
        const val PORT = 45679
        const val CHANNEL_ID = "audio_mirror_stream"
        const val NOTIFICATION_ID = 7890

        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_DATA = "data"
        const val EXTRA_STATUS = "status"

        const val ACTION_STOP = "org.monora.uprotocol.client.android.action.AUDIO_STREAM_STOP"
        const val ACTION_STATUS = "org.monora.uprotocol.client.android.action.AUDIO_STREAM_STATUS"

        const val STATUS_WAITING = "waiting"
        const val STATUS_CONNECTED = "connected"
        const val STATUS_STOPPED = "stopped"
    }
}
