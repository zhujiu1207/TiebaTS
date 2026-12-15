package gm.tieba.tabswitch.hooker.eliminate

import org.json.JSONArray

internal fun JSONArray.withoutAbTestSid(prefix: String): JSONArray {
    val filtered = JSONArray()
    for (index in 0 until length()) {
        val experiment = optJSONObject(index) ?: return this
        if (!experiment.optString("sid").startsWith(prefix)) filtered.put(experiment)
    }
    return if (filtered.length() == length()) this else filtered
}
