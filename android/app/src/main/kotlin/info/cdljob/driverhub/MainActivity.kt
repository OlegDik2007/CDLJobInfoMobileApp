package info.cdljob.driverhub

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.provider.Settings
import android.app.NotificationManager
import android.view.View
import android.view.WindowInsets
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import android.webkit.WebResourceError
import android.widget.Button
import android.widget.TextView
import android.view.Gravity
import android.view.ContextThemeWrapper
import android.view.Menu
import android.view.MenuItem
import android.webkit.GeolocationPermissions
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import android.widget.LinearLayout
import android.widget.Toolbar
import android.util.Log
import com.google.firebase.messaging.FirebaseMessaging
import androidx.core.content.FileProvider
import java.io.File

class MainActivity : Activity() {

    companion object {
        private const val APP_URL = "https://cdljob.info/mobile-app/"
        private const val NEWS_URL = "https://cdljob.info/mobile-app/#newsSec"
        private const val LOCATION_REQUEST = 101
        private const val NOTIFICATION_REQUEST = 102
        private const val FILE_CHOOSER_REQUEST = 103
        private const val BACKGROUND_LOCATION_REQUEST = 104
        private const val MONITOR_PREF = "cdl_road_monitoring_enabled"
    }

    private lateinit var webView: WebView
    private lateinit var offlinePanel: LinearLayout
    private var failedUrl: String? = null
    private var backCallback: OnBackInvokedCallback? = null
    private var pendingGeoCallback: GeolocationPermissions.Callback? = null
    private var pendingGeoOrigin: String? = null
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var cameraImageUri: Uri? = null
    private var pendingLocalNotificationTest = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.statusBarColor = Color.rgb(7, 17, 31)
        window.navigationBarColor = Color.rgb(6, 16, 27)

        webView = WebView(this).apply {
            setBackgroundColor(Color.rgb(7, 17, 31))
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        // A real native toolbar exposes News and the overflow options under NoActionBar.
        val toolbar = Toolbar(ContextThemeWrapper(this, android.R.style.ThemeOverlay_Material_Dark_ActionBar)).apply {
            title = getString(R.string.app_name)
            setTitleTextColor(Color.WHITE)
            setBackgroundColor(Color.rgb(7, 17, 31))
        }
        val toolbarHeight = (52 * resources.displayMetrics.density).toInt()
        offlinePanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            setBackgroundColor(Color.rgb(7, 17, 31))
            val spacing = (24 * resources.displayMetrics.density).toInt()
            setPadding(spacing, spacing, spacing, spacing)
            addView(TextView(this@MainActivity).apply {
                text = "Unable to load CDL Hub. Check your connection and try again."
                setTextColor(Color.WHITE)
                textSize = 16f
                gravity = Gravity.CENTER
            })
            addView(Button(this@MainActivity).apply {
                text = "Retry"
                setOnClickListener {
                    val url = failedUrl ?: APP_URL
                    failedUrl = null
                    offlinePanel.visibility = View.GONE
                    webView.visibility = View.VISIBLE
                    webView.loadUrl(url)
                }
            })
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(toolbar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, toolbarHeight))
            addView(webView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(offlinePanel, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        if (Build.VERSION.SDK_INT >= 35) {
            container.setOnApplyWindowInsetsListener { view, insets ->
                val safe = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
                view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
                WindowInsets.CONSUMED
            }
        }
        setContentView(container)
        container.requestApplyInsets()
        setActionBar(toolbar)
        if (Build.VERSION.SDK_INT >= 33) {
            val callback = OnBackInvokedCallback { handleBackNavigation() }
            backCallback = callback
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback)
        }

        configureWebView()
        handleMigrationIntent(intent)
        // The high-priority channel must exist before FCM posts background notifications.
        CdlFirebaseMessagingService.ensureAlertChannel(this)
        initializePush()
        requestNotificationPermissionIfNeeded()
        startRoadTrackingIfAllowed()

        if (savedInstanceState == null) {
            webView.loadUrl(if (shouldOpenAlerts(intent)) "$APP_URL#alerts" else APP_URL)
        } else {
            webView.restoreState(savedInstanceState)
        }
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.add(0, 2001, 0, NativeLanguage.t(this, "menu_news")).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        menu.add(0, 2002, 1, NativeLanguage.t(this, "menu_road_hub"))
        menu.add(0, 2003, 2, NativeLanguage.t(this, "menu_driver_health"))
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        val destination = when (item.itemId) {
            2001 -> NEWS_URL
            2002 -> APP_URL
            2003 -> "${APP_URL}#healthSec"
            else -> return super.onOptionsItemSelected(item)
        }
        webView.loadUrl(destination)
        return true
    }

