package com.cvapp

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * The app on a guest's phone: the lights of the rooms they were given, for as
 * long as they stay.
 *
 * One page and nothing else. It comes from the house's door for guests (see
 * GuestDoor), it is the same page the browser shows, and it gets nothing of the
 * app's: no bridge, no Home Assistant, no tunnel, no notifications. What this
 * screen adds is finding the door by itself, and saying what is wrong when it
 * is not there.
 *
 * A phone nobody has signed in on opens here once it has seen a door. On a
 * phone that is signed in, a guest's link opens this over the house's own page
 * and changes nothing.
 */
class GuestActivity : AppCompatActivity() {

    private lateinit var page: WebView
    private lateinit var cover: View
    private lateinit var title: TextView
    private lateinit var text: TextView
    private lateinit var spinner: View
    private lateinit var buttons: View

    private val prefs by lazy { getSharedPreferences("cvapp_prefs", Context.MODE_PRIVATE) }
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var monitor: NetworkMonitor

    private var job: Job? = null
    private var door = ""
    private var key = ""
    private var wifiName = ""
    private var failed = false
    /** The page is on screen; from then on it says itself when the house does not answer. */
    private var shown = false

    private val again = Runnable { look(quiet = true) }

    companion object {
        private const val EXTRA_DOOR = "door"
        private const val EXTRA_KEY  = "key"
        private const val PREF_DOOR  = "guest_door"
        private const val PREF_WIFI  = "guest_wifi"

        /** While the house is not found, it is looked for this often. */
        private const val RETRY_MS = 10_000L
        /** The page's own link to the sign-in: cvapp:sign-in. */
        private const val PAGE_SCHEME = "cvapp"

        private fun intent(context: Context, door: String, key: String) = Intent(context, GuestActivity::class.java)
            .putExtra(EXTRA_DOOR, door).putExtra(EXTRA_KEY, key)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)

        fun open(context: Context, door: String, key: String = "") = context.startActivity(intent(context, door, key))

        /** This phone's app is a guest's: it has seen a door, and nobody has signed in on it. */
        fun isDefault(context: Context): Boolean =
            !MainActivity.signedIn(context) && prefs(context).getString(PREF_DOOR, null) != null

        fun openLast(context: Context) = open(context, prefs(context).getString(PREF_DOOR, null).orEmpty())

