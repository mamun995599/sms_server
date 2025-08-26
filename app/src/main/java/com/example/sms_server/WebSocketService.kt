package com.example.sms_server

import android.app.*
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.telephony.SmsManager
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import org.java_websocket.server.WebSocketServer
import org.java_websocket.handshake.ClientHandshake
import org.java_websocket.WebSocket
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.nio.charset.StandardCharsets
import java.net.URLDecoder
import java.text.SimpleDateFormat
import java.util.*
import android.net.wifi.WifiManager
import java.lang.reflect.Method
import java.net.HttpURLConnection
import java.net.URL

class WebSocketService : Service() {
    private var webSocketServer: MyWebSocketServer? = null
    private var httpApiServer: ServerSocket? = null
    private var httpApiServerThread: Thread? = null
    private var httpWebServer: ServerSocket? = null
    private var httpWebServerThread: Thread? = null

    private val activeConnections = ConcurrentHashMap<String, WebSocket>()
    private var wakeLock: PowerManager.WakeLock? = null
    private var scheduledFuture: ScheduledFuture<*>? = null
    private var watchdogFuture: ScheduledFuture<*>? = null
    private val executor = Executors.newSingleThreadScheduledExecutor()
    private val watchdogExecutor = Executors.newSingleThreadScheduledExecutor()

    private var webSocketPort = 8070
    private var httpApiPort = 8071
    private var httpWebPort = 8072

    private var lastNetworkChangeTime = 0L
    private var lastHeartbeatTime = 0L
    private val requestLogs = mutableListOf<String>()

    private var shouldStopHttpApiServer = false
    private var shouldStopHttpWebServer = false

    // Track server health
    private var lastHttpApiActivity = 0L
    private var lastHttpWebActivity = 0L
    private var lastWebSocketActivity = 0L

    // Notification management
    private val NOTIFICATION_ID = 1
    private val CHANNEL_ID = "sms_server_channel"

    companion object {
        var instance: WebSocketService? = null
            private set
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, createNotification("Starting services..."))
        acquireWakeLock()
        registerNetworkCallback()
        startHeartbeat()
        startWatchdog()
        updateNotification() // Update with initial state
        Log.d("WebSocketService", "Service created")
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action

        when (action) {
            "START_WEBSOCKET" -> {
                webSocketPort = intent?.getIntExtra("port", 8070) ?: 8070
                startWebSocketServer()
            }
            "STOP_WEBSOCKET" -> {
                stopWebSocketServer()
            }
            "START_HTTP_API" -> {
                httpApiPort = intent?.getIntExtra("port", 8071) ?: 8071
                startHttpApiServer()
            }
            "STOP_HTTP_API" -> {
                stopHttpApiServer()
            }
            "START_HTTP_WEB" -> {
                httpWebPort = intent?.getIntExtra("port", 8072) ?: 8072
                startHttpWebServer()
            }
            "STOP_HTTP_WEB" -> {
                stopHttpWebServer()
            }
        }

        // If no services are running, stop the service
        if (webSocketServer == null && httpApiServer == null && httpWebServer == null) {
            stopSelf()
        } else {
            updateNotification() // Update notification when services change
        }

        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()

        // Update notification to show services are stopping
        updateNotification("Stopping services...")

        // Stop all servers
        stopWebSocketServer()
        stopHttpApiServer()
        stopHttpWebServer()

        // Release resources
        instance = null
        releaseWakeLock()
        unregisterNetworkCallback()
        stopHeartbeat()
        stopWatchdog()

        // Shutdown executors
        executor.shutdown()
        watchdogExecutor.shutdown()

        // Force garbage collection to help release resources
        System.gc()

