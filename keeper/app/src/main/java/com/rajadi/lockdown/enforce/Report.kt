package com.rajadi.lockdown.enforce

import org.json.JSONArray
import org.json.JSONObject

enum class Status { OK, WARN, FAIL }

data class ReportLine(val area: String, val item: String, val status: Status, val detail: String)

/** What Keeper did on its last pass, shown on the Admin screen. */
class Report(
    val createdAt: Long = System.currentTimeMillis(),
    val lines: MutableList<ReportLine> = mutableListOf(),
) {
    fun ok(area: String, item: String, detail: String = "") = add(area, item, Status.OK, detail)
    fun warn(area: String, item: String, detail: String = "") = add(area, item, Status.WARN, detail)
    fun fail(area: String, item: String, detail: String = "") = add(area, item, Status.FAIL, detail)

    val warnings: Int get() = lines.count { it.status == Status.WARN }
    val failures: Int get() = lines.count { it.status == Status.FAIL }

    private fun add(area: String, item: String, status: Status, detail: String) {
        lines += ReportLine(area, item, status, detail)
    }

    fun toJson(): String {
        val array = JSONArray()
        lines.forEach {
            array.put(
                JSONObject()
                    .put("area", it.area)
                    .put("item", it.item)
                    .put("status", it.status.name)
                    .put("detail", it.detail),
            )
        }
        return JSONObject().put("createdAt", createdAt).put("lines", array).toString()
    }

    companion object {
        fun fromJson(text: String): Report {
            val root = JSONObject(text)
            val array = root.getJSONArray("lines")
            val lines = MutableList(array.length()) { index ->
                val line = array.getJSONObject(index)
                ReportLine(
                    area = line.getString("area"),
                    item = line.getString("item"),
                    status = Status.valueOf(line.getString("status")),
                    detail = line.optString("detail"),
                )
            }
            return Report(root.getLong("createdAt"), lines)
        }
    }
}
