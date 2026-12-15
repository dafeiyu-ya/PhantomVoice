package com.phantomvoice.app.data

import org.json.JSONArray
import org.json.JSONObject

/**
 * Android 平台 `org.json.JSONObject.optString(key, fallback)` 在字段为显式 JSON `null`
 * 时会返回字面量 `"null"` 而非 [fallback]；统一先判定 `isNull` 避免把 `"null"` 当有效文本处理。
 */
internal fun JSONObject.optSafeString(key: String, fallback: String = ""): String =
    if (!has(key) || isNull(key)) fallback else optString(key, fallback)

internal fun JSONArray.optSafeString(index: Int, fallback: String = ""): String =
    if (index < 0 || index >= length() || isNull(index)) fallback else optString(index, fallback)
