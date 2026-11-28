package com.mpesaautobundles.app

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import java.net.HttpURLConnection
import java.net.URL
import android.app.AlertDialog
import android.text.InputType
import android.widget.EditText
import org.json.JSONObject

class ResellerDashboardActivity : AppCompatActivity() {

    private val green = Color.rgb(0, 153, 76)
    private val darkGreen = Color.rgb(0, 92, 46)
    private val yellow = Color.rgb(255, 193, 7)
    private val dark = Color.rgb(25, 45, 35)
    private val grey = Color.rgb(95, 112, 102)
    private val light = Color.rgb(239, 247, 242)

    private val permissionViews = mutableMapOf<String, TextView>()
    private lateinit var salesIndicator: TextView
        private lateinit var salesToggleButton: Button
        private lateinit var agentDeviceStatus: TextView
        private lateinit var todaySalesValue: TextView
    private lateinit var grossMarginValue: TextView
    private lateinit var successfulOrdersValue: TextView
    private lateinit var pendingOrdersValue: TextView
        private lateinit var weeklyGraph: LinearLayout
        override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.statusBarColor = darkGreen
        window.navigationBarColor = darkGreen

        val token = getSharedPreferences(
            "reseller_session",
            MODE_PRIVATE
        ).getString("token", null)

        if (token.isNullOrBlank()) {
            goToLogin()
            return
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
        }

        val scroll = ScrollView(this)

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(20))
        }

        content.addView(createHeader())
        content.addView(createSalesControl())

        content.addView(
            makeText("Welcome back!", 25f, dark, true).apply {
                setPadding(0, dp(22), 0, dp(4))
            }
        )

        content.addView(
            makeText(
                "Here is your business overview.",
                14f,
                grey
            )
        )

        content.addView(createStatsGrid())
        content.addView(createCommissionSection())
        content.addView(createQuickActions())
        content.addView(createAgentSimSection())
        content.addView(createRecentTransactions())
        content.addView(createPermissionSection())

        scroll.addView(content)

        root.addView(
            scroll,
            LinearLayout.LayoutParams(
                -1,
                0,
                1f
            )
        )
        
