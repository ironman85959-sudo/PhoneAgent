package com.mohit.phoneagent

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** Phone ke andar hi AI (Gemini free ya Claude) se loop chalata hai. PC ki zaroorat nahi. */
object AgentRunner {

    @Volatile var running = false
    @Volatile var cancel = false
    private val buf = StringBuilder()

    @Synchronized fun log(s: String) {
        buf.append(s).append('\n')
        if (buf.length > 20000) buf.delete(0, 5000)
    }

    @Synchronized fun logText(): String = buf.toString()
    @Synchronized fun clearLog() { buf.setLength(0) }

    private const val MAX_STEPS = 40

    private const val SYSTEM =
        "Tum ek agent ho jo user ke apne Android phone ko control karta hai. " +
        "Pehle get_screen (ya screenshot agar available ho) se dekho, phir ek-ek action lo, aur har action ke baad " +
        "dobara screen check karo. get_screen mein har element ke cx, cy tap ke coordinates hain. " +
        "Paise/banking/OTP/delete jaise kaam bina user ke saaf kehne ke mat karo. " +
        "Kaam khatam hone par Hinglish mein chhota summary do."

    private val SENSITIVE = setOf("send_sms", "call")

    private val ROUTES = mapOf(
        "get_screen" to "/screen",
        "screenshot" to "/screenshot",
        "tap" to "/tap",
        "swipe" to "/swipe",
        "click_text" to "/click_text",
        "type_text" to "/type",
        "global_action" to "/global",
        "list_apps" to "/apps",
        "open_app" to "/open_app",
        "get_notifications" to "/notifications",
        "read_sms" to "/sms",
        "send_sms" to "/send_sms",
        "search_contacts" to "/contacts",
        "call" to "/call",
        "phone_info" to "/info"
    )

    private fun tool(
        name: String,
        desc: String,
        props: List<Pair<String, String>> = emptyList(),
        required: List<String> = props.map { it.first }
    ): JSONObject {
        val p = JSONObject()
        props.forEach { p.put(it.first, JSONObject().put("type", it.second)) }
        return JSONObject()
            .put("name", name)
            .put("description", desc)
            .put(
                "input_schema",
                JSONObject().put("type", "object").put("properties", p)
                    .put("required", JSONArray(required))
            )
    }

    // Claude format
    private val TOOLS: JSONArray by lazy {
        JSONArray()
            .put(tool("get_screen", "Screen ka UI tree (text, id, clickable, center cx/cy)."))
            .put(tool("screenshot", "Screen ka screenshot."))
            .put(tool("tap", "x,y pe tap (long=true se long press).",
                listOf("x" to "number", "y" to "number", "long" to "boolean"), listOf("x", "y")))
            .put(tool("swipe", "Swipe/scroll.",
                listOf("x1" to "number", "y1" to "number", "x2" to "number", "y2" to "number", "duration" to "integer"),
                listOf("x1", "y1", "x2", "y2")))
            .put(tool("click_text", "Screen pe diye text wale element ko click karo.", listOf("text" to "string")))
            .put(tool("type_text", "Focused input box mein text likho.",
                listOf("text" to "string", "append" to "boolean"), listOf("text")))
            .put(tool("global_action", "back, home, recents, notifications, quick_settings, lock.",
                listOf("action" to "string")))
            .put(tool("list_apps", "Installed apps (naam se filter).", listOf("query" to "string"), emptyList()))
            .put(tool("open_app", "Package name se app kholo.", listOf("package" to "string")))
            .put(tool("get_notifications", "Recent notifications."))
            .put(tool("read_sms", "Latest inbox SMS.", listOf("limit" to "integer"), emptyList()))
            .put(tool("send_sms", "SMS bhejo (user se confirm hoga).", listOf("to" to "string", "text" to "string")))
            .put(tool("search_contacts", "Contact naam se number dhundo.", listOf("query" to "string"), emptyList()))
            .put(tool("call", "Number pe call lagao (user se confirm hoga).", listOf("number" to "string")))
            .put(tool("phone_info", "Battery, model."))
    }

