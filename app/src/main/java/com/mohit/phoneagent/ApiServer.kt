package com.mohit.phoneagent

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.provider.ContactsContract
import android.provider.Telephony
import android.telephony.SmsManager
import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject

class ApiServer(
    private val ctx: Context,
    private val token: String,
    port: Int
) : NanoHTTPD(port) {

    override fun serve(session: IHTTPSession): Response {
        if (session.headers["x-token"] != token) {
            return reply(Response.Status.UNAUTHORIZED, JSONObject().put("error", "bad token"))
        }
        var body = JSONObject()
        if (session.method == Method.POST) {
            val files = HashMap<String, String>()
            session.parseBody(files)
            val raw = files["postData"]
            if (!raw.isNullOrBlank()) body = JSONObject(raw)
        }
        return try {
            val res = route(session.uri, body, session.parms)
            reply(Response.Status.OK, res)
        } catch (e: Exception) {
            reply(Response.Status.INTERNAL_ERROR, JSONObject().put("error", e.toString()))
        }
    }

    private fun reply(status: Response.IStatus, o: JSONObject): Response =
        newFixedLengthResponse(status, "application/json", o.toString())

    private fun ok(b: Boolean) = JSONObject().put("ok", b)

    private fun a11y(): AgentAccessibilityService =
        AgentAccessibilityService.instance
            ?: throw IllegalStateException("Accessibility service ON nahi hai")

    fun route(uri: String, b: JSONObject, q: Map<String, String>): JSONObject {
        return when (uri) {
            "/ping" -> JSONObject().put("pong", true)

            "/info" -> {
                val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
                JSONObject()
                    .put("model", Build.MODEL)
                    .put("android", Build.VERSION.SDK_INT)
                    .put("battery", bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY))
                    .put("accessibility", AgentAccessibilityService.instance != null)
            }

            // ----- screen -----
            "/screen" -> a11y().dumpScreen()
            "/screenshot" -> {
                val img = a11y().screenshotBase64()
                if (img == null) JSONObject().put("error", "screenshot failed (Android 11+ chahiye, ya bahut jaldi jaldi maanga)")
                else JSONObject().put("jpeg_base64", img)
            }

            // ----- touch -----
            "/tap" -> ok(
                a11y().tap(
                    b.getDouble("x").toFloat(), b.getDouble("y").toFloat(),
                    b.optBoolean("long", false)
                )
            )
            "/swipe" -> ok(
                a11y().swipe(
                    b.getDouble("x1").toFloat(), b.getDouble("y1").toFloat(),
                    b.getDouble("x2").toFloat(), b.getDouble("y2").toFloat(),
                    b.optLong("duration", 300)
                )
            )
            "/click_text" -> ok(a11y().clickText(b.getString("text")))
            "/type" -> ok(a11y().typeText(b.getString("text"), b.optBoolean("append", false)))
            "/global" -> ok(a11y().global(b.getString("action")))

            // ----- apps -----
            "/apps" -> {
                val query = (q["query"] ?: "").lowercase()
                val pm = ctx.packageManager
                val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                val arr = JSONArray()
                pm.queryIntentActivities(i, 0).forEach {
                    val label = it.loadLabel(pm).toString()
                    if (query.isEmpty() || label.lowercase().contains(query)) {
                        arr.put(JSONObject().put("name", label).put("package", it.activityInfo.packageName))
                    }
                }
                JSONObject().put("apps", arr)
            }
            "/open_app" -> {
                val intent = ctx.packageManager.getLaunchIntentForPackage(b.getString("package"))
                    ?: return JSONObject().put("error", "app nahi mila")
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                ctx.startActivity(intent)
                ok(true)
            }

            // ----- notifications / sms / contacts / calls -----
            "/notifications" -> JSONObject().put("notifications", NotifListener.snapshot())

            "/sms" -> {
                val limit = (q["limit"] ?: "10").toInt()
                val arr = JSONArray()
                ctx.contentResolver.query(
                    Telephony.Sms.Inbox.CONTENT_URI,
                    arrayOf(Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE),
                    null, null, "date DESC"
                )?.use { c ->
                    while (c.moveToNext() && arr.length() < limit) {
                        arr.put(
                            JSONObject()
                                .put("from", c.getString(0))
                                .put("body", c.getString(1))
                                .put("date", c.getLong(2))
                        )
                    }
                }
                JSONObject().put("sms", arr)
            }

            "/send_sms" -> {
                val sm = if (Build.VERSION.SDK_INT >= 31)
                    ctx.getSystemService(SmsManager::class.java)
                else @Suppress("DEPRECATION") SmsManager.getDefault()
                val parts = sm.divideMessage(b.getString("text"))
                sm.sendMultipartTextMessage(b.getString("to"), null, parts, null, null)
                ok(true)
            }

            "/contacts" -> {
                val query = q["query"] ?: ""
                val arr = JSONArray()
                val name = ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME
                val num = ContactsContract.CommonDataKinds.Phone.NUMBER
                ctx.contentResolver.query(
                    ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    arrayOf(name, num),
                    if (query.isBlank()) null else "$name LIKE ?",
                    if (query.isBlank()) null else arrayOf("%$query%"),
                    null
                )?.use { c ->
                    while (c.moveToNext() && arr.length() < 30) {
                        arr.put(JSONObject().put("name", c.getString(0)).put("number", c.getString(1)))
                    }
                }
                JSONObject().put("contacts", arr)
            }

            "/call" -> {
                val i = Intent(Intent.ACTION_CALL, Uri.parse("tel:" + b.getString("number")))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                ctx.startActivity(i)
                ok(true)
            }

            else -> JSONObject().put("error", "unknown endpoint $uri")
        }
    }
}