    private fun shouldOpenAlerts(intent: Intent?): Boolean {
        return intent?.getStringExtra("open_tab") == "alerts" ||
            intent?.hasExtra("alert_key") == true
    }

    private fun initializePush() {
        if (!FirebaseBootstrap.initialize(this)) {
            Log.w("CDLPush", "Android Firebase client configuration is missing; remote notifications unavailable")
            return
        }
        FirebaseMessaging.getInstance().token.addOnCompleteListener { task ->
            val token = if (task.isSuccessful) task.result else null
            if (!token.isNullOrBlank()) DeviceApi.registerPushToken(this, token)
            else Log.w("CDLPush", "FCM token unavailable; will retry after reopening CDL Hub")
        }
    }

    override fun onResume() {
        super.onResume()
        // Retrying is safe even if a valid token already exists: registration is idempotent.
        if (!DeviceApi.isPushRegistered(this)) initializePush()
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                NOTIFICATION_REQUEST
            )
        }
    }

    private fun startRoadTrackingIfAllowed() {
        if (!getSharedPreferences("cdl_settings", MODE_PRIVATE).getBoolean(MONITOR_PREF, false)) return
        val fine = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!fine && !coarse) return

        val intent = Intent(this, RoadLocationService::class.java)
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
        } catch (error: RuntimeException) {
            // Android 12+ can reject a foreground-service launch outside the eligible window.
            Log.w("CDLHub", "Road tracking could not start", error)
            getSharedPreferences("cdl_settings", MODE_PRIVATE).edit().putBoolean(MONITOR_PREF, false).apply()
            DeviceApi.setNotificationsEnabled(this, false)
            Toast.makeText(this, NativeLanguage.t(this, "monitor_start_failed"), Toast.LENGTH_LONG).show()
        }
    }

    private fun enableRoadMonitoring() {
        val fine = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!fine && !coarse) {
            requestPermissions(
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
                BACKGROUND_LOCATION_REQUEST
            )
            return
        }
        getSharedPreferences("cdl_settings", MODE_PRIVATE).edit().putBoolean(MONITOR_PREF, true).apply()
        DeviceApi.setNotificationsEnabled(this, true)
        startRoadTrackingIfAllowed()
        Toast.makeText(this, NativeLanguage.t(this, "monitor_enabled"), Toast.LENGTH_LONG).show()
    }

    private fun testLocalNotification() {
        // This checks Android notification permission and channel, NOT Firebase delivery.
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            pendingLocalNotificationTest = true
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), NOTIFICATION_REQUEST)
            return
        }
        val manager = getSystemService(NotificationManager::class.java)
        CdlFirebaseMessagingService.ensureAlertChannel(this)
        val channel = manager.getNotificationChannel(CdlFirebaseMessagingService.ALERT_CHANNEL_ID)
        if (!manager.areNotificationsEnabled() || channel?.importance == NotificationManager.IMPORTANCE_NONE) {
            AlertDialog.Builder(this)
                .setTitle("Road notifications are blocked")
                .setMessage("Enable CDL Hub notifications and the Road alerts channel in Android settings.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Open settings") { _, _ ->
                    startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                        putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                    })
                }
                .show()
            return
        }
        CdlFirebaseMessagingService.showLocalTestNotification(this)
        Toast.makeText(this, "Test posted locally. Firebase push delivery must be tested separately.", Toast.LENGTH_LONG).show()
    }

    private fun requestRoadMonitoringConsent() {
        AlertDialog.Builder(this)
            .setTitle(NativeLanguage.t(this, "monitor_title"))
            .setMessage(NativeLanguage.t(this, "monitor_consent"))
            .setPositiveButton(NativeLanguage.t(this, "monitor_enable")) { _, _ -> enableRoadMonitoring() }
            .setNegativeButton(NativeLanguage.t(this, "monitor_cancel"), null)
            .show()
    }

    private inner class RoadMonitoringBridge {
        @JavascriptInterface
        fun start() = runOnUiThread { requestRoadMonitoringConsent() }

        @JavascriptInterface
        fun testNotification() = runOnUiThread { testLocalNotification() }

        @JavascriptInterface
        fun stop() = runOnUiThread {
            getSharedPreferences("cdl_settings", MODE_PRIVATE).edit().putBoolean(MONITOR_PREF, false).apply()
            DeviceApi.setNotificationsEnabled(this@MainActivity, false)
            stopService(Intent(this@MainActivity, RoadLocationService::class.java))
            Toast.makeText(this@MainActivity, NativeLanguage.t(this@MainActivity, "monitor_disabled"), Toast.LENGTH_LONG).show()
        }

        @JavascriptInterface
        fun isEnabled(): Boolean =
            getSharedPreferences("cdl_settings", MODE_PRIVATE).getBoolean(MONITOR_PREF, false)
    }

    private inner class LanguageBridge {
        @JavascriptInterface
        fun setLanguage(language: String) {
            NativeLanguage.set(this@MainActivity, language)
            runOnUiThread { invalidateOptionsMenu() }
        }
    }

    private fun configureWebView() {
        webView.addJavascriptInterface(LanguageBridge(), "CDLNativeLanguage")
        webView.addJavascriptInterface(RoadMonitoringBridge(), "CDLRoadMonitoring")
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            setGeolocationEnabled(true)
            loadWithOverviewMode = true
            useWideViewPort = true
            mediaPlaybackRequiresUserGesture = true
            userAgentString = "$userAgentString CDLHubAndroid/${BuildConfig.VERSION_NAME} Kotlin"
            cacheMode = WebSettings.LOAD_DEFAULT
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                this@MainActivity.filePathCallback?.onReceiveValue(null)
                this@MainActivity.filePathCallback = filePathCallback

                val galleryIntent = Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "image/*"
                }

                val cameraIntents = mutableListOf<Intent>()
                val cameraIntent = Intent(MediaStore.ACTION_IMAGE_CAPTURE)
                if (cameraIntent.resolveActivity(packageManager) != null) {
                    try {
                        val photoDir = File(cacheDir, "chat-photos").apply { mkdirs() }
                        val photoFile = File.createTempFile("chat-", ".jpg", photoDir)
                        cameraImageUri = FileProvider.getUriForFile(
                            this@MainActivity,
                            "$packageName.fileprovider",
                            photoFile
                        )
                        cameraIntent.putExtra(MediaStore.EXTRA_OUTPUT, cameraImageUri)
                        cameraIntent.addFlags(
                            Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                                Intent.FLAG_GRANT_READ_URI_PERMISSION
                        )
                        cameraIntents.add(cameraIntent)
                    } catch (_: Exception) {
                        cameraImageUri = null
                    }
                }

                return try {
                    val chooserIntent = Intent.createChooser(galleryIntent, NativeLanguage.t(this@MainActivity, "add_road_photo")).apply {
                        if (cameraIntents.isNotEmpty()) {
                            putExtra(Intent.EXTRA_INITIAL_INTENTS, cameraIntents.toTypedArray())
                        }
                    }
                    startActivityForResult(chooserIntent, FILE_CHOOSER_REQUEST)
                    true
                } catch (_: Exception) {
                    this@MainActivity.filePathCallback?.onReceiveValue(null)
                    this@MainActivity.filePathCallback = null
                    cameraImageUri = null
                    false
                }
            }

            override fun onGeolocationPermissionsShowPrompt(
                origin: String?,
                callback: GeolocationPermissions.Callback?
            ) {
                val allowed =
                    checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                    checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

                if (allowed) {
                    callback?.invoke(origin.orEmpty(), true, false)
                    return
                }

                pendingGeoOrigin = origin
                pendingGeoCallback = callback

                requestPermissions(
                    arrayOf(
                        Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION
                    ),
                    LOCATION_REQUEST
                )
            }
        }

        webView.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                failedUrl = null
                offlinePanel.visibility = View.GONE
                webView.visibility = View.VISIBLE
                super.onPageStarted(view, url, favicon)
            }

            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                if (request?.isForMainFrame == true) {
                    val uri = request.url
                    failedUrl = if (uri.scheme == "https" && uri.host == "cdljob.info") uri.toString() else APP_URL
                    webView.visibility = View.GONE
                    offlinePanel.visibility = View.VISIBLE
                }
                super.onReceivedError(view, request, error)
            }

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val uri = request?.url ?: return false
                val host = uri.host

                if (host == "cdljob.info" || host?.endsWith(".cdljob.info") == true) {
                    return false
                }

                return openExternal(uri)
            }
        }
    }

    private fun openExternal(uri: Uri): Boolean {
        return try {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
            true
        } catch (_: Exception) {
            false
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)

        if (requestCode == NOTIFICATION_REQUEST) {
            val testRequested = pendingLocalNotificationTest
            pendingLocalNotificationTest = false
            if (testRequested) {
                if (grantResults.any { it == PackageManager.PERMISSION_GRANTED }) testLocalNotification()
                else Toast.makeText(this, "Notifications denied. Enable CDL Hub notifications in Android settings.", Toast.LENGTH_LONG).show()
            }
            return
        }

        if (requestCode == BACKGROUND_LOCATION_REQUEST) {
            if (grantResults.any { it == PackageManager.PERMISSION_GRANTED }) {
                enableRoadMonitoring()
            }
            return
        }

        if (requestCode != LOCATION_REQUEST) return

        val granted = grantResults.any { it == PackageManager.PERMISSION_GRANTED }

        pendingGeoCallback?.invoke(
            pendingGeoOrigin.orEmpty(),
            granted,
            false
        )

        if (granted) {
            startRoadTrackingIfAllowed()
        } else {
            Toast.makeText(
                this,
                NativeLanguage.t(this, "notification_location_off"),
                Toast.LENGTH_LONG
            ).show()
        }

        pendingGeoCallback = null
        pendingGeoOrigin = null
    }

    private fun handleMigrationIntent(intent: Intent?) {
        if (intent?.getStringExtra("kind") != "device_migration") return
        DeviceApi.confirmMigration(this, intent.getStringExtra("installation_id"), intent.getStringExtra("migration_proof"))
        intent.removeExtra("migration_proof")
        intent.removeExtra("installation_id")
        intent.removeExtra("kind")
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleMigrationIntent(intent)
        if (shouldOpenAlerts(intent) && ::webView.isInitialized) {
            webView.loadUrl("$APP_URL#alerts")
        }
    }

    @Deprecated("Deprecated in Android; retained for WebView file chooser compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == FILE_CHOOSER_REQUEST) {
            val resultUris: Array<Uri>? = if (resultCode != RESULT_OK) {
                null
            } else if (data?.clipData != null) {
                Array(data.clipData!!.itemCount) { index ->
                    data.clipData!!.getItemAt(index).uri
                }
            } else if (data?.data != null) {
                arrayOf(data.data!!)
            } else {
                cameraImageUri?.let { arrayOf(it) }
            }

            filePathCallback?.onReceiveValue(resultUris)
            filePathCallback = null
            cameraImageUri = null
            return
        }

        super.onActivityResult(requestCode, resultCode, data)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        webView.saveState(outState)
        super.onSaveInstanceState(outState)
    }

    private fun handleBackNavigation() {
        if (::webView.isInitialized && webView.canGoBack()) {
            failedUrl = null
            offlinePanel.visibility = View.GONE
            webView.visibility = View.VISIBLE
            webView.goBack()
        } else {
            moveTaskToBack(true)
        }
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        handleBackNavigation()
    }

    override fun onDestroy() {
        if (Build.VERSION.SDK_INT >= 33) {
            backCallback?.let { onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it) }
            backCallback = null
        }
        if (::webView.isInitialized) {
            webView.stopLoading()
            webView.webChromeClient = null
            webView.webViewClient = WebViewClient()
            webView.destroy()
        }
        super.onDestroy()
    }
}
