package com.mpesaautobundles.app

import android.app.AlertDialog
import android.text.InputType
import android.widget.EditText
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

class AdminDashboardActivity : AppCompatActivity() {

    private val green = Color.rgb(0, 140, 69)
    private val darkGreen = Color.rgb(0, 107, 53)
    private val yellow = Color.rgb(255, 193, 7)
    private val dark = Color.rgb(35, 45, 40)
    private val grey = Color.rgb(110, 120, 115)
    private val light = Color.rgb(245, 248, 246)

    private lateinit var contentLayout: LinearLayout
    private lateinit var statusText: TextView
    private lateinit var weeklyGraph: LinearLayout
        private lateinit var salesIndicator: TextView
    private lateinit var adminGatewayStatus: TextView
    private lateinit var todaySalesValue: TextView
private lateinit var grossMarginValue: TextView
private lateinit var successfulOrdersValue: TextView
private lateinit var pendingOrdersValue: TextView
    private var adminToken = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = darkGreen
        window.navigationBarColor = darkGreen

        adminToken = getSharedPreferences("admin_session", MODE_PRIVATE)
            .getString("token", "") ?: ""

        if (adminToken.isBlank()) {
            goToLogin()
            return
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
        }
        val scrollView = ScrollView(this)
        contentLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(18, 18, 18, 20)
        }

        contentLayout.addView(createHeader())
        contentLayout.addView(makeText("Welcome back!", 25f, dark, true).apply {
            setPadding(0, 22, 0, 4)
        })
        contentLayout.addView(makeText("Here is your business overview.", 14f, grey))

        statusText = makeText("Loading business information...", 12f, grey).apply {
            setPadding(0, 8, 0, 4)
        }
        contentLayout.addView(statusText)
        contentLayout.addView(createStatsGrid())
        contentLayout.addView(createCommissionSection())
        contentLayout.addView(createAdminGatewaySection())
        contentLayout.addView(createQuickActions())
        contentLayout.addView(createRecentTransactions())

        scrollView.addView(contentLayout)
        root.addView(scrollView, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        root.addView(createSalesControl())
        root.addView(createBottomNavigation())
                setContentView(root)
        loadDashboard()
                loadAdminAnalytics()
                if (
            checkSelfPermission(android.Manifest.permission.READ_SMS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED ||
            checkSelfPermission(android.Manifest.permission.RECEIVE_SMS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(
                arrayOf(
                    android.Manifest.permission.READ_SMS,
                    android.Manifest.permission.RECEIVE_SMS
                ),
                2001
            )
                }
        loadSalesStatus()
        loadAdminGatewayStatus()
                sendAdminGatewayHeartbeat()
    }
    override fun onResume() {
        super.onResume()

        getSharedPreferences(
            "gateway_balance_requests",
            MODE_PRIVATE
        ).edit()
            .putBoolean("requested", true)
            .apply()
                    android.os.Handler(android.os.Looper.getMainLooper())
            .postDelayed({
                loadAdminGatewayStatus()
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
        brand.addView(makeText("M-PESA AUTO BUNDLES", 16f, green, true))
        header.addView(brand, LinearLayout.LayoutParams(0, 55, 1f))
                salesIndicator = makeText("CHECKING", 12f, yellow, true).apply {
            setPadding(8, 8, 8, 8)
        }
        header.addView(salesIndicator)
                val notificationButton = makeText(
            "🔔", 27f, green, true
        ).apply {
            gravity = Gravity.CENTER
            setPadding(8, 8, 8, 8)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                val intent = Intent(
                    this@AdminDashboardActivity,
                    DashboardSectionActivity::class.java
                )
                intent.putExtra("section", "Notifications")
                intent.putExtra("role", "admin")
                startActivity(intent)
            }
        }
        header.addView(notificationButton)
        return header
    }

    private fun createStatsGrid(): View {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 20, 0, 0)
        }
        val first = LinearLayout(this)
        val second = LinearLayout(this)
        first.addView(statCard("Today's Sales", "—", "KES"), weightedParams())
        first.addView(statCard("Commission Earned", "—", "KES"), weightedParams())
        second.addView(statCard("Successful", "—", "Orders"), weightedParams())
        second.addView(statCard("Pending / Failed", "—", "Orders"), weightedParams())
        container.addView(first)
        container.addView(second)
        return container
    }

    private fun statCard(heading: String, value: String, unit: String): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(14, 16, 10, 16)
            background = roundedBackground(light, 14)
        }
                card.addView(makeText(heading, 13f, grey, true))

        val valueView = makeText(value, 25f, green, true).apply {
            setPadding(0, 9, 0, 2)
        }

        when (heading) {
            "Today's Sales" -> todaySalesValue = valueView
            "Commission Earned" -> grossMarginValue = valueView
            "Successful" -> successfulOrdersValue = valueView
            "Pending / Failed" -> pendingOrdersValue = valueView
        }

        card.addView(valueView)
        card.addView(makeText(unit, 12f, grey))
        return card
    }

    private fun weightedParams() = LinearLayout.LayoutParams(
        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
    ).apply { setMargins(4, 5, 4, 5) }

    private fun createCommissionSection(): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(16, 18, 16, 18)
            background = roundedBackground(light, 14)
        }
        card.addView(makeText("Weekly Commission", 17f, dark, true))
        card.addView(makeText("Monday – Sunday", 12f, grey).apply {
            setPadding(0, 4, 0, 15)
        })
                weeklyGraph = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            minimumHeight = 115
        }
        card.addView(
            weeklyGraph,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                125
            )
        )

        val legend = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, 12, 0, 0)
        }
        legend.addView(makeText("■ Sales", 11f, green, true))
        legend.addView(makeText("     ■ Commission", 11f, yellow, true))
        card.addView(legend)

        return card.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 12, 0, 0) }
        }
        return card.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 12, 0, 0) }
        }
    }

    private fun createQuickActions(): View {
        val section = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 22, 0, 0)
        }
        section.addView(makeText("Quick Actions", 18f, dark, true))
        val row1 = LinearLayout(this)
        val row2 = LinearLayout(this)
        val row3 = LinearLayout(this)
        row1.addView(actionCard("⚡", "Quick Sell"), weightedParams())
        row1.addView(actionCard("+", "My Offers"), weightedParams())
        row2.addView(actionCard("↔", "Transactions"), weightedParams())
        row2.addView(actionCard("◉", "My Earnings"), weightedParams())
        row3.addView(actionCard("👥", "Sellers"), weightedParams())
        section.addView(row1)
        section.addView(row2)
        section.addView(row3)
        return section
    }

    private fun actionCard(symbol: String, label: String): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(8, 17, 8, 17)
            background = roundedBackground(light, 12)
            isClickable = true
            isFocusable = true
        }
        card.addView(makeText(symbol, 25f, green, true))
        card.addView(makeText(label, 13f, dark, true).apply {
            setPadding(0, 7, 0, 0)
        })
                        card.setOnClickListener {
            if (label == "Sellers") {
                loadResellers()
            } else {
                val targetSection = when (label) {
                    "My Earnings" -> "Analytics"
                    else -> label
                }

                val intent = Intent(
                    this,
                    DashboardSectionActivity::class.java
                )
                intent.putExtra("section", targetSection)
                intent.putExtra("role", "admin")
                startActivity(intent)
            }
                        }
        return card
    }

    private fun createRecentTransactions(): View {
        val section = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 22, 0, 18)
        }
        section.addView(makeText("Recent Transactions", 18f, dark, true))
        val empty = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(15, 24, 15, 24)
            background = roundedBackground(light, 12)
        }
        empty.addView(makeText("▤", 30f, grey))
        empty.addView(makeText("Your recent transactions will appear here.", 13f, grey).apply {
            gravity = Gravity.CENTER
            setPadding(0, 8, 0, 0)
        })
        section.addView(empty)
        return section
    }

        private fun createSalesControl(): View {
        var salesPaused = false

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL or Gravity.END
            setPadding(16, 9, 18, 9)
            setBackgroundColor(Color.WHITE)
        }

        row.addView(makeText("Platform sales", 13f, dark, true))

        val button = Button(this).apply {
            text = "Loading"
            isEnabled = false
            textSize = 13f
            setTextColor(Color.WHITE)
            minWidth = 90
            minHeight = 44
        }

        row.addView(button, LinearLayout.LayoutParams(100, 48).apply {
            setMargins(12, 0, 0, 0)
        })

        Thread {
            try {
                val connection = openConnection("/api/system/sales-status")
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
                    throw Exception("Could not load sales setting.")
                }

                salesPaused = JSONObject(body)
                    .optBoolean("salesPaused", false)

                runOnUiThread {
                    button.text = if (salesPaused) "OFF" else "ON"
                    button.setBackgroundColor(
                        if (salesPaused) grey else green
                    )
                    button.isEnabled = true
                }
            } catch (e: Exception) {
                                runOnUiThread {
                    button.text = "Unavailable"
                    button.isEnabled = false
                    Toast.makeText(
                        this,
                        "Could not load sales status. Reopen the dashboard to try again.",
                        Toast.LENGTH_LONG
                    ).show()
                                }
            }
        }.start()

        button.setOnClickListener {
            button.isEnabled = false
            button.text = "Saving"

            val newPaused = !salesPaused

            Thread {
                try {
                    val connection = openConnection(
                        "/api/admin/system/sales-status"
                    )
                    connection.requestMethod = "PATCH"
                    connection.doOutput = true
                    connection.setRequestProperty(
                        "Content-Type", "application/json"
                    )

                    val body = JSONObject()
                        .put("paused", newPaused)
                        .toString()

                    connection.outputStream.use {
                        it.write(body.toByteArray(Charsets.UTF_8))
                    }

                    val code = connection.responseCode
                    val stream = if (code in 200..299) {
                        connection.inputStream
                    } else {
                        connection.errorStream
                    }
                    val responseBody = stream?.bufferedReader()?.use {
                        it.readText()
                    } ?: ""
                    connection.disconnect()

                    if (code !in 200..299) {
                        throw Exception("Could not update sales setting.")
                    }

                    salesPaused = newPaused

                    runOnUiThread {
                        button.text = if (salesPaused) "OFF" else "ON"
                        button.setBackgroundColor(
                            if (salesPaused) grey else green
                        )
                        salesIndicator.text =
                            if (salesPaused) "INACTIVE" else "ACTIVE"
                        salesIndicator.setTextColor(
                            if (salesPaused) Color.RED else green
                        )
                        button.isEnabled = true
                        Toast.makeText(
                            this,
                            if (salesPaused) "Platform sales paused."
                            else "Platform sales activated.",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                } catch (e: Exception) {
                    runOnUiThread {
                        button.text = if (salesPaused) "OFF" else "ON"
                        button.isEnabled = true
                        Toast.makeText(
                            this,
                            e.message ?: "Update failed.",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }.start()
        }

        return row
        }
        private fun createBottomNavigation(): View {
        val nav = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(2, 10, 2, 10)
            setBackgroundColor(Color.rgb(250, 250, 250))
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
                item, 11f,
                if (item.startsWith("⌂")) green else grey,
                true
            ).apply {
                gravity = Gravity.CENTER
                setPadding(2, 4, 2, 4)
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    val section = item.substringAfter("\n")
                    if (section != "Home") {
                        val intent = Intent(
                            this@AdminDashboardActivity,
                            DashboardSectionActivity::class.java
                        )
                        intent.putExtra("section", section)
                        intent.putExtra("role", "admin")
                        startActivity(intent)
                    }
                }
            }
            nav.addView(tab, LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            ))
        }
        return nav
    }

    private fun loadSalesStatus() {
        Thread {
            try {
                val connection = openConnection("/api/system/sales-status")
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
                    throw Exception("Could not load sales status.")
                }

                val response = JSONObject(body)
                val paused = response.optBoolean("salesPaused", false)

                runOnUiThread {
                    salesIndicator.text =
                        if (paused) "INACTIVE" else "ACTIVE"
                    salesIndicator.setTextColor(
                        if (paused) Color.RED else green
                    )
                }
            } catch (e: Exception) {
                runOnUiThread {
                    salesIndicator.text = "UNKNOWN"
                    salesIndicator.setTextColor(grey)
                }
            }
        }.start()
    }
 

    private fun loadDashboard() {
        Thread {
            var message = "Admin account connected."
            var expired = false
            try {
                val connection = openConnection("/api/admin/me")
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

                if (code == 401 || code == 403) {
                    throw SecurityException()
                }

                val response = JSONObject(body)
                if (
                    code !in 200..299 ||
                    response.optString("status") != "SUCCESS" ||
                    response.optJSONObject("user") == null
                ) {
                    throw Exception("Admin profile could not be verified.")
                }
            } catch (e: SecurityException) {
                message = "Your Admin session has expired."
                expired = true
            } catch (e: Exception) {
                message = "Could not connect. Check your internet and try again."
            }

            runOnUiThread {
                statusText.text = message
                if (expired) {
                    getSharedPreferences("admin_session", MODE_PRIVATE)
                        .edit().clear().apply()
                    goToLogin()
                }
            }
        }.start()
    }
            private fun renderAdminWeeklyChart(rows: JSONArray) {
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
                View(this).apply { setBackgroundColor(green) },
                LinearLayout.LayoutParams(7, salesHeight).apply {
                    setMargins(0, 0, 2, 0)
                }
            )
            bars.addView(
                View(this).apply { setBackgroundColor(yellow) },
                LinearLayout.LayoutParams(7, commissionHeight)
            )

            column.addView(bars)
            column.addView(
                makeText(day, 9f, grey).apply {
                    gravity = Gravity.CENTER
                    setPadding(0, 7, 0, 0)
                }
            )

            weeklyGraph.addView(
                column,
                LinearLayout.LayoutParams(0, -2, 1f)
            )
        }
    }

    private fun loadAdminAnalytics() {
        Thread {
            try {
                val connection = openConnection("/api/analytics")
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
                    throw Exception("Analytics data unavailable.")
                }

                val analytics = response.optJSONObject("analytics")
                    ?: throw Exception("Analytics data missing.")

                val weeklyChart = response.optJSONArray("weekly_chart")
                    ?: JSONArray()

                val sales = analytics.optDouble("today_sales", 0.0)
                val margin = analytics.optDouble("commission_earned", 0.0)
                val successful = analytics.optInt("successful_orders", 0)
                val pending = analytics.optInt("pending_failed_orders", 0)

                runOnUiThread {
                    todaySalesValue.text = "KES %.2f".format(sales)
                    grossMarginValue.text = "KES %.2f".format(margin)
                    successfulOrdersValue.text = successful.toString()
                    pendingOrdersValue.text = pending.toString()
                    renderAdminWeeklyChart(weeklyChart)
                }

            } catch (e: Exception) {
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
    private fun loadResellers() {
        Toast.makeText(
            this,
            "Loading sellers...",
            Toast.LENGTH_SHORT
        ).show()

        Thread {
            try {
                val connection = openConnection("/api/admin/resellers")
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

                if (code == 401 || code == 403) {
                    throw SecurityException()
                }

                val response = JSONObject(body)

                if (
                    code !in 200..299 ||
                    response.optString("status") != "SUCCESS"
                ) {
                    throw Exception(
                        response.optString(
                            "message",
                            "Unable to load sellers."
                        )
                    )
                }

                val sellers = response.optJSONArray("resellers")
                    ?: JSONArray()

                runOnUiThread {
                    showResellers(sellers)
                }

            } catch (e: SecurityException) {
                runOnUiThread {
                    Toast.makeText(
                        this,
                        "Your Admin session has expired.",
                        Toast.LENGTH_LONG
                    ).show()

                    getSharedPreferences(
                        "admin_session",
                        MODE_PRIVATE
                    ).edit().clear().apply()

                    goToLogin()
                }

            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(
                        this,
                        e.message ?: "Unable to load sellers.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }.start()
    }

    private fun showResellers(sellers: JSONArray) {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(20, 12, 20, 12)
        }

        if (sellers.length() == 0) {
            container.addView(
                makeText(
                    "No sellers have registered yet.",
                    16f,
                    grey
                )
            )
        }

        val sellerDialog = AlertDialog.Builder(this)
            .setTitle("Registered Sellers (${sellers.length()})")
            .setView(ScrollView(this).apply {
                addView(container)
            })
            .setPositiveButton("Close", null)
            .create()

        for (i in 0 until sellers.length()) {
            val seller = sellers.getJSONObject(i)

            val id = seller.optLong("id")
            val name = seller.optString("name", "Unnamed seller")
            val email = seller.optString("email", "No email")
            val phone = seller.optString("phone", "No phone")
            val till = seller.optString(
                "buy_goods_till",
                "Not provided"
            )
            val status = seller.optString("status", "pending")

            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(16, 16, 16, 16)
                background = roundedBackground(light, 12)
            }

            card.addView(makeText(name, 19f, dark, true))
            card.addView(makeText("Email: $email", 15f, grey))
            card.addView(makeText("Phone: $phone", 15f, grey))
            card.addView(makeText("Buy Goods Till: $till", 15f, grey))

            card.addView(
                makeText(
                    "Account status: ${status.uppercase()}",
                    15f,
                    if (status == "active") green else grey,
                    true
                )
            )

            if (id > 0) {
                val activateButton = Button(this).apply {
                    text = "Approve / Activate"
                    setOnClickListener {
                        sellerDialog.dismiss()
                        confirmResellerStatus(id, name, "active")
                    }
                }

                val pendingButton = Button(this).apply {
                    text = "Set Pending"
                    setOnClickListener {
                        sellerDialog.dismiss()
                        confirmResellerStatus(id, name, "pending")
                    }
                }

                val suspendButton = Button(this).apply {
                    text = "Suspend Seller"
                    setOnClickListener {
                        sellerDialog.dismiss()
                        confirmResellerStatus(id, name, "suspended")
                    }
                }

                card.addView(activateButton)
                card.addView(pendingButton)
                card.addView(suspendButton)
            }

            container.addView(
                card,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    setMargins(0, 0, 0, 16)
                }
            )
        }

        sellerDialog.show()
    }

    private fun confirmResellerStatus(
        resellerId: Long,
        resellerName: String,
        newStatus: String
    ) {
        AlertDialog.Builder(this)
            .setTitle("Confirm seller status")
            .setMessage(
                "Change $resellerName to ${newStatus.uppercase()}?"
            )
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Confirm") { _, _ ->
                updateResellerStatus(resellerId, newStatus)
            }
            .show()
    }

    private fun updateResellerStatus(
        resellerId: Long,
        newStatus: String
    ) {
        Thread {
            var connection: HttpURLConnection? = null

            try {
                val url = URL(
                    "https://mpesa-auto-bundles-backend.onrender.com/api/admin/resellers/$resellerId/status"
                )

                connection =
                    url.openConnection() as HttpURLConnection

                connection.requestMethod = "PATCH"
                connection.connectTimeout = 20000
                connection.readTimeout = 20000
                connection.doOutput = true

                connection.setRequestProperty(
                    "Authorization",
                    "Bearer $adminToken"
                )

                connection.setRequestProperty(
                    "Content-Type",
                    "application/json"
                )

                val body = JSONObject()
                    .put("status", newStatus)
                    .toString()

                connection.outputStream.use {
                    it.write(body.toByteArray(Charsets.UTF_8))
                }

                val code = connection.responseCode

                val stream = if (code in 200..299) {
                    connection.inputStream
                } else {
                    connection.errorStream
                }

                val responseBody =
                    stream?.bufferedReader()?.use {
                        it.readText()
                    } ?: ""

                val response = JSONObject(responseBody)

                if (
                    code !in 200..299 ||
                    response.optString("status") != "SUCCESS"
                ) {
                    throw Exception(
                        response.optString(
                            "message",
                            "Unable to update seller status."
                        )
                    )
                }

                runOnUiThread {
                    Toast.makeText(
                        this,
                        "Seller status updated to ${newStatus.uppercase()}.",
                        Toast.LENGTH_LONG
                    ).show()

                    loadResellers()
                }

            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(
                        this,
                        e.message ?: "Could not update seller status.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            } finally {
                connection?.disconnect()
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
                setTypeface(null, Typeface.BOLD)
            }
        }
    }

    private fun roundedBackground(
        color: Int,
        radius: Int
    ): GradientDrawable {
        return GradientDrawable().apply {
            setColor(color)
            cornerRadius = radius * resources.displayMetrics.density
        }
    }
private fun createAdminGatewaySection(): View {
    val section = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(16, 16, 16, 16)
        background = roundedBackground(light, 14)
    }

    section.addView(
        makeText("Admin Bingwa Agent SIM", 18f, dark, true)
    )

    section.addView(
        makeText(
            "Register the Safaricom SIM used by the Admin gateway phone.",
            13f,
            grey
        ).apply {
            setPadding(0, 8, 0, 12)
        }
    )
adminGatewayStatus = makeText(
    "Checking Admin gateway status...",
    13f,
    grey
)
section.addView(adminGatewayStatus)
    val registerButton = Button(this).apply {
        text = "Register Admin Gateway SIM"
        setTextColor(Color.WHITE)
        setBackgroundColor(green)
    }

    registerButton.setOnClickListener {
        val phoneInput = EditText(this).apply {
            hint = "Safaricom number (07XXXXXXXX or 01XXXXXXXX)"
            inputType = InputType.TYPE_CLASS_PHONE
        }

        val nameInput = EditText(this).apply {
            hint = "Gateway device name"
            setText("Admin Bingwa Gateway")
        }

        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 8, 24, 0)
            addView(phoneInput)
            addView(nameInput)
        }

        AlertDialog.Builder(this)
            .setTitle("Register Admin Gateway")
            .setView(form)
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

                            Thread {
                                try {
                                    val connection = URL(
                                        "https://mpesa-auto-bundles-backend.onrender.com/api/admin/ussd/device"
                                    ).openConnection() as HttpURLConnection

                                    connection.requestMethod = "POST"
                                    connection.connectTimeout = 20000
                                    connection.readTimeout = 20000
                                    connection.doOutput = true
                                    connection.setRequestProperty(
                                        "Authorization",
                                        "Bearer $adminToken"
                                    )
                                    connection.setRequestProperty(
                                        "Content-Type",
                                        "application/json"
                                    )

                                    val body = JSONObject()
                                        .put("phone", phone)
                                        .put("device_name", deviceName)
                                        .toString()

                                    connection.outputStream.use {
                                        it.write(body.toByteArray(Charsets.UTF_8))
                                    }

                                    val code = connection.responseCode
                                    val stream = if (code in 200..299) {
                                        connection.inputStream
                                    } else {
                                        connection.errorStream
                                    }

                                    val responseBody = stream
                                        ?.bufferedReader()
                                        ?.use { it.readText() } ?: ""

                                    connection.disconnect()

                                    val response = JSONObject(responseBody)

                                    if (code !in 200..299 ||
                                        response.optString("status") != "SUCCESS"
                                    ) {
                                        throw Exception(
                                            response.optString(
                                                "message",
                                                "Gateway registration failed."
                                            )
                                        )
                                    }

                                    val deviceToken = response.optString("device_token")

                                    getSharedPreferences(
                                        "admin_agent_gateway",
                                        MODE_PRIVATE
                                    ).edit()
                                        .putString("device_token", deviceToken)
                                        .putString("phone", phone)
                                        .apply()

                                    runOnUiThread {
                                        Toast.makeText(
                                            this@AdminDashboardActivity,
                                            "Admin gateway registered successfully.",
                                            Toast.LENGTH_LONG
                                        ).show()
                                    }
                                    loadAdminGatewayStatus()
                                    sendAdminGatewayHeartbeat()
                                } catch (e: Exception) {
                                    runOnUiThread {
                                        Toast.makeText(
                                            this@AdminDashboardActivity,
                                            e.message ?: "Registration failed.",
                                            Toast.LENGTH_LONG
                                        ).show()
                                    }
                                }
                            }.start()
                        }
                }
                show()
            }
    }

    section.addView(registerButton)
    return section
}
private fun loadAdminGatewayStatus() {
    Thread {
        var message = "Unable to load Admin gateway status."

        try {
            val connection = openConnection(
                "/api/admin/ussd/device"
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
                throw Exception("Gateway status request failed.")
            }

            val response = JSONObject(body)
            val device = response.optJSONObject("device")

            message = if (device == null) {
                "No Admin gateway SIM registered."
            } else {
                val phone = device.optString("phone")
                val name = device.optString("device_name")
                val balance = if (device.isNull("airtime_balance")) {
    "Not available"
} else {
    device.optString("airtime_balance")
                }
                val status = device.optString(
                    "status",
                    "offline"
                ).uppercase()

                "$name | $phone | $status | Airtime: KSh $balance"
            }

        } catch (e: Exception) {
            message = "Could not load Admin gateway status."
        }

        runOnUiThread {
            adminGatewayStatus.text = message
        }
    }.start()
}
private fun sendAdminGatewayHeartbeat() {
    Thread {
        var connection: HttpURLConnection? = null

        try {
            val deviceToken = getSharedPreferences(
                "admin_agent_gateway",
                MODE_PRIVATE
            ).getString("device_token", "") ?: ""

            if (deviceToken.isBlank()) {
                return@Thread
            }

            connection = URL(
                "https://mpesa-auto-bundles-backend.onrender.com/api/admin/ussd/device/heartbeat"
            ).openConnection() as HttpURLConnection

            connection.requestMethod = "POST"
            connection.connectTimeout = 20000
            connection.readTimeout = 20000
            connection.doOutput = true

            connection.setRequestProperty(
                "X-Device-Token",
                deviceToken
            )

            connection.setRequestProperty(
                "Content-Type",
                "application/json"
            )

            connection.outputStream.use {
                it.write("{}".toByteArray(Charsets.UTF_8))
            }

            val code = connection.responseCode

            if (code in 200..299) {
                runOnUiThread {
                    loadAdminGatewayStatus()
                }
            } else {
                android.util.Log.e(
                    "MAB_Gateway",
                    "Admin heartbeat failed: HTTP $code"
                )
            }

        } catch (e: Exception) {
            android.util.Log.e(
                "MAB_Gateway",
                "Admin heartbeat error",
                e
            )
        } finally {
            connection?.disconnect()
        }
    }.start()
}
    private fun openConnection(path: String): HttpURLConnection {
        val url = URL(
            "https://mpesa-auto-bundles-backend.onrender.com$path"
        )
        return (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 20000
            readTimeout = 20000
            setRequestProperty(
                "Authorization",
                "Bearer $adminToken"
            )
        }
    }

    private fun goToLogin() {
        startActivity(
            Intent(this, MainActivity::class.java)
        )
        finish()
    }
}
