package com.example.sms_server

import android.Manifest
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.format.Formatter
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {
    // WebSocket UI elements
    private lateinit var switchWebSocket: Switch
    private lateinit var editWebSocketPort: EditText
    private lateinit var textWebSocketStatus: TextView

    // HTTP API UI elements
    private lateinit var switchHttpApi: Switch
    private lateinit var editHttpApiPort: EditText
    private lateinit var textHttpApiStatus: TextView

    // HTTP Web UI elements
    private lateinit var switchHttpWeb: Switch
    private lateinit var editHttpWebPort: EditText
    private lateinit var textHttpWebStatus: TextView

    // Control buttons
    private lateinit var btnRestartAll: Button
    private lateinit var btnForceStop: Button

    // Other UI elements
    private lateinit var textBatteryStatus: TextView
    private lateinit var btnBatteryOpt: Button
    private lateinit var textHeartbeat: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        // Initialize WebSocket UI elements
        switchWebSocket = findViewById(R.id.switchWebSocket)
        editWebSocketPort = findViewById(R.id.editWebSocketPort)
        textWebSocketStatus = findViewById(R.id.textWebSocketStatus)

        // Initialize HTTP API UI elements
        switchHttpApi = findViewById(R.id.switchHttpApi)
        editHttpApiPort = findViewById(R.id.editHttpApiPort)
        textHttpApiStatus = findViewById(R.id.textHttpApiStatus)

        // Initialize HTTP Web UI elements
        switchHttpWeb = findViewById(R.id.switchHttpWeb)
        editHttpWebPort = findViewById(R.id.editHttpWebPort)
        textHttpWebStatus = findViewById(R.id.textHttpWebStatus)

        // Initialize control buttons
        btnRestartAll = findViewById(R.id.btnRestartAll)
        btnForceStop = findViewById(R.id.btnForceStop)

        // Initialize other UI elements
        textBatteryStatus = findViewById(R.id.textBatteryStatus)
        btnBatteryOpt = findViewById(R.id.btnBatteryOpt)
        textHeartbeat = findViewById(R.id.textHeartbeat)

        // Request SMS permission
        if (checkSelfPermission(Manifest.permission.SEND_SMS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.SEND_SMS), 101)
        }

        // Request notification permission on Android 13+
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 102)
            }
        }

        // Check battery optimization status
        checkBatteryOptimization()

        // Check if services are already running
        checkServiceStates()

        // Set up WebSocket switch listener
        switchWebSocket.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked) {
                startWebSocketServer()
            } else {
                stopWebSocketServer()
            }
        }

        // Set up HTTP API switch listener
        switchHttpApi.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked) {
                startHttpApiServer()
            } else {
                stopHttpApiServer()
            }
        }

        // Set up HTTP Web switch listener
        switchHttpWeb.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked) {
                startHttpWebServer()
            } else {
                stopHttpWebServer()
            }
        }

        // Set up restart all button
        btnRestartAll.setOnClickListener {
            restartAllServices()
        }

        // Set up force stop button
        btnForceStop.setOnClickListener {
            forceStopAllServices()
        }

        // Set up battery optimization button
        btnBatteryOpt.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val intent = Intent()
                intent.action = Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS
                intent.data = Uri.parse("package:$packageName")
                startActivity(intent)
            }
        }
    }

    private fun startWebSocketServer() {
        // Check SMS permission
        if (checkSelfPermission(Manifest.permission.SEND_SMS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, "❌ SMS permission required", Toast.LENGTH_SHORT).show()
            switchWebSocket.isChecked = false
            requestPermissions(arrayOf(Manifest.permission.SEND_SMS), 101)
            return
        }

        // Check notification permission on Android 13+
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, "❌ Notification permission required", Toast.LENGTH_SHORT).show()
            switchWebSocket.isChecked = false
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 102)
            return
        }

        val port = editWebSocketPort.text.toString().toIntOrNull() ?: 8070
        if (!isPortAvailable(port)) {
            Toast.makeText(this, "❌ Port $port is already in use", Toast.LENGTH_SHORT).show()
            switchWebSocket.isChecked = false
            return
        }

        val intent = Intent(this, WebSocketService::class.java)
        intent.action = "START_WEBSOCKET"
        intent.putExtra("port", port)
        startService(intent)

        val ip = getLocalIpAddress()
        textWebSocketStatus.text = "Status: ON (ws://$ip:$port)"
        textWebSocketStatus.setTextColor(getColor(android.R.color.holo_green_dark))

        // Update heartbeat status if any service is running
        updateHeartbeatStatus()
    }

    private fun stopWebSocketServer() {
        val intent = Intent(this, WebSocketService::class.java)
        intent.action = "STOP_WEBSOCKET"
        startService(intent)

        textWebSocketStatus.text = "Status: OFF"
        textWebSocketStatus.setTextColor(getColor(android.R.color.holo_red_dark))

        // Update heartbeat status if no services are running
        updateHeartbeatStatus()
    }

    private fun startHttpApiServer() {
        val port = editHttpApiPort.text.toString().toIntOrNull() ?: 8071
        if (!isPortAvailable(port)) {
            Toast.makeText(this, "❌ Port $port is already in use", Toast.LENGTH_SHORT).show()
            switchHttpApi.isChecked = false
            return
        }

        val intent = Intent(this, WebSocketService::class.java)
        intent.action = "START_HTTP_API"
        intent.putExtra("port", port)
        startService(intent)

        val ip = getLocalIpAddress()
        textHttpApiStatus.text = "Status: ON (http://$ip:$port)"
        textHttpApiStatus.setTextColor(getColor(android.R.color.holo_green_dark))

        // Update heartbeat status if any service is running
        updateHeartbeatStatus()
    }

    private fun stopHttpApiServer() {
        val intent = Intent(this, WebSocketService::class.java)
        intent.action = "STOP_HTTP_API"
        startService(intent)

        textHttpApiStatus.text = "Status: OFF"
        textHttpApiStatus.setTextColor(getColor(android.R.color.holo_red_dark))

        // Update heartbeat status if no services are running
        updateHeartbeatStatus()
    }

    private fun startHttpWebServer() {
        val port = editHttpWebPort.text.toString().toIntOrNull() ?: 8072
        if (!isPortAvailable(port)) {
            Toast.makeText(this, "❌ Port $port is already in use", Toast.LENGTH_SHORT).show()
            switchHttpWeb.isChecked = false
            return
        }

        val intent = Intent(this, WebSocketService::class.java)
        intent.action = "START_HTTP_WEB"
        intent.putExtra("port", port)
        startService(intent)

        val ip = getLocalIpAddress()
        textHttpWebStatus.text = "Status: ON (http://$ip:$port)"
        textHttpWebStatus.setTextColor(getColor(android.R.color.holo_green_dark))

        // Update heartbeat status if any service is running
        updateHeartbeatStatus()
    }

    private fun stopHttpWebServer() {
        val intent = Intent(this, WebSocketService::class.java)
        intent.action = "STOP_HTTP_WEB"
        startService(intent)

        textHttpWebStatus.text = "Status: OFF"
        textHttpWebStatus.setTextColor(getColor(android.R.color.holo_red_dark))

        // Update heartbeat status if no services are running
        updateHeartbeatStatus()
    }

    private fun restartAllServices() {
        Toast.makeText(this, "Restarting all services...", Toast.LENGTH_SHORT).show()

        // Stop all services first
        stopWebSocketServer()
        stopHttpApiServer()
        stopHttpWebServer()

        // Small delay to ensure ports are released
        Handler(Looper.getMainLooper()).postDelayed({
            // Restart all services that were previously on
            if (switchWebSocket.isChecked) {
                startWebSocketServer()
            }
            if (switchHttpApi.isChecked) {
                startHttpApiServer()
            }
            if (switchHttpWeb.isChecked) {
                startHttpWebServer()
            }
        }, 1000) // 1 second delay
    }

    private fun forceStopAllServices() {
        // Stop all services
        stopWebSocketServer()
        stopHttpApiServer()
        stopHttpWebServer()

        // Force stop the service
        stopService(Intent(this, WebSocketService::class.java))

        // Kill any lingering processes
        val activityManager = getSystemService(ACTIVITY_SERVICE) as ActivityManager
        val appProcesses = activityManager.runningAppProcesses
        for (appProcess in appProcesses) {
            if (appProcess.processName == packageName) {
                android.os.Process.killProcess(appProcess.pid)
                break
            }
        }

        // Update UI
        switchWebSocket.isChecked = false
        switchHttpApi.isChecked = false
        switchHttpWeb.isChecked = false

        textWebSocketStatus.text = "Status: OFF"
        textWebSocketStatus.setTextColor(getColor(android.R.color.holo_red_dark))

        textHttpApiStatus.text = "Status: OFF"
        textHttpApiStatus.setTextColor(getColor(android.R.color.holo_red_dark))

        textHttpWebStatus.text = "Status: OFF"
        textHttpWebStatus.setTextColor(getColor(android.R.color.holo_red_dark))

        updateHeartbeatStatus()

        Toast.makeText(this, "All services force stopped", Toast.LENGTH_SHORT).show()
    }

    private fun checkServiceStates() {
        val prefs = getSharedPreferences("sms_server_prefs", MODE_PRIVATE)

        // Check WebSocket service state
        val isWebSocketRunning = prefs.getBoolean("websocket_running", false)
        val webSocketPort = prefs.getInt("websocket_port", 8070)
        if (isWebSocketRunning) {
            switchWebSocket.isChecked = true
            editWebSocketPort.setText(webSocketPort.toString())
            val ip = getLocalIpAddress()
            textWebSocketStatus.text = "Status: ON (ws://$ip:$webSocketPort)"
            textWebSocketStatus.setTextColor(getColor(android.R.color.holo_green_dark))
        }

        // Check HTTP API service state
        val isHttpApiRunning = prefs.getBoolean("http_api_running", false)
        val httpApiPort = prefs.getInt("http_api_port", 8071)
        if (isHttpApiRunning) {
            switchHttpApi.isChecked = true
            editHttpApiPort.setText(httpApiPort.toString())
            val ip = getLocalIpAddress()
            textHttpApiStatus.text = "Status: ON (http://$ip:$httpApiPort)"
            textHttpApiStatus.setTextColor(getColor(android.R.color.holo_green_dark))
        }

        // Check HTTP Web service state
        val isHttpWebRunning = prefs.getBoolean("http_web_running", false)
        val httpWebPort = prefs.getInt("http_web_port", 8072)
        if (isHttpWebRunning) {
            switchHttpWeb.isChecked = true
            editHttpWebPort.setText(httpWebPort.toString())
            val ip = getLocalIpAddress()
            textHttpWebStatus.text = "Status: ON (http://$ip:$httpWebPort)"
            textHttpWebStatus.setTextColor(getColor(android.R.color.holo_green_dark))
        }

        updateHeartbeatStatus()
    }

    private fun updateHeartbeatStatus() {
        val anyServiceRunning = switchWebSocket.isChecked || switchHttpApi.isChecked || switchHttpWeb.isChecked
        if (anyServiceRunning) {
            textHeartbeat.text = "Heartbeat: Running ✅"
            textHeartbeat.setTextColor(getColor(android.R.color.holo_green_dark))
        } else {
            textHeartbeat.text = "Heartbeat: Not running ❌"
            textHeartbeat.setTextColor(getColor(android.R.color.holo_red_dark))
        }
    }

    private fun checkBatteryOptimization() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            val isIgnoring = powerManager.isIgnoringBatteryOptimizations(packageName)
            if (isIgnoring) {
                textBatteryStatus.text = "Battery Optimization: Disabled ✅"
                textBatteryStatus.setTextColor(getColor(android.R.color.holo_green_dark))
                btnBatteryOpt.visibility = Button.GONE
            } else {
                textBatteryStatus.text = "Battery Optimization: Enabled ❌"
                textBatteryStatus.setTextColor(getColor(android.R.color.holo_red_dark))
                btnBatteryOpt.visibility = Button.VISIBLE
            }
        } else {
            textBatteryStatus.text = "Battery Optimization: Not applicable"
            textBatteryStatus.setTextColor(getColor(android.R.color.darker_gray))
            btnBatteryOpt.visibility = Button.GONE
        }
    }

    private fun getLocalIpAddress(): String {
        return try {
            val wm = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
            Formatter.formatIpAddress(wm.connectionInfo.ipAddress)
        } catch (e: Exception) {
            "127.0.0.1"
        }
    }

    private fun isPortAvailable(port: Int): Boolean {
        return try {
            val socket = java.net.ServerSocket()
            socket.reuseAddress = true
            socket.bind(java.net.InetSocketAddress(port))
            socket.close()
            true
        } catch (e: Exception) {
            false
        }
    }

    override fun onResume() {
        super.onResume()
        checkBatteryOptimization()
        checkServiceStates()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        when (requestCode) {
            101 -> {
                if (grantResults.isNotEmpty() && grantResults[0] == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    Toast.makeText(this, "✅ SMS permission granted", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, "❌ SMS permission denied", Toast.LENGTH_LONG).show()
                }
            }
            102 -> {
                if (grantResults.isNotEmpty() && grantResults[0] == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    Toast.makeText(this, "✅ Notification permission granted", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, "❌ Notification permission denied. Server may not run properly.", Toast.LENGTH_LONG).show()
                }
            }
        }
    }
}