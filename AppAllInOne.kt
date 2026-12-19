package com.example.miniplayer

/*
 * ============================================================
 * ALL-IN-ONE SOURCE FILE
 * ============================================================
 * This is Kotlin SOURCE CODE, not a runnable .apk. An .apk only exists after
 * this is compiled by Gradle/Android Studio (or a tool like Claude Code with
 * the Android SDK and network access, which this chat environment lacks).
 * See the build steps given earlier in this conversation.
 *
 * Contains, in one file:
 *   - MainActivity            (auto-requests overlay permission)
 *   - FloatingPlayerService   (folded-by-default mini player, auto-folds on app leave)
 *   - SecureConfig            (pattern for secrets + AES string helper)
 *   - IntegrityCheck          (root/debugger detection)
 *   - WebViewHardening        (disables chrome://inspect)
 *
 * NOT included here: FragmentVault.kt (the 100,000-block encrypted vault).
 * That file is ~3.5MB of generated constants — pasting it into this same
 * file would make this file unreadable and unwieldy for no real benefit;
 * keep it as its own generated file from generate_fragments.py, in the same
 * package as below (com.example.miniplayer) or adjust its package line to match.
 *
 * Add to AndroidManifest.xml:
 *
 * <uses-permission android:name="android.permission.SYSTEM_ALERT_WINDOW"/>
 * <uses-permission android:name="android.permission.INTERNET"/>
 *
 * <application ...>
 *     <activity android:name=".MainActivity" android:exported="true"
 *         android:theme="@android:style/Theme.Translucent.NoTitleBar">
 *         <intent-filter>
 *             <action android:name="android.intent.action.MAIN"/>
 *             <category android:name="android.intent.category.LAUNCHER"/>
 *         </intent-filter>
 *     </activity>
 *     <service android:name=".FloatingPlayerService" android:exported="false"/>
 * </application>
 *
 * Add to app/build.gradle dependencies:
 *   implementation 'androidx.security:security-crypto:1.1.0-alpha06'
 *   implementation 'androidx.lifecycle:lifecycle-process:2.8.7'
 */

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Debug
import android.os.IBinder
import android.provider.Settings
import android.util.Base64
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import java.io.File
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

// ================================================================
// 1. MainActivity — auto-requests overlay permission, then starts
//    FloatingPlayerService (which starts folded) and finishes itself.
// ================================================================
class MainActivity : Activity() {

    private var requested = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        checkPermissionAndStart()
    }

    override fun onResume() {
        super.onResume()
        if (requested) checkPermissionAndStart()
    }

    private fun checkPermissionAndStart() {
        if (Settings.canDrawOverlays(this)) {
            startService(Intent(this, FloatingPlayerService::class.java))
            finish()
        } else if (!requested) {
            requested = true
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
        }
    }
}

// ================================================================
// 2. FloatingPlayerService — folded-by-default mini player.
//    Tap the YouTube button to unfold/fold. Drag to move.
//    Auto-folds when the whole app leaves the foreground while unfolded.
// ================================================================
class FloatingPlayerService : Service(), DefaultLifecycleObserver {

    private lateinit var wm: WindowManager
    private lateinit var root: LinearLayout
    private lateinit var button: TextView
    private lateinit var playerBox: FrameLayout
    private lateinit var params: WindowManager.LayoutParams
    private var folded = true

    override fun onBind(intent: Intent?): IBinder? = null

    @SuppressLint("ClickableViewAccessibility", "SetJavaScriptEnabled")
    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager

        WebViewHardening.apply()

