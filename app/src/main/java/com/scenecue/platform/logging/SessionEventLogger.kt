package com.scenecue.platform.logging

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class SessionEventLogger(context: Context) {

    private val dir = File(context.applicationContext.filesDir, "outdoor_sessions").apply { mkdirs() }
    private val sessionFile = File(
        dir,
        "session-${SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())}.jsonl"
    )
    private val lock = Any()

    fun log(type: String, data: Map<String, Any?> = emptyMap()) {
        val obj = JSONObject()
        obj.put("ts", System.currentTimeMillis())
        obj.put("type", type)
        data.forEach { (key, value) ->
            obj.put(key, value ?: JSONObject.NULL)
        }
        synchronized(lock) {
            runCatching { sessionFile.appendText(obj.toString() + "\n") }
        }
    }

    fun currentPath(): String = sessionFile.absolutePath
}