    // Gemini format (screenshot nahi, sirf text tree: sasta aur bharosemand)
    private val GEMINI_TOOLS: JSONArray by lazy {
        val decls = JSONArray()
        for (i in 0 until TOOLS.length()) {
            val t = TOOLS.getJSONObject(i)
            val name = t.getString("name")
            if (name == "screenshot") continue
            val d = JSONObject().put("name", name).put("description", t.getString("description"))
            val schema = t.getJSONObject("input_schema")
            val props = schema.getJSONObject("properties")
            if (props.length() > 0) {
                val gp = JSONObject()
                props.keys().forEach { k ->
                    gp.put(k, JSONObject().put("type", props.getJSONObject(k).getString("type").uppercase()))
                }
                val params = JSONObject().put("type", "OBJECT").put("properties", gp)
                val req = schema.getJSONArray("required")
                if (req.length() > 0) params.put("required", req)
                d.put("parameters", params)
            }
            decls.put(d)
        }
        JSONArray().put(JSONObject().put("functionDeclarations", decls))
    }

    fun run(ctx: Context, provider: String, apiKey: String, model: String, task: String) {
        running = true
        cancel = false
        try {
            log("▶ $task")
            if (provider == "gemini") runGemini(ctx, apiKey, model, task)
            else runClaude(ctx, apiKey, model, task)
        } catch (e: Exception) {
            log("❌ " + (e.message ?: e.toString()))
        } finally {
            running = false
        }
    }

    // ---------------- tool execution (dono providers ke liye same) ----------------

    private class ToolOut(val json: JSONObject, val image: String?)

    private fun execTool(server: ApiServer, name: String, input: JSONObject): ToolOut {
        val path = ROUTES[name] ?: return ToolOut(JSONObject().put("error", "unknown tool $name"), null)
        if (name in SENSITIVE) {
            val svc = AgentAccessibilityService.instance
            val allowed = svc?.confirm("$name $input") ?: false
            if (!allowed) return ToolOut(JSONObject().put("error", "User ne mana kar diya."), null)
        }
        val q = HashMap<String, String>()
        input.keys().forEach { q[it] = input.optString(it) }
        val res = try {
            server.route(path, input, q)
        } catch (e: Exception) {
            JSONObject().put("error", e.toString())
        }
        Thread.sleep(700)
        val img = res.optString("jpeg_base64", "")
        return if (name == "screenshot" && img.isNotEmpty()) ToolOut(JSONObject().put("ok", true), img)
        else ToolOut(res, null)
    }

    // ---------------- Claude ----------------

    private fun text(s: String) = JSONObject().put("type", "text").put("text", s)

    private fun runClaude(ctx: Context, apiKey: String, model: String, task: String) {
        val server = ApiServer(ctx, "", 0) // sirf tool functions ke liye, start nahi hota
        val messages = JSONArray().put(JSONObject().put("role", "user").put("content", task))
        for (step in 1..MAX_STEPS) {
            if (cancel) {
                log("⛔ Roka gaya")
                return
            }
            val resp = callClaude(apiKey, model, messages)
            val content = resp.getJSONArray("content")
            messages.put(JSONObject().put("role", "assistant").put("content", content))
            val results = JSONArray()
            for (i in 0 until content.length()) {
                val b = content.getJSONObject(i)
                when (b.getString("type")) {
                    "text" -> if (b.getString("text").isNotBlank()) log("🤖 " + b.getString("text"))
                    "tool_use" -> {
                        val name = b.getString("name")
                        val input = b.optJSONObject("input") ?: JSONObject()
                        log("→ $name $input")
                        val out = execTool(server, name, input)
                        val blocks = JSONArray()
                        if (out.image != null) {
                            blocks.put(
                                JSONObject().put("type", "image").put(
                                    "source",
                                    JSONObject().put("type", "base64").put("media_type", "image/jpeg")
                                        .put("data", out.image)
                                )
                            )
                        } else {
                            blocks.put(text(out.json.toString().take(15000)))
                        }
                        results.put(
                            JSONObject().put("type", "tool_result")
                                .put("tool_use_id", b.getString("id")).put("content", blocks)
                        )
                    }
                }
            }
            if (resp.optString("stop_reason") != "tool_use") {
                log("✅ Khatam")
                return
            }
            messages.put(JSONObject().put("role", "user").put("content", results))
        }
        log("Max steps ($MAX_STEPS) poore ho gaye.")
    }