        Log.d("WebSocketService", "Service destroyed")
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val serviceChannel = NotificationChannel(
                CHANNEL_ID,
                "SMS Server",
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(serviceChannel)
        }
    }

    private fun createNotification(status: String? = null): Notification {
        val ipAddress = getLocalIpAddress()
        val contentText = buildString {
            if (status != null) {
                append(status)
            } else {
                if (webSocketServer == null && httpApiServer == null && httpWebServer == null) {
                    append("No services running")
                } else {
                    append("Services running")
                }
            }
            append("\n")
            if (webSocketServer != null) append("WebSocket: ws://$ipAddress:$webSocketPort\n")
            if (httpApiServer != null) append("HTTP API: http://$ipAddress:$httpApiPort\n")
            if (httpWebServer != null) append("HTTP Web: http://$ipAddress:$httpWebPort")
        }

        Log.d("WebSocketService", "Creating notification: $contentText")

        val bigTextStyle = NotificationCompat.BigTextStyle()
            .bigText(contentText)
            .setBigContentTitle("📡 SMS Server")

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("📡 SMS Server")
            .setContentText(contentText)
            .setStyle(bigTextStyle)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun updateNotification(status: String? = null) {
        // Run on main thread to ensure UI updates work correctly
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            try {
                val notification = createNotification(status)
                val notificationManager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
                notificationManager.notify(NOTIFICATION_ID, notification)
                Log.d("WebSocketService", "Notification updated")
            } catch (e: Exception) {
                Log.e("WebSocketService", "Error updating notification", e)
            }
        }
    }

    private fun startWebSocketServer() {
        try {
            if (!isPortAvailable(webSocketPort)) {
                showToast("Port $webSocketPort is already in use by another service")
                return
            }

            webSocketServer = MyWebSocketServer(InetSocketAddress(webSocketPort))
            webSocketServer?.start()
            lastWebSocketActivity = System.currentTimeMillis()

            // Save service state
            updateServiceState("websocket", true, webSocketPort)

            Log.d("WebSocketService", "WebSocket server started successfully on port $webSocketPort")
            updateNotification()
        } catch (e: Exception) {
            Log.e("WebSocketService", "Failed to start WebSocket server", e)
            showToast("Failed to start WebSocket server: ${e.message}")
        }
    }

    private fun stopWebSocketServer() {
        try {
            webSocketServer?.let {
                try {
                    it.stop(1000) // Add timeout parameter
                } catch (e: Exception) {
                    Log.e("WebSocketService", "Error stopping WebSocket server", e)
                }
                webSocketServer = null
            }

            // Save service state
            updateServiceState("websocket", false)

            Log.d("WebSocketService", "WebSocket server stopped")
            updateNotification()
        } catch (e: Exception) {
            Log.e("WebSocketService", "Error stopping WebSocket server", e)
        }
    }

    private fun startHttpApiServer() {
        try {
            if (!isPortAvailable(httpApiPort)) {
                showToast("Port $httpApiPort is already in use by another service")
                return
            }

            shouldStopHttpApiServer = false
            httpApiServer = ServerSocket()
            httpApiServer?.reuseAddress = true
            httpApiServer?.bind(InetSocketAddress(httpApiPort))
            httpApiServer?.soTimeout = 5000

            httpApiServerThread = Thread {
                while (!shouldStopHttpApiServer && !Thread.currentThread().isInterrupted) {
                    try {
                        val client = httpApiServer?.accept()
                        if (client != null) {
                            lastHttpApiActivity = System.currentTimeMillis()
                            Thread {
                                try {
                                    handleHttpApiRequest(client)
                                } catch (e: Exception) {
                                    Log.e("WebSocketService", "Error handling HTTP API request", e)
                                } finally {
                                    try {
                                        client.close()
                                    } catch (e: Exception) {
                                        // Ignore
                                    }
                                }
                            }.start()
                        }
                    } catch (e: SocketTimeoutException) {
                        if (!shouldStopHttpApiServer) {
                            // Check if we need to restart the server due to inactivity
                            val now = System.currentTimeMillis()
                            if (now - lastHttpApiActivity > 300000) { // 5 minutes
                                Log.w("WebSocketService", "HTTP API server inactive for too long, restarting...")
                                shouldStopHttpApiServer = true
                                return@Thread
                            }
                        }
                    } catch (e: Exception) {
                        if (!shouldStopHttpApiServer && !Thread.currentThread().isInterrupted) {
                            Log.e("WebSocketService", "HTTP API server error", e)
                            // Sleep for a while before retrying to avoid rapid error loops
                            try {
                                Thread.sleep(5000)
                            } catch (ie: InterruptedException) {
                                Thread.currentThread().interrupt()
                            }
                        }
                    }
                }
                Log.d("WebSocketService", "HTTP API server thread stopped")
            }
            httpApiServerThread?.start()
            lastHttpApiActivity = System.currentTimeMillis()

            // Save service state
            updateServiceState("http_api", true, httpApiPort)

            Log.d("WebSocketService", "HTTP API server started on port $httpApiPort")
            updateNotification()
        } catch (e: Exception) {
            Log.e("WebSocketService", "Failed to start HTTP API server", e)
            showToast("Failed to start HTTP API server: ${e.message}")
        }
    }

    private fun stopHttpApiServer() {
        try {
            shouldStopHttpApiServer = true
            httpApiServer?.close()
            httpApiServerThread?.interrupt()
            if (httpApiServerThread != null) {
                httpApiServerThread?.join(1000)
            }
            httpApiServer = null
            httpApiServerThread = null

            // Save service state
            updateServiceState("http_api", false)

            Log.d("WebSocketService", "HTTP API server stopped")
            updateNotification()
        } catch (e: Exception) {
            Log.e("WebSocketService", "Error stopping HTTP API server", e)
        }
    }

    private fun startHttpWebServer() {
        try {
            if (!isPortAvailable(httpWebPort)) {
                showToast("Port $httpWebPort is already in use by another service")
                return
            }

            shouldStopHttpWebServer = false
            httpWebServer = ServerSocket()
            httpWebServer?.reuseAddress = true
            httpWebServer?.bind(InetSocketAddress(httpWebPort))
            httpWebServer?.soTimeout = 5000

            httpWebServerThread = Thread {
                while (!shouldStopHttpWebServer && !Thread.currentThread().isInterrupted) {
                    try {
                        val client = httpWebServer?.accept()
                        if (client != null) {
                            lastHttpWebActivity = System.currentTimeMillis()
                            Thread {
                                try {
                                    handleHttpWebRequest(client)
                                } catch (e: Exception) {
                                    Log.e("WebSocketService", "Error handling HTTP Web request", e)
                                } finally {
                                    try {
                                        client.close()
                                    } catch (e: Exception) {
                                        // Ignore
                                    }
                                }
                            }.start()
                        }
                    } catch (e: SocketTimeoutException) {
                        if (!shouldStopHttpWebServer) {
                            // Check if we need to restart the server due to inactivity
                            val now = System.currentTimeMillis()
                            if (now - lastHttpWebActivity > 300000) { // 5 minutes
                                Log.w("WebSocketService", "HTTP Web server inactive for too long, restarting...")
                                shouldStopHttpWebServer = true
                                return@Thread
                            }
                        }
                    } catch (e: Exception) {
                        if (!shouldStopHttpWebServer && !Thread.currentThread().isInterrupted) {
                            Log.e("WebSocketService", "HTTP Web server error", e)
                            // Sleep for a while before retrying to avoid rapid error loops
                            try {
                                Thread.sleep(5000)
                            } catch (ie: InterruptedException) {
                                Thread.currentThread().interrupt()
                            }
                        }
                    }
                }
                Log.d("WebSocketService", "HTTP Web server thread stopped")
            }
            httpWebServerThread?.start()
            lastHttpWebActivity = System.currentTimeMillis()

            // Save service state
            updateServiceState("http_web", true, httpWebPort)

            Log.d("WebSocketService", "HTTP Web server started on port $httpWebPort")
            updateNotification()
        } catch (e: Exception) {
            Log.e("WebSocketService", "Failed to start HTTP Web server", e)
            showToast("Failed to start HTTP Web server: ${e.message}")
        }
    }

    private fun stopHttpWebServer() {
        try {
            shouldStopHttpWebServer = true
            httpWebServer?.close()
            httpWebServerThread?.interrupt()
            if (httpWebServerThread != null) {
                httpWebServerThread?.join(1000)
            }
            httpWebServer = null
            httpWebServerThread = null

            // Save service state
            updateServiceState("http_web", false)

            Log.d("WebSocketService", "HTTP Web server stopped")
            updateNotification()
        } catch (e: Exception) {
            Log.e("WebSocketService", "Error stopping HTTP Web server", e)
        }
    }

    private fun startWatchdog() {
        watchdogFuture = watchdogExecutor.scheduleAtFixedRate({
            try {
                val now = System.currentTimeMillis()

                // Check WebSocket server
                if (webSocketServer != null) {
                    if (now - lastWebSocketActivity > 300000) { // 5 minutes
                        Log.w("WebSocketService", "WebSocket server inactive for too long, restarting...")
                        stopWebSocketServer()
                        startWebSocketServer()
                    }
                }

                // Check HTTP API server
                if (httpApiServer != null) {
                    if (now - lastHttpApiActivity > 300000) { // 5 minutes
                        Log.w("WebSocketService", "HTTP API server inactive for too long, restarting...")
                        stopHttpApiServer()
                        startHttpApiServer()
                    }

                    // Additional check: try to connect to the server
                    if (!isServerResponding("http", httpApiPort)) {
                        Log.w("WebSocketService", "HTTP API server not responding, restarting...")
                        stopHttpApiServer()
                        startHttpApiServer()
                    }
                }

                // Check HTTP Web server
                if (httpWebServer != null) {
                    if (now - lastHttpWebActivity > 300000) { // 5 minutes
                        Log.w("WebSocketService", "HTTP Web server inactive for too long, restarting...")
                        stopHttpWebServer()
                        startHttpWebServer()
                    }

                    // Additional check: try to connect to the server
                    if (!isServerResponding("http", httpWebPort)) {
                        Log.w("WebSocketService", "HTTP Web server not responding, restarting...")
                        stopHttpWebServer()
                        startHttpWebServer()
                    }
                }
            } catch (e: Exception) {
                Log.e("WebSocketService", "Watchdog error", e)
            }
        }, 2, 2, TimeUnit.MINUTES) // Check every 2 minutes
    }

    private fun stopWatchdog() {
        watchdogFuture?.cancel(false)
    }

    private fun isServerResponding(protocol: String, port: Int): Boolean {
        return try {
            val url = URL("$protocol://127.0.0.1:$port")
            val connection = url.openConnection() as HttpURLConnection
            connection.requestMethod = "GET"
            connection.connectTimeout = 5000
            connection.readTimeout = 5000
            connection.connect()
            connection.responseCode == 200
        } catch (e: Exception) {
            false
        }
    }

    private fun isPortAvailable(port: Int): Boolean {
        return try {
            val socket = ServerSocket()
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(port))
            socket.close()
            true
        } catch (e: Exception) {
            false
        }
    }

    private fun showToast(message: String) {
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        handler.post {
            Toast.makeText(this@WebSocketService, message, Toast.LENGTH_LONG).show()
        }
    }

    private fun handleHttpApiRequest(client: Socket) {
        try {
            client.soTimeout = 10000
            val input = client.getInputStream().bufferedReader()
            val output = client.getOutputStream()
            val requestLine = input.readLine()
            Log.d("WebSocketService", "HTTP API request: $requestLine")

            // Log the request
            val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
            val clientAddress = client.remoteSocketAddress.toString()
            val logEntry = "[$timestamp] HTTP API - $clientAddress - $requestLine"
            synchronized(requestLogs) {
                requestLogs.add(logEntry)
                if (requestLogs.size > 100) {
                    requestLogs.removeAt(0)
                }
                sendLogUpdateToClients(logEntry)
            }

            var method = ""
            var path = ""
            var query = ""
            if (requestLine != null) {
                val parts = requestLine.split(" ")
                if (parts.size >= 2) {
                    method = parts[0]
                    val fullPath = parts[1]
                    val pathAndQuery = fullPath.split("?")
                    path = pathAndQuery[0]
                    if (pathAndQuery.size > 1) {
                        query = pathAndQuery[1]
                    }
                }
            }

            // Read headers
            var line: String?
            val headers = mutableMapOf<String, String>()
            while (input.readLine().also { line = it } != null && line?.isNotEmpty() == true) {
                val headerParts = line!!.split(": ", limit = 2)
                if (headerParts.size == 2) {
                    headers[headerParts[0]] = headerParts[1]
                }
            }

            // Read body for POST requests
            var body = ""
            if (method == "POST") {
                val contentLength = headers["Content-Length"]?.toIntOrNull() ?: 0
                if (contentLength > 0) {
                    val buffer = CharArray(contentLength)
                    input.read(buffer, 0, contentLength)
                    body = String(buffer)
                }
            }

            var responseCode = 200
            var responseMessage = "OK"
            var responseBody = ""

            // Handle API endpoint
            if (path == "/api/sms") {
                var phone = ""
                var message = ""
                if (method == "GET") {
                    // Parse query parameters
                    val queryParams = query.split("&")
                    for (param in queryParams) {
                        val keyValue = param.split("=", limit = 2)
                        if (keyValue.size == 2) {
                            val key = URLDecoder.decode(keyValue[0], "UTF-8")
                            val value = URLDecoder.decode(keyValue[1], "UTF-8")
                            when (key) {
                                "phone" -> phone = value
                                "message" -> message = value
                            }
                        }
                    }
                } else if (method == "POST") {
                    // Parse JSON body
                    try {
                        val json = JSONObject(body)
                        phone = json.getString("phone")
                        message = json.getString("message")
                    } catch (e: Exception) {
                        responseCode = 400
                        responseMessage = "Bad Request"
                        responseBody = """{"status": "error", "message": "Invalid JSON format"}"""
                    }
                }
                if (phone.isNotEmpty() && message.isNotEmpty()) {
                    try {
                        sendSms(phone, message)
                        responseBody = """{"status": "success", "message": "SMS sent to $phone"}"""
                    } catch (e: Exception) {
                        responseCode = 500
                        responseMessage = "Internal Server Error"
                        responseBody = """{"status": "error", "message": "Failed to send SMS: ${e.message}"}"""
                    }
                } else {
                    responseCode = 400
                    responseMessage = "Bad Request"
                    responseBody = """{"status": "error", "message": "Missing phone or message parameter"}"""
                }
            } else {
                responseCode = 404
                responseMessage = "Not Found"
                responseBody = """{"status": "error", "message": "Endpoint not found"}"""
            }

            val response = "HTTP/1.1 $responseCode $responseMessage\r\n" +
                    "Content-Type: application/json\r\n" +
                    "Content-Length: ${responseBody.toByteArray(StandardCharsets.UTF_8).size}\r\n" +
                    "Connection: close\r\n" +
                    "\r\n" +
                    responseBody
            val responseBytes = response.toByteArray(StandardCharsets.UTF_8)
            output.write(responseBytes)
            output.flush()
            client.close()
        } catch (e: Exception) {
            Log.e("WebSocketService", "Error handling HTTP API request", e)
        } finally {
            try {
                client.close()
            } catch (e: Exception) {
                // Ignore
            }
        }
    }

    private fun handleHttpWebRequest(client: Socket) {
        try {
            client.soTimeout = 10000
            val input = client.getInputStream().bufferedReader()
            val output = client.getOutputStream()
            val requestLine = input.readLine()
            Log.d("WebSocketService", "HTTP Web request: $requestLine")

            // Log the request
            val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
            val clientAddress = client.remoteSocketAddress.toString()
            val logEntry = "[$timestamp] HTTP Web - $clientAddress - $requestLine"
            synchronized(requestLogs) {
                requestLogs.add(logEntry)
                if (requestLogs.size > 100) {
                    requestLogs.removeAt(0)
                }
                sendLogUpdateToClients(logEntry)
            }

            var line: String?
            while (input.readLine().also { line = it } != null && line?.isNotEmpty() == true) {
                // Skip headers
            }

            val ipAddress = getLocalIpAddress()
            // Get request logs as HTML
            val logsHtml = synchronized(requestLogs) {
                requestLogs.joinToString("<br>") { it.replace("\n", "<br>") }
            }
            val htmlContent = """
                <!DOCTYPE html>
                <html>
                <head>
                    <meta charset="UTF-8">
                    <title>SMS Server</title>
                    <style>
                        body { font-family: Arial, sans-serif; margin: 20px; background-color: #f5f5f5; }
                        .container { max-width: 600px; margin: 0 auto; background-color: white; padding: 20px; border-radius: 8px; box-shadow: 0 2px 10px rgba(0,0,0,0.1); }
                        h1 { color: #333; text-align: center; }
                        .status { padding: 15px; background-color: #e3f2fd; border-radius: 5px; margin-bottom: 20px; text-align: center; }
                        .form-group { margin-bottom: 15px; }
                        label { display: block; margin-bottom: 5px; font-weight: bold; color: #555; }
                        input[type="text"], textarea { width: 100%; padding: 10px; border: 1px solid #ddd; border-radius: 4px; box-sizing: border-box; font-size: 16px; }
                        textarea { height: 100px; resize: vertical; }
                        button { background-color: #4CAF50; color: white; padding: 12px 20px; border: none; border-radius: 4px; cursor: pointer; font-size: 16px; width: 100%; }
                        button:hover { background-color: #45a049; }
                        button:disabled { background-color: #cccccc; cursor: not-allowed; }
                        .result { margin-top: 20px; padding: 10px; border-radius: 4px; display: none; }
                        .success { background-color: #dff0d8; color: #3c763d; border: 1px solid #d6e9c6; }
                        .error { background-color: #f2dede; color: #a94442; border: 1px solid #ebccd1; }
                        .info { background-color: #d9edf7; color: #31708f; border: 1px solid #bce8f1; }
                        .heartbeat { margin-top: 20px; padding: 10px; background-color: #f8f9fa; border-radius: 4px; text-align: center; font-size: 14px; }
                        .console { margin-top: 20px; padding: 10px; background-color: #f8f9fa; border-radius: 4px; border: 1px solid #ddd; }
                        .console h3 { margin-top: 0; color: #333; }
                        .console-log { height: 200px; overflow-y: auto; background-color: #263238; color: #eeffff; padding: 10px; border-radius: 4px; font-family: monospace; font-size: 12px; white-space: pre-wrap; }
                        .tabs { display: flex; margin-bottom: 15px; }
                        .tab { flex: 1; padding: 10px; text-align: center; background-color: #e0e0e0; cursor: pointer; border-radius: 4px 4px 0 0; }
                        .tab.active { background-color: #4CAF50; color: white; }
                        .tab-content { display: none; }
                        .tab-content.active { display: block; }
                        .log-entry { margin-bottom: 5px; }
                        .log-entry.new { animation: highlight 2s; }
                        @keyframes highlight {
                            0% { background-color: #546e7a; }
                            100% { background-color: transparent; }
                        }
                        .log-type { font-weight: bold; }
                        .log-type-ws { color: #64b5f6; }
                        .log-type-api { color: #81c784; }
                        .log-type-web { color: #ffb74d; }
                    </style>
                </head>
                <body>
                    <div class="container">
                        <h1>📡 SMS Server</h1>
                        
                        <div class="tabs">
                            <div class="tab active" onclick="switchTab('sms-tab')">Send SMS</div>
                            <div class="tab" onclick="switchTab('console-tab')">Console</div>
                        </div>
                        
                        <div id="sms-tab" class="tab-content active">
                            <div class="status" id="connectionStatus">
                                <span id="statusText">Connecting to WebSocket...</span>
                            </div>
                            
                            <form id="smsForm">
                                <div class="form-group">
                                    <label for="phone">Phone Number:</label>
                                    <input type="text" id="phone" name="phone" placeholder="Enter phone number" required>
                                </div>
                                
                                <div class="form-group">
                                    <label for="message">Message:</label>
                                    <textarea id="message" name="message" placeholder="Enter your message" required></textarea>
                                </div>
                                
                                <button type="submit" id="sendBtn">Send SMS</button>
                            </form>
                            
                            <div id="result" class="result"></div>
                            
                            <div class="heartbeat" id="heartbeat">
                                Heartbeat: <span id="heartbeatStatus">Checking...</span>
                            </div>
                        </div>
                        
                        <div id="console-tab" class="tab-content">
                            <div class="console">
                                <h3>Request Logs (Real-time)</h3>
                                <div class="console-log" id="consoleLog">
                                    $logsHtml
                                </div>
                            </div>
                        </div>
                    </div>
                    
                    <script>
                        const ws = new WebSocket("ws://${ipAddress}:${webSocketPort}");
                        const statusText = document.getElementById('statusText');
                        const connectionStatus = document.getElementById('connectionStatus');
                        const smsForm = document.getElementById('smsForm');
                        const sendBtn = document.getElementById('sendBtn');
                        const resultDiv = document.getElementById('result');
                        const heartbeatStatus = document.getElementById('heartbeatStatus');
                        const consoleLog = document.getElementById('consoleLog');
                        
                        ws.onopen = function(event) {
                            statusText.textContent = "✅ Connected to SMS Server";
                            connectionStatus.className = "status success";
                            sendBtn.disabled = false;
                            
                            // Request initial logs
                            ws.send("get_logs");
                        };
                        
                        ws.onclose = function(event) {
                            statusText.textContent = "❌ Disconnected from server";
                            connectionStatus.className = "status error";
                            sendBtn.disabled = true;
                        };
                        
                        ws.onerror = function(error) {
                            statusText.textContent = "❌ Error: " + error.message;
                            connectionStatus.className = "status error";
                            sendBtn.disabled = true;
                        };
                        
                        smsForm.addEventListener('submit', function(event) {
                            event.preventDefault();
                            
                            const phone = document.getElementById('phone').value;
                            const message = document.getElementById('message').value;
                            
                            if (!phone || !message) {
                                showResult("Please fill in all fields", "error");
                                return;
                            }
                            
                            sendBtn.disabled = true;
                            sendBtn.textContent = "Sending...";
                            
                            const data = {
                                phone: phone,
                                message: message
                            };
                            
                            ws.send(JSON.stringify(data));
                        });
                        
                        ws.onmessage = function(event) {
                            const response = event.data;
                            
                            // Check if this is a log update
                            if (response.startsWith("log_update:")) {
                                const logEntry = response.substring(11); // Remove "log_update:" prefix
                                addLogEntry(logEntry);
                                return;
                            }
                            
                            // Check if this is initial logs
                            if (response.startsWith("initial_logs:")) {
                                const logs = response.substring(13); // Remove "initial_logs:" prefix
                                consoleLog.innerHTML = logs;
                                return;
                            }
                            
                            // Handle regular responses
                            if (response.startsWith("✅")) {
                                showResult(response, "success");
                                document.getElementById('message').value = '';
                            } else {
                                showResult(response, "error");
                            }
                            
                            sendBtn.disabled = false;
                            sendBtn.textContent = "Send SMS";
                        };
                        
                        function showResult(message, type) {
                            resultDiv.textContent = message;
                            resultDiv.className = "result " + type;
                            resultDiv.style.display = "block";
                            
                            // Hide result after 5 seconds
                            setTimeout(() => {
                                resultDiv.style.display = "none";
                            }, 5000);
                        }
                        
                        // Heartbeat check
                        let heartbeatInterval = setInterval(() => {
                            if (ws.readyState === WebSocket.OPEN) {
                                ws.send("heartbeat");
                                heartbeatStatus.textContent = "✅ Running";
                                heartbeatStatus.style.color = "#3c763d";
                            } else {
                                heartbeatStatus.textContent = "❌ Not running";
                                heartbeatStatus.style.color = "#a94442";
                            }
                        }, 30000); // Check every 30 seconds
                        
                        function switchTab(tabId) {
                            // Hide all tab contents
                            const tabContents = document.querySelectorAll('.tab-content');
                            tabContents.forEach(content => {
                                content.classList.remove('active');
                            });
                            
                            // Remove active class from all tabs
                            const tabs = document.querySelectorAll('.tab');
                            tabs.forEach(tab => {
                                tab.classList.remove('active');
                            });
                            
                            // Show selected tab content
                            document.getElementById(tabId).classList.add('active');
                            
                            // Add active class to clicked tab
                            event.target.classList.add('active');
                        }
                        
                        function addLogEntry(logEntry) {
                            const logDiv = document.createElement('div');
                            logDiv.className = 'log-entry new';
                            
                            // Apply color coding based on log type
                            if (logEntry.includes("WebSocket")) {
                                logDiv.innerHTML = logEntry.replace("WebSocket", '<span class="log-type log-type-ws">WebSocket</span>');
                            } else if (logEntry.includes("HTTP API")) {
                                logDiv.innerHTML = logEntry.replace("HTTP API", '<span class="log-type log-type-api">HTTP API</span>');
                            } else if (logEntry.includes("HTTP Web")) {
                                logDiv.innerHTML = logEntry.replace("HTTP Web", '<span class="log-type log-type-web">HTTP Web</span>');
                            } else {
                                logDiv.textContent = logEntry;
                            }
                            
                            consoleLog.appendChild(logDiv);
                            
                            // Auto-scroll to bottom
                            consoleLog.scrollTop = consoleLog.scrollHeight;
                            
                            // Remove the highlight class after animation completes
                            setTimeout(() => {
                                logDiv.classList.remove('new');
                            }, 2000);
                        }
                    </script>
                </body>
                </html>
            """.trimIndent()
            val htmlBytes = htmlContent.toByteArray(StandardCharsets.UTF_8)
            val response = "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: text/html\r\n" +
                    "Content-Length: ${htmlBytes.size}\r\n" +
                    "Connection: close\r\n" +
                    "\r\n" +
                    htmlContent
            val responseBytes = response.toByteArray(StandardCharsets.UTF_8)
            output.write(responseBytes)
            output.flush()
            client.close()
        } catch (e: Exception) {
            Log.e("WebSocketService", "Error handling HTTP Web request", e)
        } finally {
            try {
                client.close()
            } catch (e: Exception) {
                // Ignore
            }
        }
    }

    private fun getLocalIpAddress(): String {
        return try {
            val wm = applicationContext.getSystemService(WIFI_SERVICE) as? WifiManager
            if (wm != null) {
                android.text.format.Formatter.formatIpAddress(wm.connectionInfo?.ipAddress ?: 0)
            } else {
                "127.0.0.1"
            }
        } catch (e: Exception) {
            "127.0.0.1"
        }
    }

    private fun acquireWakeLock() {
        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SmsServer::WebSocketWakeLock")
        wakeLock?.acquire()
        Log.d("WebSocketService", "Wake lock acquired")
    }

    private fun releaseWakeLock() {
        wakeLock?.let {
            if (it.isHeld) {
                it.release()
                Log.d("WebSocketService", "Wake lock released")
            }
        }
    }

    private fun registerNetworkCallback() {
        val connectivityManager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val networkRequest = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            connectivityManager.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    super.onAvailable(network)
                    val now = System.currentTimeMillis()
                    if (now - lastNetworkChangeTime > 5000) {
                        lastNetworkChangeTime = now
                        Log.d("WebSocketService", "Network available, restarting servers if needed")
                        restartServersIfNeeded()
                    }
                }
            })
        } else {
            val filter = IntentFilter(ConnectivityManager.CONNECTIVITY_ACTION)
            registerReceiver(object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    val now = System.currentTimeMillis()
                    if (now - lastNetworkChangeTime > 5000) {
                        lastNetworkChangeTime = now
                        Log.d("WebSocketService", "Network state changed, restarting servers if needed")
                        restartServersIfNeeded()
                    }
                }
            }, filter)
        }
    }

    private fun unregisterNetworkCallback() {
        // Unregister any registered receivers or callbacks here
    }

    private fun restartServersIfNeeded() {
        var needsRestart = false

        if (webSocketServer != null) {
            try {
                webSocketServer?.stop(1000)
                needsRestart = true
            } catch (e: Exception) {
                Log.e("WebSocketService", "Error stopping WebSocket server", e)
            }
        }

        if (httpApiServer != null) {
            stopHttpApiServer()
            needsRestart = true
        }

        if (httpWebServer != null) {
            stopHttpWebServer()
            needsRestart = true
        }

        if (needsRestart) {
            // Add a small delay to ensure ports are released
            Thread.sleep(500) // 500ms delay

            // Restart servers that were running
            if (webSocketServer != null) {
                startWebSocketServer()
            }

            if (httpApiServer != null) {
                startHttpApiServer()
            }

            if (httpWebServer != null) {
                startHttpWebServer()
            }

            Log.d("WebSocketService", "Servers restarted successfully")
        }
    }

    private fun startHeartbeat() {
        scheduledFuture = executor.scheduleAtFixedRate({
            try {
                lastHeartbeatTime = System.currentTimeMillis()
                if (webSocketServer == null && httpApiServer == null && httpWebServer == null) {
                    Log.w("WebSocketService", "Heartbeat: No servers are running")
                } else {
                    Log.d("WebSocketService", "Heartbeat: Servers are running")
                }
            } catch (e: Exception) {
                Log.e("WebSocketService", "Heartbeat error", e)
            }
        }, 1, 1, TimeUnit.MINUTES) // Check every minute
    }

    private fun stopHeartbeat() {
        scheduledFuture?.cancel(false)
    }

    private fun sendLogUpdateToClients(logEntry: String) {
        try {
            val message = "log_update:$logEntry"
            for (conn in activeConnections.values) {
                if (conn.isOpen) {
                    conn.send(message)
                }
            }
        } catch (e: Exception) {
            Log.e("WebSocketService", "Error sending log update to clients", e)
        }
    }

    private fun updateServiceState(serviceType: String, isRunning: Boolean, port: Int = 0) {
        val prefs = getSharedPreferences("sms_server_prefs", Context.MODE_PRIVATE)
        val editor = prefs.edit()

        when (serviceType) {
            "websocket" -> {
                editor.putBoolean("websocket_running", isRunning)
                if (isRunning) editor.putInt("websocket_port", port)
            }
            "http_api" -> {
                editor.putBoolean("http_api_running", isRunning)
                if (isRunning) editor.putInt("http_api_port", port)
            }
            "http_web" -> {
                editor.putBoolean("http_web_running", isRunning)
                if (isRunning) editor.putInt("http_web_port", port)
            }
        }

        editor.apply()
    }

    private fun logWebSocketEvent(eventType: String, clientAddress: String, details: String = "") {
        val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
        val logEntry = "[$timestamp] WebSocket $eventType - $clientAddress $details"
        synchronized(requestLogs) {
            requestLogs.add(logEntry)
            if (requestLogs.size > 100) {
                requestLogs.removeAt(0)
            }
            sendLogUpdateToClients(logEntry)
        }
    }

    inner class MyWebSocketServer(address: InetSocketAddress) : WebSocketServer(address) {
        override fun onOpen(conn: WebSocket, handshake: ClientHandshake?) {
            try {
                val connectionId = "${conn.remoteSocketAddress.address.hostAddress}:${conn.remoteSocketAddress.port}"
                activeConnections[connectionId] = conn
                lastWebSocketActivity = System.currentTimeMillis()
                // Log WebSocket connection open
                logWebSocketEvent("CONNECT", connectionId)
                Log.d("WebSocketServer", "New connection from: $connectionId")
                conn.send("✅ Connected to SMS Server")
            } catch (e: Exception) {
                Log.e("WebSocketServer", "Error adding connection", e)
            }
        }

        override fun onMessage(conn: WebSocket, message: String) {
            try {
                val connectionId = "${conn.remoteSocketAddress.address.hostAddress}:${conn.remoteSocketAddress.port}"
                lastWebSocketActivity = System.currentTimeMillis()
                // Don't log heartbeat messages or log requests to avoid clutter
                if (message != "heartbeat" && message != "get_logs") {
                    // Log WebSocket message
                    logWebSocketEvent("MESSAGE", connectionId, "- $message")
                }
                Log.d("WebSocketServer", "Received message: $message")
                // Handle heartbeat messages
                if (message == "heartbeat") {
                    conn.send("heartbeat_response")
                    return
                }
                // Handle log request
                if (message == "get_logs") {
                    val logsHtml = synchronized(requestLogs) {
                        requestLogs.joinToString("<br>") { it.replace("\n", "<br>") }
                    }
                    conn.send("initial_logs:$logsHtml")
                    return
                }
                try {
                    val json = JSONObject(message)
                    val phone = json.getString("phone")
                    val msg = json.getString("message")
                    sendSms(phone, msg)
                    conn.send("✅ SMS sent to $phone")
                } catch (e: Exception) {
                    conn.send("❌ Error: ${e.message}")
                }
            } catch (e: Exception) {
                Log.e("WebSocketServer", "Error processing message", e)
            }
        }

        override fun onClose(conn: WebSocket, code: Int, reason: String?, remote: Boolean) {
            try {
                val connectionId = "${conn.remoteSocketAddress.address.hostAddress}:${conn.remoteSocketAddress.port}"
                activeConnections.remove(connectionId)
                lastWebSocketActivity = System.currentTimeMillis()
                // Log WebSocket connection close
                logWebSocketEvent("DISCONNECT", connectionId, "- Code: $code, Reason: ${reason ?: "Unknown"}")
                Log.d("WebSocketServer", "Connection closed: $reason (code: $code)")
            } catch (e: Exception) {
                Log.e("WebSocketServer", "Error removing connection", e)
            }
        }

        override fun onError(conn: WebSocket?, ex: Exception?) {
            when (ex) {
                is java.net.BindException -> {
                    Log.e("WebSocketServer", "Port already in use", ex)
                }
                is java.net.SocketException -> {
                    Log.e("WebSocketServer", "Network error", ex)
                }
                is java.lang.SecurityException -> {
                    Log.e("WebSocketServer", "Security/permission error", ex)
                }
                else -> {
                    Log.e("WebSocketServer", "Unknown error", ex)
                    if (ex != null) {
                        Log.e("WebSocketServer", "Exception: ${ex.javaClass.simpleName}")
                        Log.e("WebSocketServer", "Message: ${ex.message}")
                    } else {
                        Log.e("WebSocketServer", "Unknown error (exception is null)")
                    }
                }
            }
            // Log WebSocket error if connection is available
            conn?.let {
                try {
                    val connectionId = "${it.remoteSocketAddress.address.hostAddress}:${it.remoteSocketAddress.port}"
                    logWebSocketEvent("ERROR", connectionId, "- ${ex?.message ?: "Unknown error"}")
                } catch (e: Exception) {
                    // Ignore
                }
            }
        }

        override fun onStart() {
            try {
                // Set SO_REUSEADDR on the server socket
                val serverSocketField = WebSocketServer::class.java.getDeclaredField("server")
                serverSocketField.isAccessible = true
                val serverSocket = serverSocketField.get(this) as java.net.ServerSocket
                serverSocket.setOption(java.net.StandardSocketOptions.SO_REUSEADDR, true)

                // Also try to set SO_REUSEPORT if available (Android 8.0+)
                try {
                    val setReusePort: Method = serverSocket.javaClass.getMethod("setOption", java.net.StandardSocketOptions::class.java, Any::class.java)
                    val reusePort = java.net.StandardSocketOptions::class.java.getDeclaredField("SO_REUSEPORT").get(null) as java.net.SocketOption<Boolean>
                    setReusePort.invoke(serverSocket, reusePort, true)
                } catch (e: Exception) {
                    // SO_REUSEPORT not available, ignore
                }
            } catch (e: Exception) {
                Log.e("WebSocketServer", "Failed to set socket options", e)
            }
            Log.d("WebSocketServer", "Server started successfully on port: ${address.port}")
        }
    }

    private fun sendSms(phone: String, message: String) {
        val smsManager = SmsManager.getDefault()
        val parts = smsManager.divideMessage(message)
        smsManager.sendMultipartTextMessage(phone, null, parts, null, null)
        Log.d("WebSocketService", "SMS sent to $phone")
    }
}