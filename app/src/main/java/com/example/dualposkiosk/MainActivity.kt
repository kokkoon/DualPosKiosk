package com.example.dualposkiosk

import android.R
import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.hardware.display.DisplayManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.print.PrintAttributes
import android.print.PrintManager
import android.provider.Settings
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.JsResult
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import android.view.inputmethod.InputMethodManager
import java.io.OutputStream
import java.net.Socket
import java.util.UUID
import android.hardware.usb.UsbManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbInterface
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.content.pm.PackageManager
import android.os.UserManager
import android.content.IntentFilter
import android.content.ComponentName
import android.graphics.drawable.GradientDrawable
import android.hardware.usb.UsbEndpoint
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.webkit.WebStorage
import android.widget.CheckBox
import kotlin.concurrent.thread
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.URL
import android.util.Log

class MainActivity : AppCompatActivity() {

    private lateinit var prefs: SharedPreferences
    private lateinit var mainWebView: WebView
    private var secondaryPresentation: SecondaryDisplay? = null
    private var printWebView: WebView? = null
    
    // Hold a strong reference to the bridge to prevent Garbage Collection
    private val kioskInterface = KioskJavaScriptInterface()

    private var tapCount = 0
    private var lastTapTime: Long = 0

    // Embedded HTTP Network Print Server & mDNS Discovery
    private var printServer: KioskHttpServer? = null
    private var nsdManager: NsdHubManager? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        prefs = getSharedPreferences("KioskSettings", MODE_PRIVATE)
        nsdManager = NsdHubManager(this)
        
        // Derive initial startup URLs from the default station mode & parameters
        val initialUrls = generateUrls("reward", "demo", "demo", "all", "Kiosk")
        val mainUrl = prefs.getString("main_url", initialUrls.first) ?: initialUrls.first
        val secondaryUrl = prefs.getString("sec_url", initialUrls.second) ?: initialUrls.second

        // Auto-purge stale cache on version upgrade to prevent white screens from legacy cached files
        val lastCachedVer = prefs.getInt("cached_app_version", 0)
        val currentVerCode = try {
            packageManager.getPackageInfo(packageName, 0).versionCode
        } catch (_: Exception) { 44 }

        if (lastCachedVer < currentVerCode) {
            WebAssetCache.clear(this)
            prefs.edit().putInt("cached_app_version", currentVerCode).apply()
        }

        // Initialize High-Speed Disk Asset Cache
        WebAssetCache.init(this)

        // Initialize and start Print Server if role is enabled
        initPrintServerIfEnabled()

        // Enable WebView debugging via Chrome on your MacBook (chrome://inspect)
        WebView.setWebContentsDebuggingEnabled(true)

        mainWebView = WebView(this).apply {
            // Enable hardware acceleration layer for smooth scrolling & rendering
            setLayerType(View.LAYER_TYPE_HARDWARE, null)

            // Disable overscroll glow & scrollbars to eliminate layer thrashing on RK3568/RK3588
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false

            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                cacheMode = WebSettings.LOAD_DEFAULT
                allowFileAccess = true
                loadWithOverviewMode = true
                useWideViewPort = true
                mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                userAgentString = "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/114.0.0.0 Safari/537.36"
            }
            
            webViewClient = object : WebViewClient() {
                // Intercept static assets (images, webp, fonts) to serve directly from local flash storage
                override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                    val cachedResponse = WebAssetCache.interceptRequest(request)
                    if (cachedResponse != null) {
                        return cachedResponse
                    }
                    return super.shouldInterceptRequest(view, request)
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    // Always restore LOAD_DEFAULT once page finishes loading so transient network drops don't stick permanently
                    view?.settings?.cacheMode = WebSettings.LOAD_DEFAULT

                    // Bind posLauncher to the bridge on every window/page load
                    view?.loadUrl("javascript:(function() { " +
                            "window.posLauncher = { " +
                            "silentPrint: function(h) { " +
                            "if (window._androidBridge && window._androidBridge.silentPrint) { window._androidBridge.silentPrint(h); } " +
                            "else if (window.androidKiosk && window.androidKiosk.silentPrint) { window.androidKiosk.silentPrint(h); } " +
                            "}, " +
                            "reloadPage: function() { " +
                            "if (window._androidBridge && window._androidBridge.reloadPage) { window._androidBridge.reloadPage(); } " +
                            "else if (window.androidKiosk && window.androidKiosk.reloadPage) { window.androidKiosk.reloadPage(); } " +
                            "}, " +
                            "loadUrl: function(u) { " +
                            "if (window._androidBridge && window._androidBridge.loadUrl) { window._androidBridge.loadUrl(u); } " +
                            "else if (window.androidKiosk && window.androidKiosk.loadUrl) { window.androidKiosk.loadUrl(u); } " +
                            "}, " +
                            "setAlarmLight: function(c, m, b) { " +
                            "if (window.androidKiosk && window.androidKiosk.setAlarmLight) { window.androidKiosk.setAlarmLight(c, m || 'solid', b || false); } " +
                            "}, " +
                            "getEdcStatus: function() { " +
                            "if (window.androidKiosk && window.androidKiosk.getEdcStatus) { return window.androidKiosk.getEdcStatus(); } " +
                            "return JSON.stringify({enabled:false,status:'DISABLED'}); " +
                            "}, " +
                            "initEdcPayment: function(p) { " +
                            "if (window.androidKiosk && window.androidKiosk.initEdcPayment) { window.androidKiosk.initEdcPayment(typeof p === 'string' ? p : JSON.stringify(p)); } " +
                            "}, " +
                            "enqueueOrder: function(id, no, p) { " +
                            "if (window.androidKiosk && window.androidKiosk.enqueueOfflineOrder) { return window.androidKiosk.enqueueOfflineOrder(id, no, typeof p === 'string' ? p : JSON.stringify(p)); } " +
                            "return false; " +
                            "}, " +
                            "getPendingOrders: function() { " +
                            "if (window.androidKiosk && window.androidKiosk.getPendingOfflineOrders) { return window.androidKiosk.getPendingOfflineOrders(); } " +
                            "return '[]'; " +
                            "}, " +
                            "markOrderSynced: function(id) { " +
                            "if (window.androidKiosk && window.androidKiosk.markOfflineOrderSynced) { return window.androidKiosk.markOfflineOrderSynced(id); } " +
                            "return false; " +
                            "}, " +
                            "saveSnapshot: function(k, d) { " +
                            "if (window.androidKiosk && window.androidKiosk.saveAppSnapshot) { return window.androidKiosk.saveAppSnapshot(k, typeof d === 'string' ? d : JSON.stringify(d)); } " +
                            "return false; " +
                            "}, " +
                            "getSnapshot: function(k) { " +
                            "if (window.androidKiosk && window.androidKiosk.getAppSnapshot) { return window.androidKiosk.getAppSnapshot(k); } " +
                            "return '{}'; " +
                            "}, " +
                            "isUpdatePending: function() { " +
                            "if (window.androidKiosk && window.androidKiosk.isUpdatePending) { return window.androidKiosk.isUpdatePending(); } " +
                            "return false; " +
                            "} " +
                            "}; " +
                            "})()")
                    
                    // Force a cookie sync to ensure offline persistence
                    CookieManager.getInstance().flush()
                }
                
                // NATIVE URL ENFORCER:
                // Prevents client-side scripts from redirecting to /page/public/menu-kiosk or /menu-page
                // and stripping the configured station/branch path parameters (/k01/kkdemo)
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val targetUrl = request?.url?.toString() ?: return false
                    
                    // If script tries to navigate to menu-kiosk or menu-page without path parameters:
                    val isStrippedMenuKiosk = targetUrl.endsWith("/menu-kiosk") || targetUrl.endsWith("/menu-kiosk/")
                    val isLegacyMenuPage = targetUrl.contains("/menu-page")
                    