    private fun post(url: String, headers: Map<String, String>, body: JSONObject): Pair<Int, String> {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.connectTimeout = 20000
        conn.readTimeout = 90000
        conn.doOutput = true
        conn.setRequestProperty("content-type", "application/json")
        headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
        conn.outputStream.use { it.write(body.toString().toByteArray()) }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val txt = stream?.bufferedReader()?.use { it.readText() } ?: ""
        return Pair(code, txt)
    }

    private fun callClaude(apiKey: String, model: String, messages: JSONArray): JSONObject {
        val body = JSONObject()
            .put("model", model)
            .put("max_tokens", 2048)
            .put("system", SYSTEM)
            .put("tools", TOOLS)
            .put("messages", messages)
        val (code, txt) = post(
            "https://api.anthropic.com/v1/messages",
            mapOf("x-api-key" to apiKey, "anthropic-version" to "2023-06-01"),
            body
        )
        if (code !in 200..299) throw Exception("Claude API error $code: ${txt.take(300)}")
        return JSONObject(txt)
    }

    // ---------------- Gemini ----------------

    private fun runGemini(ctx: Context, apiKey: String, model: String, task: String) {
        val server = ApiServer(ctx, "", 0)
        val contents = JSONArray().put(
            JSONObject().put("role", "user")
                .put("parts", JSONArray().put(JSONObject().put("text", task)))
        )
        for (step in 1..MAX_STEPS) {
            if (cancel) {
                log("⛔ Roka gaya")
                return
            }
            val resp = callGemini(apiKey, model, contents)
            val cand = resp.optJSONArray("candidates")?.optJSONObject(0)
            val content = cand?.optJSONObject("content")
            val parts = content?.optJSONArray("parts")
            if (content == null || parts == null) {
                log("❌ Gemini ne jawab nahi diya: " + (cand?.optString("finishReason") ?: resp.toString().take(200)))
                return
            }
            contents.put(content) // jaisa aaya waisa wapas (thought signatures ke liye zaroori)
            val responses = JSONArray()
            for (i in 0 until parts.length()) {
                val p = parts.getJSONObject(i)
                if (p.has("text") && !p.optBoolean("thought") && p.getString("text").isNotBlank()) {
                    log("🤖 " + p.getString("text"))
                }
                val fc = p.optJSONObject("functionCall")
                if (fc != null) {
                    val name = fc.getString("name")
                    val args = fc.optJSONObject("args") ?: JSONObject()
                    log("→ $name $args")
                    val out = execTool(server, name, args)
                    responses.put(
                        JSONObject().put(
                            "functionResponse",
                            JSONObject().put("name", name)
                                .put("response", JSONObject().put("result", out.json.toString().take(15000)))
                        )
                    )
                }
            }
            if (responses.length() == 0) {
                log("✅ Khatam")
                return
            }
            contents.put(JSONObject().put("role", "user").put("parts", responses))
        }
        log("Max steps ($MAX_STEPS) poore ho gaye.")
    }

    private fun callGemini(apiKey: String, model: String, contents: JSONArray): JSONObject {
        val body = JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", SYSTEM))))
            .put("contents", contents)
            .put("tools", GEMINI_TOOLS)
        val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent"
        var attempt = 0
        while (true) {
            val (code, txt) = post(url, mapOf("x-goog-api-key" to apiKey), body)
            if (code in 200..299) return JSONObject(txt)
            if ((code == 429 || code == 503) && attempt < 3 && !cancel) {
                attempt++
                log("⏳ Gemini busy/limit ($code), 20 sec ruk raha hun... ($attempt/3)")
                Thread.sleep(20000)
                continue
            }
            throw Exception("Gemini API error $code: ${txt.take(300)}")
        }
    }
}
