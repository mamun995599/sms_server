package com.example.sms_server

import android.app.*
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.telephony.SmsManager
import android.util.Log
import androidx.core.app.NotificationCompat
import org.java_websocket.server.WebSocketServer
import org.java_websocket.handshake.ClientHandshake
import org.java_websocket.WebSocket
import java.net.InetSocketAddress
import org.json.JSONObject

class WebSocketService : Service() {

    private lateinit var server: MyWebSocketServer

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForegroundServiceNotification()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val port = intent?.getIntExtra("port", 8070) ?: 8070
        server = MyWebSocketServer(InetSocketAddress(port))
        server.start()
        Log.d("WebSocketService", "WebSocket server started on port $port")
        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        server.stop()
        Log.d("WebSocketService", "WebSocket server stopped")
    }

    private fun startForegroundServiceNotification() {
        val channelId = "sms_server_channel"
        val channelName = "SMS Server"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val chan = NotificationChannel(
                channelId, channelName, NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(chan)
        }

        val notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("📡 SMS Server is running")
            .setContentText("Waiting for messages via WebSocket")
            .setSmallIcon(android.R.drawable.stat_notify_sync) // system icon
            .build()

        startForeground(1, notification)
    }

    inner class MyWebSocketServer(address: InetSocketAddress) : WebSocketServer(address) {

        override fun onOpen(conn: WebSocket, handshake: ClientHandshake?) {
            conn.send("✅ Connected to SMS Server")
        }

        override fun onMessage(conn: WebSocket, message: String) {
            Log.d("WebSocketServer", "Received: $message")
            try {
                val json = JSONObject(message)
                val phone = json.getString("phone")
                val msg = json.getString("message")
                sendSms(phone, msg)
                conn.send("✅ SMS sent to $phone")
            } catch (e: Exception) {
                conn.send("❌ Error: ${e.message}")
            }
        }

        override fun onClose(conn: WebSocket, code: Int, reason: String?, remote: Boolean) {
            Log.d("WebSocketServer", "Connection closed: $reason")
        }

        override fun onError(conn: WebSocket?, ex: Exception?) {
            Log.e("WebSocketServer", "Error: ${ex?.message}")
        }

        override fun onStart() {
            Log.d("WebSocketServer", "Server started")
        }
    }

    private fun sendSms(phone: String, message: String) {
        val smsManager = SmsManager.getDefault()
        val parts = smsManager.divideMessage(message)
        smsManager.sendMultipartTextMessage(phone, null, parts, null, null)
        Log.d("WebSocketService", "SMS sent to $phone")
    }
}