root.addView(createBottomNavigation())
        setContentView(root)
        loadAgentDeviceStatus()
        validateSession(token)
        loadSalesStatus(token)
                loadResellerAnalytics(token)
        }

    override fun onResume() {
        super.onResume()
        refreshPermissionStatus()
                getSharedPreferences(
            "gateway_balance_requests",
            MODE_PRIVATE
        ).edit()
            .putBoolean("requested", true)
            .apply()
                    android.os.Handler(android.os.Looper.getMainLooper())
            .postDelayed({
                loadAgentDeviceStatus()
            }, 10000L)
    }

    private fun createHeader(): View {
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val brand = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        brand.addView(makeText("⚡", 34f, yellow, true))
        brand.addView(
            makeText("M-PESA AUTO BUNDLES", 16f, green, true)
        )

        header.addView(
            brand,
            LinearLayout.LayoutParams(0, dp(55), 1f)
        )
                salesIndicator = makeText("CHECKING", 11f, green, true)
        header.addView(salesIndicator)

        header.addView(makeText("♧", 27f, green, true))

        return header
    }

    private fun createStatsGrid(): View {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(20), 0, 0)
        }

        val first = LinearLayout(this)
        val second = LinearLayout(this)

        first.addView(
            statCard("Today's Sales", "—", "KES"),
            weightedParams()
        )

        first.addView(
            statCard("Commission Earned", "—", "KES"),
            weightedParams()
        )

        second.addView(
            statCard("Successful", "—", "Orders"),
            weightedParams()
        )

        second.addView(
            statCard("Pending / Failed", "—", "Orders"),
            weightedParams()
        )

        container.addView(first)
        container.addView(second)

        return container
    }

    private fun statCard(
        heading: String,
        value: String,
        unit: String
    ): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(19), dp(12), dp(19))
            minimumHeight = dp(112)
            background = roundedBackground(light, 14)
        }

        card.addView(makeText(heading, 14f, darkGreen, true))

                val valueView = makeText(value, 26f, green, true).apply {
            setPadding(0, dp(9), 0, dp(2))
        }

        when (heading) {
            "Today's Sales" -> todaySalesValue = valueView
            "Commission Earned" -> grossMarginValue = valueView
            "Successful" -> successfulOrdersValue = valueView
            "Pending / Failed" -> pendingOrdersValue = valueView
        }

        card.addView(valueView)

        card.addView(makeText(unit, 13f, grey))

        return card
    }

    private fun weightedParams(): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(
            0,
            LinearLayout.LayoutParams.WRAP_CONTENT,
            1f
        ).apply {
            setMargins(dp(4), dp(5), dp(4), dp(5))
        }
    }

    private fun createCommissionSection(): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(18), dp(16), dp(18))
            background = roundedBackground(light, 14)
        }

        card.addView(
            makeText("Weekly Commission", 17f, dark, true)
        )

        card.addView(
            makeText("Monday – Sunday", 12f, grey).apply {
                setPadding(0, dp(4), 0, dp(15))
            }
        )

                weeklyGraph = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            minimumHeight = dp(115)
            setPadding(0, dp(12), 0, 0)
        }

        card.addView(weeklyGraph)

        return card.apply {
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                setMargins(0, dp(12), 0, 0)
            }
        }
    }

    private fun createQuickActions(): View {
        val section = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(22), 0, 0)
        }

        section.addView(
            makeText("Quick Actions", 18f, dark, true)
        )

        val first = LinearLayout(this)
        val second = LinearLayout(this)

        first.addView(actionCard("⚡", "Quick Sell"), weightedParams())
        first.addView(actionCard("▣", "My Offers"), weightedParams())

        second.addView(
            actionCard("↔", "Transactions"),
            weightedParams()
        )

        second.addView(
            actionCard("◉", "My Earnings"),
            weightedParams()
        )

        section.addView(first)
        section.addView(second)

        return section
    }

        private fun createAgentSimSection(): View {
        val section = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(22), 0, dp(10))
        }

        section.addView(
            makeText("Bingwa Agent SIM", 19f, dark, true)
        )

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
            background = roundedBackground(light, 12)
        }

        card.addView(
            makeText(
                "Connect your Safaricom Bingwa agent line to monitor its status and airtime balance.",
                14f,
                grey
            )
        )

        agentDeviceStatus = makeText(
            "Not connected",
            14f,
            darkGreen,
            true
        ).apply {
            setPadding(0, dp(14), 0, dp(10))
        }

        card.addView(agentDeviceStatus)

        val registerButton = Button(this).apply {
            text = "REGISTER AGENT SIM"
            setTextColor(Color.WHITE)
            setBackgroundColor(green)
                                    setOnClickListener {
                showAgentRegistrationDialog()
            }
        }

        card.addView(registerButton)
        section.addView(card)

        return section
    }
        private fun loadAgentDeviceStatus() {
    val token = getSharedPreferences(
        "reseller_session",
        MODE_PRIVATE
    ).getString("token", null)

    if (token.isNullOrBlank()) return

    agentDeviceStatus.text = "Loading agent SIM status..."

    Thread {
        var result = "Unable to load agent SIM status."

        try {
            val connection = URL(
                "https://mpesa-auto-bundles-backend.onrender.com/api/reseller/ussd/device"
            ).openConnection() as HttpURLConnection

            connection.requestMethod = "GET"
            connection.connectTimeout = 20000
            connection.readTimeout = 20000
            connection.setRequestProperty(
                "Authorization",
                "Bearer $token"
            )

            if (connection.responseCode in 200..299) {
                val body = connection.inputStream
                    .bufferedReader()
                    .use { it.readText() }

                val response = JSONObject(body)
                val device = response.optJSONObject("device")

                result = if (device == null) {
                    "No agent SIM registered."
                } else {
                    val name = device.optString("device_name")
                    val phone = device.optString("phone")
                    val status = device.optString(
                        "status",
                        "offline"
                    ).uppercase()

                    val balance = if (
                        !device.isNull("airtime_balance")
                    ) {
                        " | Airtime: KES ${device.opt("airtime_balance")}"
                    } else {
                        " | Airtime: Not reported"
                    }

                    "$name | $phone | $status$balance"
                }
            }

            connection.disconnect()
        } catch (_: Exception) {
            result = "Could not load agent SIM status."
        }

        runOnUiThread {
            agentDeviceStatus.text = result
        }
    }.start()
        }
    private fun showAgentRegistrationDialog() {
        val phoneInput = EditText(this).apply {
            hint = "Safaricom agent SIM number (07XXXXXXXX)"
            inputType = InputType.TYPE_CLASS_PHONE
        }

        val nameInput = EditText(this).apply {
            hint = "Device name"
            setText("Safaricom Bingwa Gateway")
        }

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(10), dp(20), 0)
            addView(phoneInput)
            addView(nameInput)
        }

        AlertDialog.Builder(this)
            .setTitle("Register Bingwa Agent SIM")
            .setMessage("Enter the Safaricom number installed in this gateway phone.")
            .setView(layout)
            .setNegativeButton("CANCEL", null)
            .setPositiveButton("REGISTER", null)
            .create()
            .apply {
                setOnShowListener {
                    getButton(AlertDialog.BUTTON_POSITIVE)
                        .setOnClickListener {
                            val phone = phoneInput.text.toString().trim()
                            val deviceName = nameInput.text.toString().trim()

                            if (!phone.matches(Regex("^(07|01)\\d{8}$"))) {
                                phoneInput.error = "Enter a valid Kenyan number"
                                return@setOnClickListener
                            }

                            if (deviceName.isBlank()) {
                                nameInput.error = "Enter a device name"
                                return@setOnClickListener
                            }

                            dismiss()
                            registerAgentDevice(phone, deviceName)
                        }
                }
                show()
            }
    }

    private fun registerAgentDevice(phone: String, deviceName: String) {
        val token = getSharedPreferences(
            "reseller_session",
            MODE_PRIVATE
        ).getString("token", null)

        if (token.isNullOrBlank()) {
            goToLogin()
            return
        }

        agentDeviceStatus.text = "Registering..."

        Thread {
            var message = "Unable to register agent SIM."
            var success = false

            try {
                val connection = URL(
                    "https://mpesa-auto-bundles-backend.onrender.com/api/reseller/ussd/device"
                ).openConnection() as HttpURLConnection

                connection.requestMethod = "POST"
                connection.connectTimeout = 20000
                connection.readTimeout = 20000
                connection.doOutput = true

                connection.setRequestProperty(
                    "Authorization",
                    "Bearer $token"
                )
                connection.setRequestProperty(
                    "Content-Type",
                    "application/json"
                )

                val body = JSONObject().apply {
                    put("phone", phone)
                    put("device_name", deviceName)
                }

                connection.outputStream.use {
                    it.write(body.toString().toByteArray(Charsets.UTF_8))
                }

                val responseCode = connection.responseCode
                val responseStream =
                    if (responseCode in 200..299) {
                        connection.inputStream
                    } else {
                        connection.errorStream
                    }

                val responseText = responseStream
                    ?.bufferedReader()
                    ?.use { it.readText() }
                    ?: ""

                val response = JSONObject(responseText)

                if (responseCode in 200..299 &&
                    response.optString("status") == "SUCCESS"
                ) {
                    val deviceToken = response.optString("device_token")

                    if (deviceToken.isNotBlank()) {
                        getSharedPreferences(
                            "agent_gateway",
                            MODE_PRIVATE
                        ).edit()
                            .putString("device_token", deviceToken)
                            .putString("phone", phone)
                            .apply()

                        success = true
                        message = "Agent SIM registered successfully."
                    } else {
                        message = "Registration response did not contain a device token."
                    }
                } else {
                    message = response.optString(
                        "message",
                        "Registration failed. Please try again."
                    )
                }

                connection.disconnect()
            } catch (error: Exception) {
                message = "Network error. Please try again."
            }

                        runOnUiThread {
                agentDeviceStatus.text =
                    if (success) "Registered: $phone" else message

                if (success) loadAgentDeviceStatus()

                Toast.makeText(
                    this,
                    message,
                    Toast.LENGTH_LONG
                ).show()
                        }
        }.start()
    }

    private fun actionCard(
        symbol: String,
        label: String
    ): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(20), dp(10), dp(20))
            minimumHeight = dp(104)
            background = roundedBackground(light, 12)
            isClickable = true
            isFocusable = true
        }

        card.addView(makeText(symbol, 27f, darkGreen, true))

        card.addView(
            makeText(label, 14f, dark, true).apply {
                setPadding(0, dp(8), 0, 0)
            }
        )

                card.setOnClickListener {
                        val section = when (label) {
                "My Offers" -> "My Offers"
                "Transactions" -> "Transactions"
                "My Earnings" -> "Analytics"
                "Quick Sell" -> "Quick Sell"
                else -> ""
                        }

            if (section.isNotEmpty()) {
                val intent = Intent(
                    this,
                    DashboardSectionActivity::class.java
                )
                intent.putExtra("section", section)
                intent.putExtra("role", "reseller")
                startActivity(intent)
            } else {
                Toast.makeText(
                    this,
                    "$label will be connected next.",
                    Toast.LENGTH_SHORT
                ).show()
            }
                }

        return card
    }

    private fun createRecentTransactions(): View {
        val section = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(22), 0, dp(18))
        }

        section.addView(
            makeText("Recent Transactions", 18f, dark, true)
        )

        val emptyCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(15), dp(24), dp(15), dp(24))
            background = roundedBackground(light, 12)
        }

        emptyCard.addView(makeText("▤", 30f, grey))

        emptyCard.addView(
            makeText(
                "Your recent transactions will appear here.",
                13f,
                grey
            ).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(8), 0, 0)
            }
        )

        section.addView(emptyCard)
        return section
    }

    private fun createPermissionSection(): View {
        val section = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(12), 0, dp(18))
        }

        section.addView(
            makeText("App Permissions & Setup", 19f, dark, true)
        )

        section.addView(
            makeText(
                "Check your phone permissions and accessibility setup here.",
                13f,
                grey
            ).apply {
                setPadding(0, dp(6), 0, dp(12))
            }
        )

                val permissions = listOf(
            "Notifications" to notificationPermission(),
            "Read SMS" to Manifest.permission.READ_SMS,
            "Receive SMS" to Manifest.permission.RECEIVE_SMS,
            "Phone state" to Manifest.permission.READ_PHONE_STATE,
            "Make calls (USSD)" to Manifest.permission.CALL_PHONE
        )

        for ((name, permission) in permissions) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(12), dp(12), dp(12))
                background = roundedBackground(light, 10)
            }

            row.addView(
                makeText(name, 14f, dark, true),
                LinearLayout.LayoutParams(0, -2, 1f)
            )

            val status = makeText("Checking…", 12f, grey, true)
            permissionViews[name] = status
            row.addView(status)

            section.addView(
                row,
                LinearLayout.LayoutParams(-1, -2).apply {
                    setMargins(0, dp(3), 0, dp(3))
                }
            )
        }

        val accessibilityRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = roundedBackground(light, 10)
        }

        accessibilityRow.addView(
            makeText("Accessibility Service", 14f, dark, true),
            LinearLayout.LayoutParams(0, -2, 1f)
        )

        val accessibilityStatus = makeText("Checking…", 12f, grey, true)
        permissionViews["Accessibility"] = accessibilityStatus
        accessibilityRow.addView(accessibilityStatus)

        section.addView(
            accessibilityRow,
            LinearLayout.LayoutParams(-1, -2).apply {
                setMargins(0, dp(3), 0, dp(3))
            }
        )
                val requestPermissionsButton = Button(this).apply {
            text = "REQUEST REQUIRED PERMISSIONS"
            setTextColor(Color.WHITE)
            setBackgroundColor(green)

            setOnClickListener {
                val requiredPermissions = mutableListOf(
                    Manifest.permission.READ_SMS,
                    Manifest.permission.RECEIVE_SMS,
                    Manifest.permission.READ_PHONE_STATE,
                    Manifest.permission.CALL_PHONE
                )

                if (Build.VERSION.SDK_INT >= 33) {
                    requiredPermissions.add(
                        Manifest.permission.POST_NOTIFICATIONS
                    )
                }

                requestPermissions(
                    requiredPermissions.toTypedArray(),
                    1001
                )
            }
        }

        section.addView(
            requestPermissionsButton,
            LinearLayout.LayoutParams(-1, dp(50)).apply {
                setMargins(0, dp(10), 0, dp(6))
            }
        )

        val appSettingsButton = Button(this).apply {
            text = "OPEN APP PERMISSION SETTINGS"
            setTextColor(Color.WHITE)
            setBackgroundColor(green)
            setOnClickListener {
                openAppSettings()
            }
        }

        section.addView(
            appSettingsButton,
            LinearLayout.LayoutParams(-1, dp(50)).apply {
                setMargins(0, dp(10), 0, dp(6))
            }
        )

        val accessibilityButton = Button(this).apply {
            text = "OPEN ACCESSIBILITY SETTINGS"
            setTextColor(Color.WHITE)
            setBackgroundColor(darkGreen)
            setOnClickListener {
                try {
                    startActivity(
                        Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                    )
                } catch (_: Exception) {
                    openAppSettings()
                }
            }
        }

        section.addView(
            accessibilityButton,
            LinearLayout.LayoutParams(-1, dp(50))
        )

        return section
    }

    private fun notificationPermission(): String {
        return if (Build.VERSION.SDK_INT >= 33) {
            Manifest.permission.POST_NOTIFICATIONS
        } else {
            "NOT_REQUIRED"
        }
    }

    private fun nearbyDevicesPermission(): String {
        return if (Build.VERSION.SDK_INT >= 31) {
            Manifest.permission.BLUETOOTH_CONNECT
        } else {
            "NOT_REQUIRED"
        }
    }

    private fun refreshPermissionStatus() {
                for ((name, permission) in listOf(
            "Notifications" to notificationPermission(),
            "Read SMS" to Manifest.permission.READ_SMS,
            "Receive SMS" to Manifest.permission.RECEIVE_SMS,
            "Phone state" to Manifest.permission.READ_PHONE_STATE,
            "Make calls (USSD)" to Manifest.permission.CALL_PHONE
        )) {
            val granted = permission == "NOT_REQUIRED" ||
                checkSelfPermission(permission) ==
                PackageManager.PERMISSION_GRANTED

            permissionViews[name]?.apply {
                text = if (granted) "Granted" else "Not granted"
                setTextColor(if (granted) green else Color.RED)
            }
        }

        val component = ComponentName(
            this,
            BundleAutomationAccessibilityService::class.java
        )

        val enabledServices = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ).orEmpty()

        val enabled = enabledServices.split(":").any {
            it.equals(component.flattenToString(), ignoreCase = true)
        }

        permissionViews["Accessibility"]?.apply {
            text = if (enabled) "Enabled" else "Not enabled"
            setTextColor(if (enabled) green else Color.RED)
        }
    }

    private fun openAppSettings() {
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:$packageName")
        )
        startActivity(intent)
    }

        private fun createSalesControl(): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL or Gravity.END
            setPadding(dp(16), dp(9), dp(18), dp(9))
            setBackgroundColor(Color.WHITE)
        }

        row.addView(makeText("Sales control", 13f, dark, true))

        salesToggleButton = Button(this).apply {
            text = "CHECKING"
            textSize = 13f
            setTextColor(Color.WHITE)
            setBackgroundColor(grey)
            minWidth = dp(90)
            minHeight = dp(44)

            setOnClickListener {
                val status = salesIndicator.text.toString()

                val paused = when (status) {
                    "ACTIVE" -> true
                    "INACTIVE" -> false
                    else -> {
                        Toast.makeText(
                            this@ResellerDashboardActivity,
                            "Please wait for your sales status to load.",
                            Toast.LENGTH_SHORT
                        ).show()
                        return@setOnClickListener
                    }
                }

                isEnabled = false

                val token = getSharedPreferences(
                    "reseller_session",
                    MODE_PRIVATE
                ).getString("token", null)

                if (token.isNullOrBlank()) {
                    isEnabled = true
                    return@setOnClickListener
                }

                updateResellerSalesStatus(token, paused)
            }
        }

        row.addView(
            salesToggleButton,
            LinearLayout.LayoutParams(dp(100), dp(48)).apply {
                setMargins(dp(12), 0, 0, 0)
            }
        )

        return row
        }

        private fun createBottomNavigation(): View {
        val nav = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(2), dp(13), dp(2), dp(13))
            setBackgroundColor(Color.rgb(239, 247, 242))
        }

        val items = listOf(
            "⌂\nHome",
            "▥\nAnalytics",
            "↔\nTransactions",
            "●\nAccount",
            "⚙\nSettings"
        )

        for (item in items) {
            val tab = makeText(
                item,
                12f,
                if (item.startsWith("⌂")) darkGreen else grey,
                true
            ).apply {
                gravity = Gravity.CENTER
                setPadding(dp(2), dp(6), dp(2), dp(6))
                isClickable = true
                isFocusable = true

                setOnClickListener {
                    val section = item.substringAfter("\n")

                    if (section != "Home") {
                        val intent = Intent(
                            this@ResellerDashboardActivity,
                            DashboardSectionActivity::class.java
                        )
                        intent.putExtra("section", section)
                        intent.putExtra("role", "reseller")
                        startActivity(intent)
                    }
                }
            }

            nav.addView(
                tab,
                LinearLayout.LayoutParams(0, dp(58), 1f)
            )
        }

        return nav
        }
            private fun loadSalesStatus(token: String) {
        Thread {
            var paused: Boolean? = null

            try {
                val connection = URL(
                    "https://mpesa-auto-bundles-backend.onrender.com/api/reseller/sales-status"
                ).openConnection() as HttpURLConnection

                connection.requestMethod = "GET"
                connection.connectTimeout = 20000
                connection.readTimeout = 20000
                connection.setRequestProperty(
                    "Authorization",
                    "Bearer $token"
                )

                if (connection.responseCode in 200..299) {
                    val body = connection.inputStream
                        .bufferedReader().use { it.readText() }
                        .replace(" ", "")

                    paused = body.contains("\"sales_paused\":true")
                }

                connection.disconnect()

            } catch (_: Exception) {
                paused = null
            }

                                        runOnUiThread {
                when (paused) {
                    true -> {
                        salesIndicator.text = "INACTIVE"
                        salesIndicator.setTextColor(Color.RED)
                        salesToggleButton.text = "RESUME"
                        salesToggleButton.setBackgroundColor(green)
                        salesToggleButton.isEnabled = true
                    }
                    false -> {
                        salesIndicator.text = "ACTIVE"
                        salesIndicator.setTextColor(green)
                        salesToggleButton.text = "PAUSE"
                        salesToggleButton.setBackgroundColor(Color.RED)
                        salesToggleButton.isEnabled = true
                    }
                    null -> {
                        salesIndicator.text = "UNAVAILABLE"
                        salesIndicator.setTextColor(grey)
                        salesToggleButton.text = "UNAVAILABLE"
                        salesToggleButton.setBackgroundColor(grey)
                                        val analytics = response.optJSONObject("analytics")
                    ?: throw Exception("Analytics data missing.")

                val sales = analytics.optDouble("today_sales", 0.0)
                val margin = analytics.optDouble("commission_earned", 0.0)
                val successful = analytics.optInt("successful_orders", 0)
                val pending = analytics.optInt("pending_failed_orders", 0)
                val weeklyChart = response.optJSONArray("weekly_chart")
                    ?: org.json.JSONArray()

                runOnUiThread {
                    todaySalesValue.text = "KES %.2f".format(sales)
                    grossMarginValue.text = "KES %.2f".format(margin)
                    successfulOrdersValue.text = successful.toString()
                    pendingOrdersValue.text = pending.toString()
                    renderWeeklyChart(weeklyChart)
                }

            } catch (_: Exception) {
                runOnUiThread {
                    Toast.makeText(
                        this,
                        "Could not load dashboard statistics.",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }.start()
    }

    private fun renderWeeklyChart(rows: org.json.JSONArray) {
        weeklyGraph.removeAllViews()

        var maximum = 0.0
        for (i in 0 until rows.length()) {
            val item = rows.optJSONObject(i) ?: continue
            maximum = maxOf(
                maximum,
                item.optDouble("sales", 0.0),
                item.optDouble("commission", 0.0)
            )
        }

        for (i in 0 until rows.length()) {
            val item = rows.optJSONObject(i) ?: continue
            val sales = item.optDouble("sales", 0.0)
            val commission = item.optDouble("commission", 0.0)
            val day = item.optString("day", "").trim().uppercase()

            val column = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            }

            val bars = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            }

            val salesHeight = if (maximum > 0)
                maxOf(3, (sales / maximum * 85).toInt()) else 3
            val commissionHeight = if (maximum > 0)
                maxOf(3, (commission / maximum * 85).toInt()) else 3

            bars.addView(
                View(this).apply {
                    setBackgroundColor(green)
                },
                LinearLayout.LayoutParams(dp(7), dp(salesHeight)).apply {
                    setMargins(0, 0, dp(2), 0)
                }
            )

            bars.addView(
                View(this).apply {
                    setBackgroundColor(yellow)
                },
                LinearLayout.LayoutParams(dp(7), dp(commissionHeight))
            )

            column.addView(bars)
            column.addView(
                makeText(day, 9f, grey).apply {
                    gravity = Gravity.CENTER
                    setPadding(0, dp(7), 0, 0)
                }
            )

            weeklyGraph.addView(
                column,
                LinearLayout.LayoutParams(0, -2, 1f)
            )
        }
    }
                    "Bearer $token"
                )
                connection.setRequestProperty(
                    "Content-Type",
                    "application/json"
                )

                connection.outputStream.use {
                    it.write(
                        """{"paused":$paused}""".toByteArray()
                    )
                }

                success = connection.responseCode in 200..299
                connection.disconnect()

            } catch (_: Exception) {
                success = false
            }

            runOnUiThread {
                if (success) {
                    loadSalesStatus(token)
                } else {
                    Toast.makeText(
                        this,
                        "Could not update your sales status.",
                        Toast.LENGTH_LONG
                    ).show()
                }

                salesToggleButton.isEnabled = true
            }
        }.start()
    }

    private fun loadResellerAnalytics(token: String) {
        Thread {
            try {
                val connection = URL(
                    "https://mpesa-auto-bundles-backend.onrender.com/api/analytics"
                ).openConnection() as HttpURLConnection

                connection.requestMethod = "GET"
                connection.connectTimeout = 20000
                connection.readTimeout = 20000
                connection.setRequestProperty(
                    "Authorization",
                    "Bearer $token"
                )

                val code = connection.responseCode
                val stream = if (code in 200..299) {
                    connection.inputStream
                } else {
                    connection.errorStream
                }

                val body = stream?.bufferedReader()?.use {
                    it.readText()
                } ?: ""

                connection.disconnect()

                if (code !in 200..299) {
                    throw Exception("Analytics request failed.")
                }

                val response = JSONObject(body)

                if (response.optString("status") != "OK") {
                    throw Exception("Analytics unavailable.")
                }

                val analytics = response.optJSONObject("analytics")
                    ?: throw Exception("Analytics data missing.")

                val sales = analytics.optDouble("today_sales", 0.0)
                val margin = analytics.optDouble("commission_earned", 0.0)
                val successful = analytics.optInt("successful_orders", 0)
                val pending = analytics.optInt("pending_failed_orders", 0)

                runOnUiThread {
                    todaySalesValue.text = "KES %.2f".format(sales)
                    grossMarginValue.text = "KES %.2f".format(margin)
                    successfulOrdersValue.text = successful.toString()
                    pendingOrdersValue.text = pending.toString()
                }

            } catch (_: Exception) {
                runOnUiThread {
                    Toast.makeText(
                        this,
                        "Could not load dashboard statistics.",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }.start()
    }
    private fun validateSession(token: String) {
        Thread {
            var sessionInvalid = false
            var connectionProblem = false

            try {
                val connection = URL(
                    "https://mpesa-auto-bundles-backend.onrender.com/api/reseller/me"
                ).openConnection() as HttpURLConnection

                connection.requestMethod = "GET"
                connection.connectTimeout = 20000
                connection.readTimeout = 20000

                connection.setRequestProperty(
                    "Authorization",
                    "Bearer $token"
                )

                val code = connection.responseCode

                sessionInvalid = code == 401 || code == 403
                connectionProblem =
                    code !in 200..299 && !sessionInvalid

                connection.disconnect()

            } catch (_: Exception) {
                connectionProblem = true
            }

            runOnUiThread {
                if (sessionInvalid) {
                    getSharedPreferences(
                        "reseller_session",
                        MODE_PRIVATE
                    ).edit().clear().apply()

                    Toast.makeText(
                        this,
                        "Your session has expired. Please log in again.",
                        Toast.LENGTH_LONG
                    ).show()

                    goToLogin()

                } else if (connectionProblem) {
                    Toast.makeText(
                        this,
                        "Could not verify your session. Check your internet connection.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }.start()
    }

    private fun makeText(
        value: String,
        size: Float,
        color: Int,
        bold: Boolean = false
    ): TextView {
        return TextView(this).apply {
            text = value
            textSize = size
            setTextColor(color)
            if (bold) {
                setTypeface(null, android.graphics.Typeface.BOLD)
            }
        }
    }

    private fun roundedBackground(
        color: Int,
        radius: Int
    ): GradientDrawable {
        return GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radius).toFloat()
        }
    }

    private fun dp(value: Int): Int {
        return (value * resources.displayMetrics.density).toInt()
    }

    private fun goToLogin() {
        startActivity(Intent(this, MainActivity::class.java))
        finish()
    }
}