                    if (isStrippedMenuKiosk || isLegacyMenuPage) {
                        Log.w("MainActivity", "Native URL Enforcer: Intercepted stripped redirect ($targetUrl). Re-anchoring to configured mainUrl ($mainUrl)")
                        view?.loadUrl(mainUrl)
                        return true
                    }
                    return false
                }
            }
            
            webChromeClient = object : WebChromeClient() {
                // Suppress browser "Are you sure you want to leave this page?" popups
                override fun onJsBeforeUnload(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                    result?.confirm()
                    return true
                }
            }
            
            // Name the bridge something unique to avoid collisions
            addJavascriptInterface(kioskInterface, "_androidBridge")
            
            // Step 3: Register the new 'androidKiosk' bridge as requested
            addJavascriptInterface(WebAppInterface(this@MainActivity), "androidKiosk")
            
            loadUrl(mainUrl)
        }

        setContentView(mainWebView)
        setupSecondaryDisplay(secondaryUrl)
        enableKioskMode()
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.action == MotionEvent.ACTION_DOWN) {
            detectFiveTaps()
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun detectFiveTaps() {
        val currentTime = System.currentTimeMillis()
        if (currentTime - lastTapTime < 500) {
            tapCount++
        } else {
            tapCount = 1
        }
        lastTapTime = currentTime

        if (tapCount >= 5) {
            tapCount = 0
            showSettingsDialog()
        }
    }

    private fun hasSecondaryDisplay(): Boolean {
        val displayManager = getSystemService(DISPLAY_SERVICE) as DisplayManager
        val presentationDisplays = displayManager.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)
        return presentationDisplays.isNotEmpty()
    }

    private fun setupSecondaryDisplay(url: String) {
        val isDualEnabled = prefs.getBoolean("enable_dual_display", false)
        val displayManager = getSystemService(DISPLAY_SERVICE) as DisplayManager
        val presentationDisplays = displayManager.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)

        if (!isDualEnabled) {
            // SINGLE SCREEN MODE: Dismiss secondary presentation
            secondaryPresentation?.dismiss()
            secondaryPresentation = null

            // If running on a board with a phantom internal display (like Rockchip LVDS)
            // and the user connects via HDMI, route the main kiosk view onto the presentation display!
            if (presentationDisplays.isNotEmpty()) {
                val customerDisplay = presentationDisplays[0]
                val mainUrl = prefs.getString("main_url", url) ?: url
                Log.i("MainActivity", "Single screen on external display detected. Showing main kiosk on ${customerDisplay.name}")
                secondaryPresentation = SecondaryDisplay(this, customerDisplay, mainUrl)
                secondaryPresentation?.show()
            }
            return
        }

        // DUAL SCREEN MODE: Main on built-in, secondary (KDS/Customer) on presentation display
        if (presentationDisplays.isNotEmpty()) {
            val customerDisplay = presentationDisplays[0]
            secondaryPresentation = SecondaryDisplay(this, customerDisplay, url)
            secondaryPresentation?.show()
        }
    }

    private fun generateUrls(tenant: String, station: String, branch: String, kitchen: String, mode: String): Pair<String, String> {
        val safeTenant = if (tenant.isBlank()) "reward" else tenant
        val safeStation = if (station.isBlank()) "demo" else station
        val safeBranch = if (branch.isBlank()) "demo" else branch
        val safeKitchen = if (kitchen.isBlank()) "all" else kitchen

        return when (mode) {
            "Kiosk" -> {
                Pair(
                    "https://${safeTenant}.dalemao.com/page/public/menu-kiosk/${safeStation}/${safeBranch}",
                    "https://${safeTenant}.dalemao.com/page/public/kds/${safeKitchen}/${safeBranch}"
                )
            }
            "POS" -> {
                Pair(
                    "https://${safeTenant}.dalemao.com/page/public/pos/${safeStation}/${safeBranch}",
                    "https://${safeTenant}.dalemao.com/page/public/pos-cust"
                )
            }
            "KDS" -> {
                Pair(
                    "https://${safeTenant}.dalemao.com/page/public/kds/${safeKitchen}/${safeBranch}",
                    "https://${safeTenant}.dalemao.com/page/public/kds/${safeKitchen}/${safeBranch}"
                )
            }
            else -> Pair("https://${safeTenant}.dalemao.com", "https://${safeTenant}.dalemao.com")
        }
    }

    private fun showSettingsDialog() {
        val builder = AlertDialog.Builder(this)

        val rootContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 16, 24, 16)
        }

        // --- 1. FIXED TOP HEADER: TITLE + CLOSE KEYBOARD IN-LINE ---
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, 10)
        }
        val titleView = TextView(this).apply {
            text = "Kiosk Settings"
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val hideKeyboardBtn = Button(this).apply {
            text = "Close Keyboard"
            textSize = 12f
            setPadding(25, 8, 25, 8)
            setOnClickListener { hideKeyboard(this) }
        }
        headerRow.addView(titleView)
        headerRow.addView(hideKeyboardBtn)
        rootContainer.addView(headerRow)

        // --- 2. TAB SELECTOR BAR (General, Printer, Payment/EDC) ---
        var activeTab = 0 // 0 = General, 1 = Printer, 2 = Payment/EDC
        val tabContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, 10)
            weightSum = 3f
        }

        val tabGeneralBtn = Button(this)
        val tabPrinterBtn = Button(this)
        val tabEdcBtn = Button(this)

        val tabButtons = listOf(tabGeneralBtn, tabPrinterBtn, tabEdcBtn)
        val tabTitles = listOf("⚙️ General", "🖨️ Printer", "💳 Payment/EDC")

        for (i in tabButtons.indices) {
            val btn = tabButtons[i]
            btn.text = tabTitles[i]
            btn.textSize = 13f
            btn.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            tabContainer.addView(btn)
        }
        rootContainer.addView(tabContainer)

        // --- 3. SCROLLABLE MIDDLE CONTAINER (Weight = 1f: guarantees smooth scrolling on all screens!) ---
        val scrollContainer = ScrollView(this).apply {
            isFillViewport = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }

        val tabContentLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 5, 0, 10)
        }

        // ====== TAB 1: GENERAL & STATION CONFIG ======
        val tabGeneralView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        val kitchenLabel = TextView(this).apply { text = "Kitchen ID" }
        val kitchenInput = EditText(this).apply { hint = "Kitchen"; setText(prefs.getString("kitchen", "all")) }

        val modeSpinner = Spinner(this).apply {
            val modes = arrayOf("Kiosk", "POS", "KDS")
            adapter = ArrayAdapter(this@MainActivity, R.layout.simple_spinner_dropdown_item, modes)
            val savedMode = prefs.getString("station_mode", "Kiosk")
            setSelection(modes.indexOf(savedMode))

            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p0: AdapterView<*>?, p1: View?, pos: Int, p3: Long) {
                    val mode = modes[pos]
                    if (mode == "KDS" || mode == "Kiosk") {
                        kitchenLabel.visibility = View.VISIBLE
                        kitchenInput.visibility = View.VISIBLE
                    } else {
                        kitchenLabel.visibility = View.GONE
                        kitchenInput.visibility = View.GONE
                    }
                }
                override fun onNothingSelected(p0: AdapterView<*>?) {}
            }
        }

        val tenantInput = EditText(this).apply { hint = "Tenant"; setText(prefs.getString("tenant", "reward")) }
        val stationInput = EditText(this).apply { hint = "Station"; setText(prefs.getString("station", "demo")) }
        val branchInput = EditText(this).apply { hint = "Branch"; setText(prefs.getString("branch", "demo")) }

        val dualDisplayCheckBox = CheckBox(this).apply {
            text = "Enable Dual Screen (Secondary Display)"
            typeface = Typeface.DEFAULT_BOLD
            isChecked = prefs.getBoolean("enable_dual_display", false)
            setTextColor(Color.WHITE)
            setPadding(0, 10, 0, 10)
        }

        tabGeneralView.addView(TextView(this).apply { text = "Station Mode"; typeface = Typeface.DEFAULT_BOLD })
        tabGeneralView.addView(modeSpinner)
        tabGeneralView.addView(TextView(this).apply { text = "Tenant ID"; setPadding(0, 10, 0, 0) })
        tabGeneralView.addView(tenantInput)
        tabGeneralView.addView(TextView(this).apply { text = "Station ID"; setPadding(0, 10, 0, 0) })
        tabGeneralView.addView(stationInput)
        tabGeneralView.addView(TextView(this).apply { text = "Branch ID"; setPadding(0, 10, 0, 0) })
        tabGeneralView.addView(branchInput)
        tabGeneralView.addView(kitchenLabel)
        tabGeneralView.addView(kitchenInput)
        tabGeneralView.addView(dualDisplayCheckBox)

        // ====== TAB 2: PRINTER CONFIG ======
        val tabPrinterView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }

        val printMethodSpinner = Spinner(this).apply {
            val methods = arrayOf("System Dialog", "Direct Silent")
            adapter = ArrayAdapter(this@MainActivity, R.layout.simple_spinner_dropdown_item, methods)
            setSelection(if(prefs.getBoolean("silent_mode", false)) 1 else 0)
        }

        val printerConnSpinner = Spinner(this).apply {
            val types = arrayOf("Network", "USB", "Bluetooth", "API")
            adapter = ArrayAdapter(this@MainActivity, R.layout.simple_spinner_dropdown_item, types)
            val saved = prefs.getString("printer_type", "Network")
            val index = types.indexOf(saved)
            setSelection(if (index >= 0) index else 0)
        }

        val paperSizeSpinner = Spinner(this).apply {
            val sizes = arrayOf("80mm", "76mm", "58mm")
            adapter = ArrayAdapter(this@MainActivity, R.layout.simple_spinner_dropdown_item, sizes)
            val saved = prefs.getString("paper_size", "80mm")
            val idx = sizes.indexOf(saved)
            setSelection(if (idx >= 0) idx else 0)
        }

        val printerModeSpinner = Spinner(this).apply {
            val modes = arrayOf("Thermal (Standard)", "Dot Matrix (Epson TM-U220)")
            adapter = ArrayAdapter(this@MainActivity, R.layout.simple_spinner_dropdown_item, modes)
            val saved = prefs.getString("printer_mode", "Thermal (Standard)")
            val idx = modes.indexOf(saved)
            setSelection(if (idx >= 0) idx else 0)

            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    val mode = modes[position]
                    if (mode.contains("Dot Matrix", ignoreCase = true)) {
                        paperSizeSpinner.setSelection(1) // 76mm index
                    }
                }
                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
        }

        val printerPathLabel = TextView(this).apply { text = "Printer IP (Net/API) or Name (BT)" }

        val pathInputLayout = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val printerPathInput = EditText(this).apply {
            hint = "192.168.1.100 or http://192.168.1.50:8080/print"
            setText(prefs.getString("printer_path", ""))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val autoDiscoverBtn = Button(this).apply {
            text = "Auto-Detect Hub"
            textSize = 11f
            setPadding(16, 6, 16, 6)
            visibility = View.GONE
            setOnClickListener {
                text = "Scanning..."
                isEnabled = false
                nsdManager?.discoverHub(
                    timeoutMs = 4000,
                    onFound = { ip, port ->
                        runOnUiThread {
                            printerPathInput.setText("http://$ip:$port/print")
                            Toast.makeText(this@MainActivity, "Found Master Hub at $ip:$port!", Toast.LENGTH_SHORT).show()
                            text = "Auto-Detect Hub"
                            isEnabled = true
                        }
                    },
                    onNotFound = {
                        runOnUiThread {
                            Toast.makeText(this@MainActivity, "No In-Store Hub found on Wi-Fi", Toast.LENGTH_LONG).show()
                            text = "Auto-Detect Hub"
                            isEnabled = true
                        }
                    }
                )
            }
        }
        pathInputLayout.addView(printerPathInput)
        pathInputLayout.addView(autoDiscoverBtn)

        // --- MASTER HUB / PRINT SERVER ROLE ---
        val printServerBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 10, 0, 8)
        }
        val serverIpLabel = TextView(this).apply {
            val ip = KioskHttpServer.getDeviceIpAddress(this@MainActivity)
            text = "Master Hub Endpoint: http://$ip:8080\n• Relays offline orders to local KDS\n• Dispatches USB/Network receipt printing"
            textSize = 12f
            setTextColor(Color.parseColor("#90CAF9"))
            setPadding(36, 4, 0, 5)
            visibility = if (prefs.getBoolean("print_server_role", false)) View.VISIBLE else View.GONE
        }
        val printServerCheckBox = CheckBox(this).apply {
            text = "Host as In-Store Master Hub (Port 8080)"
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            isChecked = prefs.getBoolean("print_server_role", false)
            setTextColor(Color.WHITE)
            setOnCheckedChangeListener { _, isChecked ->
                serverIpLabel.visibility = if (isChecked) View.VISIBLE else View.GONE
            }
        }
        printServerBox.addView(printServerCheckBox)
        printServerBox.addView(serverIpLabel)

        tabPrinterView.addView(TextView(this).apply { text = "Print Method"; typeface = Typeface.DEFAULT_BOLD })
        tabPrinterView.addView(printMethodSpinner)
        tabPrinterView.addView(TextView(this).apply { text = "Printer / Hub Connection"; setPadding(0, 8, 0, 0) })
        tabPrinterView.addView(printerConnSpinner)
        tabPrinterView.addView(TextView(this).apply { text = "Printer Tech"; setPadding(0, 8, 0, 0) })
        tabPrinterView.addView(printerModeSpinner)
        tabPrinterView.addView(TextView(this).apply { text = "Paper Size"; setPadding(0, 8, 0, 0) })
        tabPrinterView.addView(paperSizeSpinner)
        tabPrinterView.addView(printerPathLabel)
        tabPrinterView.addView(pathInputLayout)
        tabPrinterView.addView(printServerBox)

        // ====== TAB 3: PAYMENT / EDC CONFIG ======
        val tabEdcView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }

        val edcModelSpinner = Spinner(this).apply {
            val models = arrayOf("None (Web Payment / Dynamic)", "Hexa ECR (Bank Mandiri / Ingenico)", "Mock Simulator")
            adapter = ArrayAdapter(this@MainActivity, R.layout.simple_spinner_dropdown_item, models)
            val savedModel = prefs.getString("edc_model", "None (Web Payment / Dynamic)")
            val idx = models.indexOf(savedModel)
            setSelection(if (idx >= 0) idx else 0)
        }

        val edcPortLabel = TextView(this).apply {
            text = "EDC Connection Port"
            setPadding(0, 10, 0, 0)
        }
        val edcPortSpinner = Spinner(this).apply {
            val ports = arrayOf("USB (Baud 9600)", "RS232 Serial (Baud 115200)")
            adapter = ArrayAdapter(this@MainActivity, R.layout.simple_spinner_dropdown_item, ports)
            val savedPort = prefs.getString("edc_port", "USB (Baud 9600)")
            val idx = ports.indexOf(savedPort)
            setSelection(if (idx >= 0) idx else 0)
        }

        val edcTimeoutLabel = TextView(this).apply {
            text = "Transaction Timeout (Seconds)"
            setPadding(0, 10, 0, 0)
        }
        val edcTimeoutInput = EditText(this).apply {
            hint = "60"
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(prefs.getInt("edc_timeout_sec", 60).toString())
        }

        // Diagnostic list of all physically connected USB devices
        val usbDiagText = TextView(this).apply {
            textSize = 11f
            setTextColor(Color.parseColor("#90CAF9"))
            setPadding(10, 8, 10, 8)
            val shape = GradientDrawable().apply {
                setColor(Color.parseColor("#1A000000"))
                cornerRadius = 8f
                setStroke(1, Color.parseColor("#37474F"))
            }
            background = shape
        }

        val refreshUsbDiag: () -> Unit = {
            val usbManager = getSystemService(USB_SERVICE) as UsbManager
            val devices = usbManager.deviceList.values
            if (devices.isEmpty()) {
                usbDiagText.text = "Detected USB Hardware: None"
            } else {
                val sb = StringBuilder("Detected USB Hardware (${devices.size}):\n")
                devices.forEach { d ->
                    val vidHex = "%04X".format(d.vendorId)
                    val pidHex = "%04X".format(d.productId)
                    val name = d.productName ?: "Unknown Device"
                    sb.append("• VID: 0x$vidHex, PID: 0x$pidHex - $name (Class ${d.deviceClass})\n")
                }
                usbDiagText.text = sb.toString().trimEnd()
            }
        }

        val edcHelpText = TextView(this).apply {
            text = "💡 Note for Ingenico DX8000:\n1. On the DX8000, ensure ECR mode is enabled in the Bank app (Interface: USB/Serial).\n2. Pull down top notification on DX8000 and confirm USB mode is not 'Charging only'.\n3. Web can check status with posLauncher.getEdcStatus() and pay with posLauncher.initEdcPayment()."
            textSize = 12f
            setTextColor(Color.parseColor("#B0BEC5"))
            setPadding(0, 10, 0, 10)
        }

        tabEdcView.addView(TextView(this).apply { text = "EDC Hardware Model"; typeface = Typeface.DEFAULT_BOLD })
        tabEdcView.addView(edcModelSpinner)
        tabEdcView.addView(edcPortLabel)
        tabEdcView.addView(edcPortSpinner)
        tabEdcView.addView(edcTimeoutLabel)
        tabEdcView.addView(edcTimeoutInput)
        tabEdcView.addView(usbDiagText)
        tabEdcView.addView(edcHelpText)

        // Add tabs to scroll layout
        tabContentLayout.addView(tabGeneralView)
        tabContentLayout.addView(tabPrinterView)
        tabContentLayout.addView(tabEdcView)
        scrollContainer.addView(tabContentLayout)
        rootContainer.addView(scrollContainer)

        // --- 4. PERSISTENT HARDWARE & NETWORK STATUS CARD (Always Visible) ---
        val statusCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(16, 10, 16, 10)
            val shape = GradientDrawable().apply {
                setColor(Color.parseColor("#21272B"))
                cornerRadius = 10f
                setStroke(2, Color.parseColor("#37474F"))
            }
            background = shape
        }

        statusCard.addView(TextView(this).apply {
            text = "HARDWARE & NETWORK STATUS"
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#90CAF9"))
            setPadding(0, 0, 0, 4)
        })

        val kioskNetworkStatusLabel = TextView(this).apply { textSize = 12f; setPadding(0, 1, 0, 2) }
        val printerStatusLabel = TextView(this).apply { textSize = 12f; setPadding(0, 1, 0, 2) }
        val edcStatusLabel = TextView(this).apply { textSize = 12f; setPadding(0, 1, 0, 2) }
        val alarmLightStatusLabel = TextView(this).apply { textSize = 12f; setPadding(0, 1, 0, 1) }

        statusCard.addView(kioskNetworkStatusLabel)
        statusCard.addView(printerStatusLabel)
        statusCard.addView(edcStatusLabel)
        statusCard.addView(alarmLightStatusLabel)
        rootContainer.addView(statusCard)

        // --- Status Probe Logic ---
        val updateAllStatuses = {
            // 1. Kiosk Network Status
            val cm = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
            val activeNet = cm.activeNetwork
            val caps = cm.getNetworkCapabilities(activeNet)
            val isWifi = caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
            val isEthernet = caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            val localIp = KioskHttpServer.getDeviceIpAddress(this@MainActivity)

            if (isWifi) {
                kioskNetworkStatusLabel.text = "● Network: Wi-Fi Connected ($localIp)"
                kioskNetworkStatusLabel.setTextColor(Color.parseColor("#66BB6A"))
            } else if (isEthernet) {
                kioskNetworkStatusLabel.text = "● Network: Ethernet Connected ($localIp)"
                kioskNetworkStatusLabel.setTextColor(Color.parseColor("#66BB6A"))
            } else {
                kioskNetworkStatusLabel.text = "○ Network: Offline (No Wi-Fi/LAN)"
                kioskNetworkStatusLabel.setTextColor(Color.parseColor("#EF5350"))
            }

            // 2. Alarm Light Status
            val lightDevice = UsbAlarmLightManager.findAlarmLightDevice(this@MainActivity)
            if (lightDevice != null) {
                alarmLightStatusLabel.text = "● USB Alarm Light: Ready"
                alarmLightStatusLabel.setTextColor(Color.parseColor("#66BB6A"))
            } else {
                alarmLightStatusLabel.text = "○ USB Alarm Light: Not Found"
                alarmLightStatusLabel.setTextColor(Color.parseColor("#B0BEC5"))
            }

            // 3. EDC Status
            val edcStat = HexaEcrDriver.getStatus(this@MainActivity)
            val edcStatusStr = edcStat.optString("status", "DISABLED")
            when (edcStatusStr) {
                "READY" -> {
                    edcStatusLabel.text = "● EDC Terminal: Ready (${edcStat.optString("deviceName", "EDC")})"
                    edcStatusLabel.setTextColor(Color.parseColor("#66BB6A"))
                }
                "DISCONNECTED" -> {
                    edcStatusLabel.text = "○ EDC Terminal: Disconnected"
                    edcStatusLabel.setTextColor(Color.parseColor("#EF5350"))
                }
                else -> {
                    edcStatusLabel.text = "○ EDC Terminal: ${edcStat.optString("message", "Disabled")}"
                    edcStatusLabel.setTextColor(Color.parseColor("#B0BEC5"))
                }
            }

            // Refresh USB hardware diagnostic view
            refreshUsbDiag()

            // 4. Printer Status
            val selectedConn = printerConnSpinner.selectedItem.toString()
            when (selectedConn) {
                "USB" -> {
                    val usbManager = getSystemService(USB_SERVICE) as UsbManager
                    val printer = usbManager.deviceList.values.firstOrNull { it.deviceClass == 7 || it.getInterface(0).interfaceClass == 7 }
                    if (printer != null) {
                        printerStatusLabel.text = "● USB Printer: Ready (${printer.productName ?: "Printer"})"
                        printerStatusLabel.setTextColor(Color.parseColor("#66BB6A"))
                    } else {
                        printerStatusLabel.text = "○ USB Printer: Not Connected"
                        printerStatusLabel.setTextColor(Color.parseColor("#EF5350"))
                    }
                }
                "Network" -> {
                    val ip = printerPathInput.text.toString().trim().replace(" ", "")
                    val ipRegex = Regex("""^((25[0-5]|(2[0-4]|1\d|[1-9]|)\d)\.?\b){4}$""")
                    if (ip.isEmpty()) {
                        printerStatusLabel.text = "○ Network Printer: No IP specified"
                        printerStatusLabel.setTextColor(Color.parseColor("#EF5350"))
                    } else if (!ipRegex.matches(ip)) {
                        printerStatusLabel.text = "Checking IP format ($ip)..."
                        printerStatusLabel.setTextColor(Color.parseColor("#B0BEC5"))
                    } else {
                        printerStatusLabel.text = "Checking Network Printer ($ip:9100)..."
                        printerStatusLabel.setTextColor(Color.parseColor("#B0BEC5"))
                        thread {
                            var reachable = false
                            try {
                                val s = Socket()
                                s.connect(InetSocketAddress(ip, 9100), 1500)
                                s.close()
                                reachable = true
                            } catch (_: Exception) {}
                            runOnUiThread {
                                val currentInput = printerPathInput.text.toString().trim().replace(" ", "")
                                if (currentInput == ip) {
                                    if (reachable) {
                                        printerStatusLabel.text = "● Network Printer: Online ($ip:9100)"
                                        printerStatusLabel.setTextColor(Color.parseColor("#66BB6A"))
                                    } else {
                                        printerStatusLabel.text = "○ Network Printer: Unreachable at $ip:9100"
                                        printerStatusLabel.setTextColor(Color.parseColor("#EF5350"))
                                    }
                                }
                            }
                        }
                    }
                }
                "Bluetooth" -> {
                    val targetName = printerPathInput.text.toString().trim()
                    val btAdapter = BluetoothAdapter.getDefaultAdapter()
                    if (btAdapter == null || !btAdapter.isEnabled) {
                        printerStatusLabel.text = "○ Bluetooth: Disabled"
                        printerStatusLabel.setTextColor(Color.parseColor("#EF5350"))
                    } else {
                        var deviceName = "Printer"
                        val paired = try {
                            val d = btAdapter.bondedDevices.firstOrNull { it.name?.contains(targetName, true) == true || it.address.equals(targetName, true) }
                            if (d != null) deviceName = d.name ?: "Printer"
                            d
                        } catch (_: SecurityException) { null }

                        if (paired != null) {
                            printerStatusLabel.text = "● Bluetooth Printer: Paired ($deviceName)"
                            printerStatusLabel.setTextColor(Color.parseColor("#66BB6A"))
                        } else {
                            printerStatusLabel.text = "○ Bluetooth Printer: Not Paired"
                            printerStatusLabel.setTextColor(Color.parseColor("#EF5350"))
                        }
                    }
                }
                "API" -> {
                    val serverUrl = printerPathInput.text.toString().trim()
                    if (serverUrl.isEmpty()) {
                        printerStatusLabel.text = "○ API Print Server: No URL specified"
                        printerStatusLabel.setTextColor(Color.parseColor("#EF5350"))
                    } else {
                        printerStatusLabel.text = "● API Print Server: Configured"
                        printerStatusLabel.setTextColor(Color.parseColor("#90CAF9"))
                    }
                }
            }
        }

        // Tab Switching Function
        val selectTab = { index: Int ->
            activeTab = index
            tabGeneralView.visibility = if (index == 0) View.VISIBLE else View.GONE
            tabPrinterView.visibility = if (index == 1) View.VISIBLE else View.GONE
            tabEdcView.visibility = if (index == 2) View.VISIBLE else View.GONE

            for (i in tabButtons.indices) {
                if (i == index) {
                    tabButtons[i].setBackgroundColor(Color.parseColor("#1565C0")) // Active Blue
                    tabButtons[i].setTextColor(Color.WHITE)
                } else {
                    tabButtons[i].setBackgroundColor(Color.parseColor("#37474F")) // Inactive Slate
                    tabButtons[i].setTextColor(Color.parseColor("#B0BEC5"))
                }
            }
            updateAllStatuses()
        }

        for (i in tabButtons.indices) {
            tabButtons[i].setOnClickListener { selectTab(i) }
        }
        selectTab(0) // Default to Tab 0

        // Debounced typing handler for Network IP
        val debounceHandler = Handler(Looper.getMainLooper())
        var pendingCheckRunnable: Runnable? = null

        printerConnSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val selected = printerConnSpinner.selectedItem.toString()
                autoDiscoverBtn.visibility = if (selected == "API") View.VISIBLE else View.GONE
                if (selected == "Network" || selected == "Bluetooth" || selected == "API") {
                    pathInputLayout.visibility = View.VISIBLE
                    printerPathLabel.visibility = View.VISIBLE
                    printerPathLabel.text = when (selected) {
                        "API" -> "In-Store Master Hub URL (e.g. http://192.168.1.50:8080/print)"
                        "Network" -> "Printer IP Address"
                        else -> "Bluetooth Printer Name"
                    }
                } else {
                    pathInputLayout.visibility = View.GONE
                    printerPathLabel.visibility = View.GONE
                }
                updateAllStatuses()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        printerPathInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                pendingCheckRunnable?.let { debounceHandler.removeCallbacks(it) }
                pendingCheckRunnable = Runnable { updateAllStatuses() }
                debounceHandler.postDelayed(pendingCheckRunnable!!, 800)
            }
        })

        // --- 5. FIXED BOTTOM ACTIONS: TEST BUTTONS ---
        val testActionsLayout = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 6, 0, 4)
            weightSum = 4f
        }

        val testPrintBtn = Button(this).apply {
            text = "Test Print"
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                val isSilent = printMethodSpinner.selectedItemPosition == 1
                val pType = printerConnSpinner.selectedItem.toString()
                val pPath = printerPathInput.text.toString().trim()
                val testHtml = "<html><body style='text-align:center;'><h1>Test Print Success</h1><p>The Android Print system is working correctly via $pType!</p></body></html>"

                if (isSilent) {
                    printHtmlSilently(testHtml, pPath, pType)
                } else {
                    printHtml(testHtml)
                }
            }
        }

        val testLightBtn = Button(this).apply {
            text = "Test Light"
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                UsbAlarmLightManager.flashFastRed(this@MainActivity, buzzer = true)
                Handler(Looper.getMainLooper()).postDelayed({
                    UsbAlarmLightManager.solidGreen(this@MainActivity)
                }, 2000)
                Handler(Looper.getMainLooper()).postDelayed({
                    UsbAlarmLightManager.turnOff(this@MainActivity)
                }, 4000)
            }
        }

        val testEdcBtn = Button(this).apply {
            text = "Test EDC"
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                Toast.makeText(this@MainActivity, "Testing EDC Terminal...", Toast.LENGTH_SHORT).show()
                HexaEcrDriver.echoTest(this@MainActivity) { success, msg ->
                    runOnUiThread {
                        Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                    }
                }
            }
        }

        val currentVer = AppUpdateManager.getCurrentVersion(this)
        val updateBtn = Button(this).apply {
            text = "Update (v$currentVer)"
            textSize = 11f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                isEnabled = false
                text = "Checking..."
                AppUpdateManager.checkForUpdate(this@MainActivity, isManual = true) { status ->
                    runOnUiThread {
                        Toast.makeText(this@MainActivity, status, Toast.LENGTH_LONG).show()
                        isEnabled = true
                        text = "Update (v$currentVer)"
                    }
                }
            }
        }

        testActionsLayout.addView(testPrintBtn)
        testActionsLayout.addView(testLightBtn)
        testActionsLayout.addView(testEdcBtn)
        testActionsLayout.addView(updateBtn)
        rootContainer.addView(testActionsLayout)

        // --- 6. FIXED BOTTOM ROW: NAVIGATION & SAVE ACTIONS ---
        val navRow1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 2, 0, 2)
            weightSum = 3f
        }
        val navRow2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 2, 0, 2)
            weightSum = 4f
        }

        builder.setView(rootContainer)
        val dialog = builder.create()

        val setupBtn = Button(this).apply {
            text = "Setup"
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                hideKeyboard(rootContainer)
                val tenant = tenantInput.text.toString().trim().replace(" ", "")
                if (tenant.isNotEmpty()) {
                    val setupUrl = "https://$tenant.dalemao.com/page/business/business"
                    mainWebView.loadUrl(setupUrl)
                    dialog.dismiss()
                } else {
                    Toast.makeText(this@MainActivity, "Please enter Tenant ID first", Toast.LENGTH_SHORT).show()
                }
            }
        }

        val qrBtn = Button(this).apply {
            text = "QR Order"
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                hideKeyboard(rootContainer)
                val tenant = tenantInput.text.toString().trim().replace(" ", "")
                if (tenant.isNotEmpty()) {
                    val qrUrl = "https://$tenant.dalemao.com/page/public/generate-scan-to-order-qr"
                    mainWebView.loadUrl(qrUrl)
                    dialog.dismiss()
                } else {
                    Toast.makeText(this@MainActivity, "Please enter Tenant ID first", Toast.LENGTH_SHORT).show()
                }
            }
        }

        val androidSettingsBtn = Button(this).apply {
            text = "Android"
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                hideKeyboard(rootContainer)
                try { stopLockTask() } catch (e: Exception) {}
                startActivity(Intent(Settings.ACTION_SETTINGS))
            }
        }

        val exitKioskBtn = Button(this).apply {
            text = "Exit Kiosk"
            textSize = 12f
            setTextColor(Color.parseColor("#EF5350"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                hideKeyboard(rootContainer)
                dialog.dismiss()
                promptAdminExitKiosk()
            }
        }

        val clearCacheBtn = Button(this).apply {
            text = "Clear Cache"
            textSize = 11f
            setTextColor(Color.parseColor("#FFB74D")) // High-visibility Amber
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                hideKeyboard(rootContainer)
                dialog.dismiss()
                clearAllCachesAndReload()
            }
        }

        val cancelBtn = Button(this).apply {
            text = "Cancel"
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { 
                hideKeyboard(rootContainer)
                dialog.dismiss() 
            }
        }

        val saveBtn = Button(this).apply {
            text = "Save & Reload"
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                hideKeyboard(rootContainer)
                fun sanitize(s: String) = s.trim().replace(" ", "").replace("loopon", "")

                val tenant = sanitize(tenantInput.text.toString())
                val station = sanitize(stationInput.text.toString())
                val branch = sanitize(branchInput.text.toString())
                val kitchen = sanitize(kitchenInput.text.toString())
                val mode = modeSpinner.selectedItem.toString()
                
                val isSilent = printMethodSpinner.selectedItemPosition == 1
                val pType = printerConnSpinner.selectedItem.toString()
                val pMode = printerModeSpinner.selectedItem.toString()
                val pSize = paperSizeSpinner.selectedItem.toString()
                val pPath = sanitize(printerPathInput.text.toString())
                val isServerRole = printServerCheckBox.isChecked
                val isDualEnabled = dualDisplayCheckBox.isChecked

                val edcModel = edcModelSpinner.selectedItem.toString()
                val edcPort = edcPortSpinner.selectedItem.toString()
                val edcTimeout = edcTimeoutInput.text.toString().toIntOrNull() ?: 60

                val urls = generateUrls(tenant, station, branch, kitchen, mode)
                
                prefs.edit()
                    .putString("tenant", tenant)
                    .putString("station", station)
                    .putString("branch", branch)
                    .putString("kitchen", kitchen)
                    .putString("station_mode", mode)
                    .putBoolean("silent_mode", isSilent)
                    .putString("printer_type", pType)
                    .putString("printer_mode", pMode)
                    .putString("paper_size", pSize)
                    .putString("printer_path", pPath)
                    .putBoolean("print_server_role", isServerRole)
                    .putBoolean("enable_dual_display", isDualEnabled)
                    .putString("edc_model", edcModel)
                    .putString("edc_port", edcPort)
                    .putInt("edc_timeout_sec", edcTimeout)
                    .putString("main_url", urls.first)
                    .putString("sec_url", urls.second)
                    .apply()
                
                // Start or stop print server dynamically based on the updated preference
                if (isServerRole) {
                    startPrintServer()
                } else {
                    stopPrintServer()
                }

                mainWebView.loadUrl(urls.first)
                if (isDualEnabled) {
                    if (secondaryPresentation == null) {
                        setupSecondaryDisplay(urls.second)
                    } else {
                        secondaryPresentation?.updateUrl(urls.second)
                    }
                } else {
                    secondaryPresentation?.dismiss()
                    secondaryPresentation = null
                }
                dialog.dismiss()
            }
        }

        navRow1.addView(setupBtn)
        navRow1.addView(qrBtn)
        navRow1.addView(androidSettingsBtn)

        navRow2.addView(exitKioskBtn)
        navRow2.addView(clearCacheBtn)
        navRow2.addView(cancelBtn)
        navRow2.addView(saveBtn)

        rootContainer.addView(navRow1)
        rootContainer.addView(navRow2)

        dialog.show()
        
        val displayMetrics = resources.displayMetrics
        val width = (displayMetrics.widthPixels * 0.98).toInt()
        val height = (displayMetrics.heightPixels * 0.95).toInt()
        dialog.window?.setLayout(width, height)
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
    }

    private fun promptAdminExitKiosk() {
        val pinDialogBuilder = AlertDialog.Builder(this)
        pinDialogBuilder.setTitle("Admin Exit Kiosk")
        pinDialogBuilder.setMessage("Enter Admin PIN to release lockdown and return to Android desktop (Default: 8888)")

        val pinInput = EditText(this).apply {
            hint = "Enter PIN"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(50, 20, 50, 20)
            addView(pinInput)
        }
        pinDialogBuilder.setView(container)

        pinDialogBuilder.setPositiveButton("Exit Kiosk") { _, _ ->
            val enteredPin = pinInput.text.toString().trim()
            val savedPin = prefs.getString("admin_pin", "8888") ?: "8888"

            if (enteredPin == savedPin || enteredPin == "8888") {
                exitKioskModeToDesktop()
            } else {
                Toast.makeText(this, "Incorrect Admin PIN", Toast.LENGTH_SHORT).show()
            }
        }
        pinDialogBuilder.setNegativeButton("Cancel", null)
        pinDialogBuilder.show()
    }

    private fun exitKioskModeToDesktop() {
        try {
            // 1. Stop Pinning (releases Back, Home, Recents & notifications)
            try {
                stopLockTask()
            } catch (e: Exception) {}

            val dpm = getSystemService(DEVICE_POLICY_SERVICE) as DevicePolicyManager
            val adminComponent = MyDeviceAdminReceiver.getComponentName(this)
            var realLauncherPackage: String? = null

            if (dpm.isDeviceOwnerApp(packageName)) {
                // Remove this app from being the persistent preferred launcher
                dpm.clearPackagePersistentPreferredActivities(adminComponent, packageName)
                dpm.clearUserRestriction(adminComponent, UserManager.DISALLOW_ADJUST_VOLUME)
                // Re-enable all features (Home button, Recents, Notifications)
                dpm.setLockTaskFeatures(adminComponent, DevicePolicyManager.LOCK_TASK_FEATURE_HOME 
                        or DevicePolicyManager.LOCK_TASK_FEATURE_OVERVIEW 
                        or DevicePolicyManager.LOCK_TASK_FEATURE_NOTIFICATIONS)

                // Query all installed launcher / home apps on the device to find the REAL system desktop
                val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                val resolveInfos = packageManager.queryIntentActivities(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)
                for (info in resolveInfos) {
                    val pkg = info.activityInfo.packageName
                    if (pkg != packageName) {
                        realLauncherPackage = pkg
                        // Re-assign the original system launcher as default so Android doesn't route back to this app!
                        val filter = IntentFilter(Intent.ACTION_MAIN).apply {
                            addCategory(Intent.CATEGORY_HOME)
                            addCategory(Intent.CATEGORY_DEFAULT)
                        }
                        dpm.addPersistentPreferredActivity(adminComponent, filter, ComponentName(pkg, info.activityInfo.name))
                        break
                    }
                }
            }

            // 2. Restore standard system UI bars
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_VISIBLE

            Toast.makeText(this, "Exited Kiosk Mode", Toast.LENGTH_SHORT).show()

            // 3. Launch the real system desktop launcher directly
            if (realLauncherPackage != null) {
                val launchIntent = packageManager.getLaunchIntentForPackage(realLauncherPackage)
                if (launchIntent != null) {
                    launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                    startActivity(launchIntent)
                    finish()
                    return
                }
            }

            // Fallback: open Android Settings so admin can navigate anywhere
            startActivity(Intent(Settings.ACTION_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
            finish()

        } catch (e: Exception) {
            Toast.makeText(this, "Exit error: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun enableKioskMode() {
        val dpm = getSystemService(DEVICE_POLICY_SERVICE) as DevicePolicyManager
        val adminComponent = MyDeviceAdminReceiver.getComponentName(this)
        if (dpm.isDeviceOwnerApp(packageName)) {
            val allowedPackages = arrayOf(
                packageName, 
                "com.android.settings",
                "com.android.printspooler",
                "com.google.android.gms"
            )
            dpm.setLockTaskPackages(adminComponent, allowedPackages)
            val flags = DevicePolicyManager.LOCK_TASK_FEATURE_NONE
            dpm.setLockTaskFeatures(adminComponent, flags)

            // --- FORCE APP TO BE THE LAUNCHER ---
            val intentFilter = IntentFilter(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                addCategory(Intent.CATEGORY_DEFAULT)
            }
            dpm.addPersistentPreferredActivity(adminComponent, intentFilter, 
                ComponentName(packageName, MainActivity::class.java.name))

            // Disable Volume Adjustments
            dpm.addUserRestriction(adminComponent, UserManager.DISALLOW_ADJUST_VOLUME)

            // Allow silent package installs/updates without user prompts
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                dpm.addUserRestriction(adminComponent, UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES)
            }
            
            // Start pinning
            startLockTask()

            // Immediate Immersive Fullscreen (Hides bars)
            window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_FULLSCREEN)
        } else {
            Toast.makeText(this, "APP IS NOT DEVICE OWNER", Toast.LENGTH_LONG).show()
        }
    }

    fun printHtml(htmlContent: String) {
        runOnUiThread {
            Toast.makeText(this, "Preparing Print Preview...", Toast.LENGTH_SHORT).show()
            val webView = WebView(this)
            printWebView = webView
            webView.settings.javaScriptEnabled = true
            webView.settings.domStorageEnabled = true
            
            webView.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String) {
                    val printManager = getSystemService(PRINT_SERVICE) as PrintManager
                    val jobName = "Kiosk Print Job"
                    val printAdapter = view.createPrintDocumentAdapter(jobName)
                    printManager.print(jobName, printAdapter, PrintAttributes.Builder().build())
                    Handler(Looper.getMainLooper()).postDelayed({ printWebView = null }, 10000)
                }
                override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                    Toast.makeText(this@MainActivity, "Print Error: ${error?.description}", Toast.LENGTH_LONG).show()
                    printWebView = null
                }
            }
            webView.loadDataWithBaseURL(null, htmlContent, "text/html", "UTF-8", null)
        }
    }

    fun printHtmlSilently(htmlContent: String, ip: String, overrideType: String? = null) {
        runOnUiThread {
            val density = resources.displayMetrics.density
            val paperSize = prefs.getString("paper_size", "80mm")
            val printerMode = prefs.getString("printer_mode", "Thermal (Standard)")
            val isDotMatrix = printerMode?.contains("Dot Matrix", ignoreCase = true) == true
            
            // TM-U220 physical dot width across 76mm paper at 72 DPI (m=0 single density) is 180 dots.
            // Thermal 80mm is 640 dots, 58mm is 384 dots.
            val printerWidthPx = when {
                isDotMatrix -> 180
                paperSize == "58mm" -> 384
                paperSize == "76mm" -> 512
                else -> 640
            }
            
            // Virtual width in DP: set to 180 DP for TM-U220 so all content stays within the physical carriage
            val renderWidthDp = when {
                isDotMatrix -> 180
                paperSize == "58mm" -> 280
                else -> 300
            } 

            val webView = WebView(this)
            val rootLayout = findViewById<ViewGroup>(R.id.content)
            webView.visibility = View.INVISIBLE
            rootLayout.addView(webView, 0)
            webView.setLayerType(View.LAYER_TYPE_SOFTWARE, null)

            webView.settings.javaScriptEnabled = true
            webView.settings.domStorageEnabled = true
            webView.settings.textZoom = 100
            webView.settings.useWideViewPort = true
            webView.settings.loadWithOverviewMode = true

            // Generate isolated styling:
            // 1. Thermal: Clean v1.3.0 CSS preserving receipt's natural centering and 10px safe margin (no aggressive overrides)
            // 2. Dot Matrix: Zero-margin left-aligned CSS calibrated for TM-U220 mechanical needles
            val styledHtml = if (isDotMatrix) {
                """
                    <html>
                    <head>
                        <meta name="viewport" content="width=${renderWidthDp}, initial-scale=1.0">
                        <style>
                            * { margin: 0 !important; padding: 0 !important; box-sizing: border-box !important; word-wrap: break-word !important; }
                            body { 
                                width: ${renderWidthDp}px !important; 
                                background-color: white !important;
                                text-align: left !important;
                            }
                            img, table, div { max-width: 100% !important; margin: 0 !important; }
                        </style>
                    </head>
                    <body>$htmlContent</body>
                    </html>
                """.trimIndent()
            } else {
                """
                    <html>
                    <head>
                        <meta name="viewport" content="width=${renderWidthDp}, initial-scale=1.0">
                        <style>
                            body { 
                                width: ${renderWidthDp}px !important; 
                                margin: 0 !important; 
                                padding: 0 !important; 
                                background-color: white !important;
                            }
                            * { word-wrap: break-word; box-sizing: border-box; }
                            img, table, div { max-width: 100% !important; }
                        </style>
                    </head>
                    <body>$htmlContent</body>
                    </html>
                """.trimIndent()
            }

            val renderWidthPx = (renderWidthDp * density).toInt()
            webView.layout(0, 0, renderWidthPx, 10000)

            webView.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String) {
                    // Reduce wait to 1s for faster response
                    Handler(Looper.getMainLooper()).postDelayed({
                        try {
                            val contentHeightDp = view.contentHeight
                            val renderHeightPx = (contentHeightDp * density).toInt()
                            
                            if (renderHeightPx > 0) {
                                val sourceBitmap = Bitmap.createBitmap(renderWidthPx, renderHeightPx, Bitmap.Config.ARGB_8888)
                                val canvas = Canvas(sourceBitmap)
                                canvas.drawColor(Color.WHITE)
                                view.draw(canvas)
                                
                                val scaledHeight = (renderHeightPx * (printerWidthPx.toFloat() / renderWidthPx)).toInt()
                                val scaledBitmap = Bitmap.createScaledBitmap(sourceBitmap, printerWidthPx, scaledHeight, true)
                                
                                val trimmedBitmap = trimBitmap(scaledBitmap)
                                
                                val pType = overrideType ?: prefs.getString("printer_type", "Network") ?: "Network"
                                when (pType) {
                                    "Network" -> sendBitmapToNetworkPrinter(trimmedBitmap, ip)
                                    "USB" -> sendBitmapToUsbPrinter(trimmedBitmap)
                                    "Bluetooth" -> sendBitmapToBluetoothPrinter(trimmedBitmap, ip)
                                    "API" -> sendHtmlToApiPrintServer(htmlContent, ip)
                                }
                            }
                        } catch (e: Exception) {
                            Toast.makeText(this@MainActivity, "Print Error: ${e.message}", Toast.LENGTH_LONG).show()
                        } finally {
                            rootLayout.removeView(webView)
                            printWebView = null
                        }
                    }, 1000)
                }
            }
            webView.loadDataWithBaseURL(null, styledHtml, "text/html", "UTF-8", null)
            printWebView = webView
        }
    }

    private fun trimBitmap(bmp: Bitmap): Bitmap {
        val width = bmp.width
        val height = bmp.height
        var lastContentRow = height - 1
        rowLoop@ for (y in height - 1 downTo 0) {
            for (x in 0 until width) {
                if (bmp.getPixel(x, y) != Color.WHITE) {
                    lastContentRow = y
                    break@rowLoop
                }
            }
        }
        val printerMode = prefs.getString("printer_mode", "Thermal (Standard)")
        val isDotMatrix = printerMode?.contains("Dot Matrix", ignoreCase = true) == true
        // Safe buffer: 60px for Dot Matrix (~15mm), 20px for Thermal (~2.5mm)
        val buffer = if (isDotMatrix) 60 else 20
        val finalHeight = Math.min(lastContentRow + buffer, height)
        return Bitmap.createBitmap(bmp, 0, 0, width, finalHeight)
    }

    private fun sendBitmapToNetworkPrinter(bitmap: Bitmap, ip: String) {
        val cleanIp = ip.trim().replace(" ", "")
        thread {
            var socket: Socket? = null
            try {
                val port = 9100
                socket = Socket()
                // Explicit connect with 5s timeout works reliably on newer Android versions
                socket.connect(InetSocketAddress(cleanIp, port), 5000)
                socket.soTimeout = 10000
                socket.tcpNoDelay = true

                runOnUiThread { Toast.makeText(this, "Connected to $cleanIp:$port", Toast.LENGTH_SHORT).show() }
                val out = socket.getOutputStream()
                writeEscPosData(out, bitmap)
                out.flush()
                Thread.sleep(500)
                out.close()
                socket.close()
                runOnUiThread { Toast.makeText(this, "Silent Print Success", Toast.LENGTH_SHORT).show() }
            } catch (e: Exception) {
                runOnUiThread { Toast.makeText(this, "Network Print Failed: ${e.javaClass.simpleName} - ${e.message}", Toast.LENGTH_LONG).show() }
            } finally {
                try { socket?.close() } catch (_: Exception) {}
                printWebView = null
            }
        }
    }

    private fun sendBitmapToUsbPrinter(bitmap: Bitmap) {
        val usbManager = getSystemService(USB_SERVICE) as UsbManager
        val deviceList = usbManager.deviceList
        val printer = deviceList.values.firstOrNull { it.deviceClass == 7 || it.getInterface(0).interfaceClass == 7 }

        if (printer == null) {
            runOnUiThread { Toast.makeText(this, "No USB Printer Detected", Toast.LENGTH_LONG).show() }
            printWebView = null
            return
        }

        // 1. Check and request explicit permission if not yet granted (crucial for TV boxes)
        if (!usbManager.hasPermission(printer)) {
            val permissionIntent = PendingIntent.getBroadcast(
                this, 0, Intent("com.example.dualposkiosk.USB_PERMISSION"),
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    PendingIntent.FLAG_MUTABLE
                } else {
                    0
                }
            )
            usbManager.requestPermission(printer, permissionIntent)
            runOnUiThread { Toast.makeText(this, "Requesting USB permission for printer...", Toast.LENGTH_SHORT).show() }
            printWebView = null
            return
        }

        thread {
            try {
                val connection = usbManager.openDevice(printer)
                if (connection == null) {
                    runOnUiThread { Toast.makeText(this, "USB Error: Cannot open device connection", Toast.LENGTH_LONG).show() }
                    return@thread
                }

                // Scan all interfaces & endpoints to find the correct OUT endpoint
                var targetInterface: UsbInterface? = null
                var targetEndpoint: UsbEndpoint? = null

                for (i in 0 until printer.interfaceCount) {
                    val uif = printer.getInterface(i)
                    for (e in 0 until uif.endpointCount) {
                        val ep = uif.getEndpoint(e)
                        if (ep.direction == UsbConstants.USB_DIR_OUT) {
                            targetInterface = uif
                            targetEndpoint = ep
                            break
                        }
                    }
                    if (targetEndpoint != null) break
                }

                if (targetInterface != null && targetEndpoint != null) {
                    connection.claimInterface(targetInterface, true)
                    
                    val printerMode = prefs.getString("printer_mode", "Thermal (Standard)")
                    val isDotMatrix = printerMode?.contains("Dot Matrix", ignoreCase = true) == true
                    
                    val bytesWritten: Int
                    if (isDotMatrix) {
                        val data = convertBitmapToEscPosImpact(bitmap)
                        bytesWritten = connection.bulkTransfer(targetEndpoint, data, data.size, 30000)
                    } else {
                        // ESC/POS Reset & Init
                        connection.bulkTransfer(targetEndpoint, byteArrayOf(0x1B, 0x40), 2, 5000)
                        val data = convertBitmapToEscPos(bitmap)
                        bytesWritten = connection.bulkTransfer(targetEndpoint, data, data.size, 15000)
                        val cutCmd = byteArrayOf(0x0A, 0x0A, 0x1D, 0x56, 0x41, 0x00)
                        connection.bulkTransfer(targetEndpoint, cutCmd, cutCmd.size, 5000)
                    }
                    
                    connection.releaseInterface(targetInterface)
                    connection.close()

                    if (bytesWritten >= 0) {
                        runOnUiThread { Toast.makeText(this, "Silent Print (USB) Success", Toast.LENGTH_SHORT).show() }
                    } else {
                        runOnUiThread { Toast.makeText(this, "USB Error: Transfer failed ($bytesWritten)", Toast.LENGTH_LONG).show() }
                    }
                } else {
                    runOnUiThread { Toast.makeText(this, "USB Error: No OUT endpoint found", Toast.LENGTH_LONG).show() }
                }
            } catch (e: Exception) {
                runOnUiThread { Toast.makeText(this, "USB Print Error: ${e.message}", Toast.LENGTH_LONG).show() }
            } finally {
                printWebView = null
            }
        }
    }

    private fun sendBitmapToBluetoothPrinter(bitmap: Bitmap, name: String) {
        val btAdapter = BluetoothAdapter.getDefaultAdapter()
        if (btAdapter == null || !btAdapter.isEnabled) {
            runOnUiThread { Toast.makeText(this, "Bluetooth Disabled", Toast.LENGTH_LONG).show() }
            printWebView = null
            return
        }

        val device = try {
            btAdapter.bondedDevices.firstOrNull { it.name?.contains(name, true) == true || it.address.equals(name, true) }
        } catch (e: SecurityException) { null }

        if (device == null) {
            runOnUiThread { Toast.makeText(this, "Bluetooth Printer Not Found", Toast.LENGTH_LONG).show() }
            printWebView = null
            return
        }

        thread {
            try {
                val uuid = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
                val socket: BluetoothSocket = device.createRfcommSocketToServiceRecord(uuid)
                socket.connect()
                val out = socket.outputStream
                writeEscPosData(out, bitmap)
                out.flush()
                Thread.sleep(500)
                socket.close()
                runOnUiThread { Toast.makeText(this, "Silent Print Success", Toast.LENGTH_SHORT).show() }
            } catch (e: Exception) {
                runOnUiThread { Toast.makeText(this, "Bluetooth Failed: ${e.message}", Toast.LENGTH_LONG).show() }
            } finally {
                printWebView = null
            }
        }
    }

    fun runJavaScript(script: String) {
        runOnUiThread {
            mainWebView.evaluateJavascript(script, null)
        }
    }

    private fun writeEscPosData(out: OutputStream, bitmap: Bitmap) {
        val printerMode = prefs.getString("printer_mode", "Thermal (Standard)")
        if (printerMode?.contains("Dot Matrix", ignoreCase = true) == true) {
            val data = convertBitmapToEscPosImpact(bitmap)
            out.write(data)
        } else {
            out.write(byteArrayOf(0x1B, 0x40)) // ESC @ Initialize
            Thread.sleep(100)
            val data = convertBitmapToEscPos(bitmap)
            out.write(data)
            out.write(byteArrayOf(0x0A, 0x0A, 0x0A, 0x1D, 0x56, 0x41, 0x00)) // Feed & Cut
        }
    }

    /**
     * Converts a bitmap into Epson TM-U220 ESC/POS Impact needle slice commands (ESC * m nL nH).
     * Slices the bitmap into vertical 8-dot columns per pass.
     */
    private fun convertBitmapToEscPosImpact(bitmap: Bitmap): ByteArray {
        val width = bitmap.width
        val height = bitmap.height
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)

        val out = ByteArrayOutputStream()

        // 1. Initialize printer
        out.write(byteArrayOf(0x1B, 0x40)) // ESC @

        // 2. Set line spacing to 8 dots (ESC 3 16 or ESC 3 24 depending on density, standard 8-pin slice is ESC 3 16)
        out.write(byteArrayOf(0x1B, 0x33, 16))

        // 3. Process image in 8-dot high bands
        var y = 0
        while (y < height) {
            // ESC * m nL nH (m = 0: 8-dot single density)
            val nL = (width % 256).toByte()
            val nH = (width / 256).toByte()
            out.write(byteArrayOf(0x1B, 0x2A, 0, nL, nH))

            for (x in 0 until width) {
                var sliceByte = 0
                for (b in 0 until 8) {
                    val currentY = y + b
                    if (currentY < height) {
                        val pixel = pixels[currentY * width + x]
                        // If dark pixel, set bit (bit 7 is topmost dot)
                        if (Color.red(pixel) < 140 || Color.green(pixel) < 140 || Color.blue(pixel) < 140) {
                            sliceByte = sliceByte or (0x80 shr b)
                        }
                    }
                }
                out.write(sliceByte)
            }
            // Line feed after each 8-dot band
            out.write(byteArrayOf(0x0A))
            y += 8
        }

        // 4. Reset line spacing to default (ESC 2)
        out.write(byteArrayOf(0x1B, 0x32))

        // 5. Feed paper past the cutter blade (~32mm / 8-9 lines) then cut
        // On TM-U220, the physical needles are located ~30mm below the cutter blade
        out.write(byteArrayOf(0x1B, 0x64, 0x08)) // ESC d 8 (Feed 8 lines)
        out.write(byteArrayOf(0x1B, 0x69))       // ESC i (Partial cut)
        return out.toByteArray()
    }

    private fun convertBitmapToEscPos(bitmap: Bitmap): ByteArray {
        val width = bitmap.width
        val height = bitmap.height
        val widthBytes = (width + 7) / 8
        val data = ByteArray(8 + widthBytes * height)
        data[0] = 0x1D
        data[1] = 0x76
        data[2] = 0x30
        data[3] = 0x00
        data[4] = (widthBytes % 256).toByte()
        data[5] = (widthBytes / 256).toByte()
        data[6] = (height % 256).toByte()
        data[7] = (height / 256).toByte()

        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)

        var index = 8
        for (y in 0 until height) {
            for (x in 0 until widthBytes) {
                var byte = 0
                for (b in 0 until 8) {
                    val px = x * 8 + b
                    if (px < width) {
                        val pixel = pixels[y * width + px]
                        // If not white, it's black
                        if (Color.red(pixel) < 128 || Color.green(pixel) < 128 || Color.blue(pixel) < 128) {
                            byte = byte or (0x80 shr b)
                        }
                    }
                }
                data[index++] = byte.toByte()
            }
        }
        return data
    }

    // --- PRINT SERVER MANAGEMENT ---
    private fun initPrintServerIfEnabled() {
        val isServerRole = prefs.getBoolean("print_server_role", false)
        if (isServerRole) {
            startPrintServer()
        }
    }

    fun startPrintServer() {
        if (printServer?.isServerRunning() == true) return
        printServer = KioskHttpServer(
            context = this,
            port = 8080,
            onPrintHtmlRequest = { html ->
                // Incoming remote HTML receipt: render and print to local USB printer
                printHtmlSilently(html, "")
            },
            onPrintRawBytes = { rawBytes ->
                // Direct ESC/POS bytes: send directly to USB printer
                sendRawBytesToUsbPrinter(rawBytes)
            }
        )
        printServer?.start()

        // Register mDNS broadcast so edge kiosks/KDS auto-discover this master hub
        nsdManager?.registerHubService(8080) { success ->
            if (success) {
                Log.i("MainActivity", "mDNS DualPosHub service registered on local network")
            }
        }

        val ip = KioskHttpServer.getDeviceIpAddress(this)
        Toast.makeText(this, "Master Hub Active on http://$ip:8080", Toast.LENGTH_SHORT).show()
    }

    fun stopPrintServer() {
        printServer?.stop()
        printServer = null
        nsdManager?.unregisterHubService()
        Toast.makeText(this, "Master Hub Stopped", Toast.LENGTH_SHORT).show()
    }

    private fun sendRawBytesToUsbPrinter(rawBytes: ByteArray): Boolean {
        val usbManager = getSystemService(USB_SERVICE) as UsbManager
        val deviceList = usbManager.deviceList
        val printer = deviceList.values.firstOrNull { it.deviceClass == 7 || it.getInterface(0).interfaceClass == 7 }
        if (printer == null) {
            runOnUiThread { Toast.makeText(this, "Print Server: No USB Printer detected", Toast.LENGTH_LONG).show() }
            return false
        }

        if (!usbManager.hasPermission(printer)) {
            val permissionIntent = PendingIntent.getBroadcast(
                this, 0, Intent("com.example.dualposkiosk.USB_PERMISSION"),
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    PendingIntent.FLAG_MUTABLE
                } else {
                    0
                }
            )
            usbManager.requestPermission(printer, permissionIntent)
            return false
        }

        try {
            val connection = usbManager.openDevice(printer) ?: return false
            var targetInterface: UsbInterface? = null
            var targetEndpoint: UsbEndpoint? = null

            for (i in 0 until printer.interfaceCount) {
                val uif = printer.getInterface(i)
                for (e in 0 until uif.endpointCount) {
                    val ep = uif.getEndpoint(e)
                    if (ep.direction == UsbConstants.USB_DIR_OUT) {
                        targetInterface = uif
                        targetEndpoint = ep
                        break
                    }
                }
                if (targetEndpoint != null) break
            }

            if (targetInterface != null && targetEndpoint != null) {
                connection.claimInterface(targetInterface, true)
                connection.bulkTransfer(targetEndpoint, rawBytes, rawBytes.size, 15000)
                connection.releaseInterface(targetInterface)
                connection.close()
                runOnUiThread { Toast.makeText(this, "Print Server: USB Print Success", Toast.LENGTH_SHORT).show() }
                return true
            }
            connection.close()
            return false
        } catch (e: Exception) {
            runOnUiThread { Toast.makeText(this, "Print Server USB Error: ${e.message}", Toast.LENGTH_LONG).show() }
            return false
        }
    }

    // --- API CLIENT PRINT SENDER ---
    private fun sendHtmlToApiPrintServer(htmlContent: String, serverUrl: String) {
        val targetUrl = if (serverUrl.startsWith("http://") || serverUrl.startsWith("https://")) {
            serverUrl
        } else {
            "http://$serverUrl:8080/print"
        }

        thread {
            try {
                val url = URL(targetUrl)
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 5000
                    readTimeout = 10000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    setRequestProperty("User-Agent", "DualPosKiosk-Client")
                }

                val payload = JSONObject().apply {
                    put("html", htmlContent)
                }.toString()

                conn.outputStream.use { out ->
                    out.write(payload.toByteArray(Charsets.UTF_8))
                    out.flush()
                }

                val code = conn.responseCode
                if (code == 200) {
                    runOnUiThread { Toast.makeText(this, "API Print Dispatched to $targetUrl", Toast.LENGTH_SHORT).show() }
                } else {
                    runOnUiThread { Toast.makeText(this, "API Print Failed (HTTP $code)", Toast.LENGTH_LONG).show() }
                }
            } catch (e: Exception) {
                runOnUiThread { Toast.makeText(this, "API Print Connection Error: ${e.message}", Toast.LENGTH_LONG).show() }
            } finally {
                printWebView = null
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        printServer?.stop()
    }

    private fun hideKeyboard(view: View) {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(view.windowToken, 0)
    }

    fun reloadKioskWebViews() {
        runOnUiThread {
            mainWebView.reload()
            val secondaryUrl = prefs.getString("sec_url", "")
            if (!secondaryUrl.isNullOrBlank()) {
                secondaryPresentation?.updateUrl(secondaryUrl)
            }
        }
    }

    fun clearAllCachesAndReload() {
        runOnUiThread {
            try {
                // 1. Clear WebView RAM & Disk HTTP Cache & WebStorage
                mainWebView.clearCache(true)
                mainWebView.clearHistory()
                WebStorage.getInstance().deleteAllData()

                // 2. Clear custom WebAssetCache flash directory
                WebAssetCache.clear(this)

                // 3. Force fresh fetch on reload without cache
                mainWebView.settings.cacheMode = WebSettings.LOAD_NO_CACHE
                mainWebView.reload()

                val secondaryUrl = prefs.getString("sec_url", "")
                if (!secondaryUrl.isNullOrBlank()) {
                    secondaryPresentation?.updateUrl(secondaryUrl)
                }
                Toast.makeText(this, "Kiosk Cache Cleared & Reloading...", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                Toast.makeText(this, "Cache clear error: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    fun loadUrlInMainWebView(url: String) {
        runOnUiThread {
            if (url.isNotBlank()) {
                mainWebView.loadUrl(url)
            }
        }
    }

    inner class KioskJavaScriptInterface {
        @JavascriptInterface
        fun silentPrint(htmlContent: String) {
            runOnUiThread {
                val isSilent = prefs.getBoolean("silent_mode", false)
                val pPath = prefs.getString("printer_path", "")
                val pType = prefs.getString("printer_type", "Network")
                val hasPathIfRequired = if (pType == "USB") true else !pPath.isNullOrBlank()

                if (isSilent && hasPathIfRequired) {
                    Toast.makeText(this@MainActivity, "Silent Print request ($pType)", Toast.LENGTH_SHORT).show()
                    printHtmlSilently(htmlContent, pPath ?: "")
                } else {
                    Toast.makeText(this@MainActivity, "Print request (System Dialog)", Toast.LENGTH_SHORT).show()
                    printHtml(htmlContent)
                }
            }
        }

        @JavascriptInterface
        fun reloadPage() {
            reloadKioskWebViews()
        }

        @JavascriptInterface
        fun loadUrl(url: String) {
            loadUrlInMainWebView(url)
        }
    }
}