        button = TextView(this).apply {
            text = "▶"
            setTextColor(Color.WHITE)
            textSize = 22f
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#FF0000"))
            }
            layoutParams = LinearLayout.LayoutParams(dp(56), dp(56))
        }

        playerBox = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(300), dp(200))
            visibility = View.GONE
            val web = WebView(context).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                webViewClient = WebViewClient()
                loadUrl("https://m.youtube.com")
            }
            addView(web, FrameLayout.LayoutParams(-1, -1))
        }

        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(button)
            addView(playerBox)
        }

        params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(16); y = dp(200)
        }

        var startX = 0; var startY = 0; var touchX = 0f; var touchY = 0f; var moved = false
        button.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x; startY = params.y
                    touchX = e.rawX; touchY = e.rawY; moved = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (e.rawX - touchX).toInt()
                    val dy = (e.rawY - touchY).toInt()
                    if (Math.abs(dx) > 10 || Math.abs(dy) > 10) moved = true
                    params.x = startX + dx; params.y = startY + dy
                    wm.updateViewLayout(root, params)
                }
                MotionEvent.ACTION_UP -> if (!moved) toggle()
            }
            true
        }

        wm.addView(root, params)
        ProcessLifecycleOwner.get().lifecycle.addObserver(this)
    }

    override fun onStop(owner: LifecycleOwner) {
        if (!folded) fold()
    }

    private fun fold() {
        folded = true
        playerBox.visibility = View.GONE
        params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        if (::root.isInitialized) wm.updateViewLayout(root, params)
    }

    private fun toggle() {
        if (!folded) {
            fold()
            return
        }
        folded = false
        playerBox.visibility = View.VISIBLE
        params.flags = params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
        wm.updateViewLayout(root, params)
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        super.onDestroy()
        ProcessLifecycleOwner.get().lifecycle.removeObserver(this)
        if (::root.isInitialized) wm.removeView(root)
    }
}

// ================================================================
// 3. SecureConfig — real secrets belong on YOUR backend, never here.
//    AES helper below is for non-secret but sensitive strings only
//    (e.g. a base URL), so they're not plaintext in a decompiled APK.
// ================================================================
object SecureConfig {

    private val KEY = byteArrayOf(
        0x4a, 0x3f, 0x1c, 0x9e.toByte(), 0x77, 0x02, 0xaa.toByte(), 0x5d,
        0x11, 0x88.toByte(), 0x33, 0x6f, 0xcc.toByte(), 0x09, 0x44, 0x21
    )
    private val IV = byteArrayOf(
        0x00, 0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77,
        0x88.toByte(), 0x99.toByte(), 0xaa.toByte(), 0xbb.toByte(),
        0xcc.toByte(), 0xdd.toByte(), 0xee.toByte(), 0xff.toByte()
    )

    fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(KEY, "AES"), IvParameterSpec(IV))
        return Base64.encodeToString(cipher.doFinal(plain.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
    }

    fun decrypt(encoded: String): String {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(KEY, "AES"), IvParameterSpec(IV))
        return String(cipher.doFinal(Base64.decode(encoded, Base64.NO_WRAP)), Charsets.UTF_8)
    }

    // Generate this once via encrypt("https://m.youtube.com") and paste the result here.
    private const val ENCRYPTED_BASE_URL = "PASTE_OUTPUT_OF_encrypt_HERE"

    fun youtubeBaseUrl(): String = decrypt(ENCRYPTED_BASE_URL)
}

// ================================================================
// 4. IntegrityCheck — root/debugger detection. Deters casual
//    inspection only; not effective against a determined attacker.
// ================================================================
object IntegrityCheck {

    fun isDebuggerAttached(): Boolean = Debug.isDebuggerConnected()

    fun isLikelyRooted(): Boolean {
        val rootPaths = arrayOf(
            "/system/app/Superuser.apk", "/sbin/su", "/system/bin/su",
            "/system/xbin/su", "/data/local/xbin/su", "/data/local/bin/su",
            "/system/sd/xbin/su", "/system/bin/failsafe/su", "/data/local/su", "/su/bin/su"
        )
        if (rootPaths.any { File(it).exists() }) return true
        return try {
            Runtime.getRuntime().exec(arrayOf("which", "su")).inputStream.bufferedReader().readLine() != null
        } catch (e: Exception) {
            false
        }
    }

    fun isFromTrustedInstaller(context: Context): Boolean {
        val installer = try {
            context.packageManager.getInstallerPackageName(context.packageName)
        } catch (e: Exception) {
            null
        }
        return installer == "com.android.vending"
    }

    fun runChecks(context: Context): Boolean {
        if (isDebuggerAttached()) return false
        if (isLikelyRooted()) return false
        return true
    }
}

// ================================================================
// 5. WebViewHardening — disables chrome://inspect for this app's WebViews.
// ================================================================
object WebViewHardening {

    @SuppressLint("SetJavaScriptEnabled")
    fun apply() {
        WebView.setWebContentsDebuggingEnabled(false)
    }
}
