package com.mohit.phoneagent

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.util.Base64
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class AgentAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: AgentAccessibilityService? = null
    }

    override fun onServiceConnected() {
        instance = this
    }

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        return super.onUnbind(intent)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    // ---------- Screen reading ----------

    fun dumpScreen(): JSONObject {
        val root = rootInActiveWindow ?: return JSONObject().put("error", "no active window")
        val o = JSONObject()
        o.put("package", root.packageName?.toString())
        o.put("tree", node(root, 0))
        return o
    }

    private fun node(n: AccessibilityNodeInfo, depth: Int): JSONObject? {
        if (depth > 30 || !n.isVisibleToUser) return null
        val text = n.text?.toString()
        val desc = n.contentDescription?.toString()
        val id = n.viewIdResourceName
        val kids = JSONArray()
        for (i in 0 until n.childCount) {
            val c = n.getChild(i) ?: continue
            node(c, depth + 1)?.let { kids.put(it) }
        }
        val informative = !text.isNullOrEmpty() || !desc.isNullOrEmpty() ||
            n.isClickable || n.isEditable || n.isScrollable
        if (!informative && kids.length() == 0) return null

        val r = Rect()
        n.getBoundsInScreen(r)
        val o = JSONObject()
        o.put("cls", n.className?.toString()?.substringAfterLast('.'))
        if (!text.isNullOrEmpty()) o.put("text", text)
        if (!desc.isNullOrEmpty()) o.put("desc", desc)
        if (!id.isNullOrEmpty()) o.put("id", id.substringAfterLast('/'))
        if (n.isClickable) o.put("clickable", true)
        if (n.isEditable) o.put("editable", true)
        if (n.isScrollable) o.put("scrollable", true)
        o.put("cx", r.centerX())
        o.put("cy", r.centerY())
        if (kids.length() > 0) o.put("kids", kids)
        return o
    }

    fun screenshotBase64(): String? {
        if (Build.VERSION.SDK_INT < 30) return null
        val latch = CountDownLatch(1)
        var out: String? = null
        takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
            override fun onSuccess(result: ScreenshotResult) {
                try {
                    val hw = Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace)
                    if (hw != null) {
                        val soft = hw.copy(Bitmap.Config.ARGB_8888, false)
                        val w = 720
                        val h = (soft.height * (w.toFloat() / soft.width)).toInt()
                        val scaled = Bitmap.createScaledBitmap(soft, w, h, true)
                        val bos = ByteArrayOutputStream()
                        scaled.compress(Bitmap.CompressFormat.JPEG, 60, bos)
                        out = Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
                    }
                    result.hardwareBuffer.close()
                } catch (_: Exception) {
                }
                latch.countDown()
            }

            override fun onFailure(errorCode: Int) {
                latch.countDown()
            }
        })
        latch.await(6, TimeUnit.SECONDS)
        return out
    }

    // ---------- Actions ----------

    private fun gesture(path: Path, durationMs: Long): Boolean {
        val latch = CountDownLatch(1)
        var ok = false
        val g = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
            .build()
        val started = dispatchGesture(g, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                ok = true
                latch.countDown()
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                latch.countDown()
            }
        }, null)
        if (!started) return false
        latch.await(4, TimeUnit.SECONDS)
        return ok
    }

    fun tap(x: Float, y: Float, longPress: Boolean = false): Boolean {
        val p = Path().apply { moveTo(x, y) }
        return gesture(p, if (longPress) 800 else 60)
    }

    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long): Boolean {
        val p = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        return gesture(p, durationMs)
    }

    fun clickText(text: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val matches = root.findAccessibilityNodeInfosByText(text)
        for (m in matches) {
            var n: AccessibilityNodeInfo? = m
            while (n != null) {
                if (n.isClickable) {
                    return n.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                }
                n = n.parent
            }
            // fallback: tap on its center
            val r = Rect()
            m.getBoundsInScreen(r)
            if (!r.isEmpty) return tap(r.centerX().toFloat(), r.centerY().toFloat())
        }
        return false
    }

    fun typeText(text: String, append: Boolean): Boolean {
        val root = rootInActiveWindow ?: return false
        val target = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: findEditable(root)
        ?: return false
        val newText = if (append) (target.text?.toString() ?: "") + text else text
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, newText)
        }
        return target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    private fun findEditable(n: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (n.isEditable) return n
        for (i in 0 until n.childCount) {
            val c = n.getChild(i) ?: continue
            findEditable(c)?.let { return it }
        }
        return null
    }

    fun global(action: String): Boolean = when (action) {
        "back" -> performGlobalAction(GLOBAL_ACTION_BACK)
        "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
        "recents" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
        "notifications" -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
        "quick_settings" -> performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
        "lock" -> if (Build.VERSION.SDK_INT >= 28) performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN) else false
        else -> false
    }

    // ---------- Confirmation overlay (kisi bhi app ke upar dikhta hai) ----------

    fun confirm(message: String): Boolean {
        val svc = this
        val latch = CountDownLatch(1)
        var allow = false
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val handler = Handler(Looper.getMainLooper())
        val box = LinearLayout(svc)
        var shown = false

        handler.post {
            box.orientation = LinearLayout.VERTICAL
            box.setBackgroundColor(0xEE222222.toInt())
            box.setPadding(48, 48, 48, 48)
            val tv = TextView(svc)
            tv.text = "PhoneAgent permission maang raha hai:\n\n$message"
            tv.setTextColor(0xFFFFFFFF.toInt())
            tv.textSize = 16f
            box.addView(tv)
            val row = LinearLayout(svc)
            row.orientation = LinearLayout.HORIZONTAL
            fun mk(label: String, v: Boolean): Button {
                val b = Button(svc)
                b.text = label
                b.setOnClickListener {
                    allow = v
                    try { wm.removeView(box) } catch (_: Exception) {}
                    shown = false
                    latch.countDown()
                }
                return b
            }
            row.addView(mk("Allow", true))
            row.addView(mk("Deny", false))
            box.addView(row)
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                android.graphics.PixelFormat.TRANSLUCENT
            )
            lp.gravity = Gravity.CENTER
            wm.addView(box, lp)
            shown = true
        }
        val answered = latch.await(60, TimeUnit.SECONDS)
        if (!answered) {
            handler.post { try { if (shown) wm.removeView(box) } catch (_: Exception) {} }
            return false
        }
        return allow
    }
}