        private fun prefs(context: Context) = context.getSharedPreferences("cvapp_prefs", Context.MODE_PRIVATE)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val look = Look.load(this)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_guest)
        page    = findViewById(R.id.guestPage)
        cover   = findViewById(R.id.guestCover)
        title   = findViewById(R.id.guestTitle)
        text    = findViewById(R.id.guestText)
        spinner = findViewById(R.id.guestSpinner)
        buttons = findViewById(R.id.guestButtons)

        val root = findViewById<View>(R.id.guestRoot)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val ime  = insets.getInsets(WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, ime.bottom))
            WindowInsetsCompat.CONSUMED
        }
        Bubble.paint(root, look)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = !look.dark
            isAppearanceLightNavigationBars = !look.dark
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) window.isNavigationBarContrastEnforced = false

        findViewById<View>(R.id.guestWifi).setOnClickListener { openWifi() }
        findViewById<View>(R.id.guestRetry).setOnClickListener { look() }
        findViewById<View>(R.id.guestSignIn).setOnClickListener { signIn() }
        setupPage()
        monitor = NetworkMonitor(this) { handler.post { onNetwork() } }
        take(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // The icon, or a second look at the same link: what is on screen stays.
        val came = intent.getStringExtra(EXTRA_KEY).orEmpty()
        if (shown && came.isEmpty()) return
        take(intent)
    }

    override fun onStart() {
        super.onStart()
        monitor.start()
        bind()
        if (!shown && job?.isActive != true) look()
    }

    override fun onStop() {
        super.onStop()
        monitor.stop()
        handler.removeCallbacks(again)
        getSystemService(ConnectivityManager::class.java)?.bindProcessToNetwork(null)
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacksAndMessages(null)
        scope.cancel()
        (page.parent as? ViewGroup)?.removeView(page)
        page.destroy()
    }

    // ── The door ─────────────────────────────────────────────────────────────

    private fun take(intent: Intent) {
        door = GuestDoor.address(intent.getStringExtra(EXTRA_DOOR)) ?: door
        key = intent.getStringExtra(EXTRA_KEY).orEmpty()
        wifiName = prefs.getString(PREF_WIFI, null).orEmpty()
        shown = false
        look()
    }

    /**
     * Finds the door and opens its page. [quiet]: a try that goes by itself; the
     * words of the last one stay on screen until it has found something.
     */
    private fun look(quiet: Boolean = false) {
        handler.removeCallbacks(again)
        if (job?.isActive == true) return
        if (!quiet) say(getString(R.string.guest_looking), getString(R.string.guest_looking_text), busy = true)
        job = scope.launch {
            val found = GuestDoor.find(this@GuestActivity, door)
            if (found == null) {
                trouble()
                return@launch
            }
            door = found.door
            wifiName = found.wifi
            // On a phone that is signed in this is a look at somebody's page,
            // not what the app opens with from now on.
            if (!MainActivity.signedIn(this@GuestActivity))
                prefs.edit().putString(PREF_DOOR, door).putString(PREF_WIFI, wifiName).apply()
            bind()
            failed = false
            page.loadUrl("$door/" + if (key.isEmpty()) "" else "#k=$key")
            key = ""
        }
    }

    /**
     * Everything this screen asks for goes over the Wi-Fi. A guest Wi-Fi the
     * phone has not signed in to yet has "no internet" for Android, which then
     * sends the app's traffic over mobile data, where there is no door.
     */
    private fun bind() {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        GuestDoor.wifi(this)?.let { cm.bindProcessToNetwork(it) }
    }

    private fun onNetwork() {
        bind()
        if (!shown) look(quiet = buttons.visibility == View.VISIBLE)
    }

    // ── The page ─────────────────────────────────────────────────────────────

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupPage() {
        if (BuildConfig.DEBUG) WebView.setWebContentsDebuggingEnabled(true)
        page.setBackgroundColor(Look.current.bg)
        page.overScrollMode = View.OVER_SCROLL_NEVER
        page.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true   // the guest's key lives there
            allowFileAccess   = false
            allowContentAccess = false
            // How the page knows it is in the app: no hint to get the app then,
            // and a way to the sign-in for somebody who lives here.
            userAgentString += " CVapp/" + BuildConfig.VERSION_NAME
        }
        page.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest): Boolean {
                val url = req.url
                if (url.scheme == PAGE_SCHEME) { signIn(); return true }
                if ("${url.scheme}://${url.authority}" == door) return false
                if (url.scheme == "https" || url.scheme == "http") runCatching { startActivity(Intent(Intent.ACTION_VIEW, url)) }
                return true
            }

            override fun onPageFinished(view: WebView, url: String) {
                if (failed || !url.startsWith("$door/")) return
                shown = true
                handler.removeCallbacks(again)
                cover.animate().alpha(0f).setDuration(220).withEndAction { cover.visibility = View.GONE }.start()
            }

            override fun onReceivedError(view: WebView, req: WebResourceRequest, err: WebResourceError) {
                if (req.isForMainFrame) broke()
            }

            override fun onReceivedHttpError(view: WebView, req: WebResourceRequest, response: WebResourceResponse) {
                if (req.isForMainFrame) broke()
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                handler.post { recreate() }
                return true
            }
        }
    }

    private fun broke() {
        failed = true
        shown = false
        say(getString(R.string.guest_silent), getString(R.string.guest_silent_text), busy = false)
        handler.removeCallbacks(again)
        handler.postDelayed(again, RETRY_MS)
    }

    // ── The app's own screen ─────────────────────────────────────────────────

    private fun trouble() {
        val name = wifiName.ifBlank { null }
        say(if (name != null) getString(R.string.guest_join_named, name) else getString(R.string.guest_join),
            getString(R.string.guest_join_text), busy = false)
        handler.removeCallbacks(again)
        handler.postDelayed(again, RETRY_MS)
    }

    private fun say(head: String, words: String, busy: Boolean) {
        cover.animate().cancel()
        cover.alpha = 1f
        cover.visibility = View.VISIBLE
        title.text = head
        text.text = words
        spinner.visibility = if (busy) View.VISIBLE else View.GONE
        buttons.visibility = if (busy) View.GONE else View.VISIBLE
    }

    private fun openWifi() {
        val panel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Intent(Settings.Panel.ACTION_WIFI) else Intent(Settings.ACTION_WIFI_SETTINGS)
        runCatching { startActivity(panel) }.onFailure { runCatching { startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) } }
    }

    /** Somebody who lives here after all: the app's own start, with its sign-in. */
    private fun signIn() {
        prefs.edit().remove(PREF_DOOR).remove(PREF_WIFI).apply()
        startActivity(Intent(this, MainActivity::class.java).putExtra(MainActivity.EXTRA_SIGN_IN, true))
        finish()
    }
}
