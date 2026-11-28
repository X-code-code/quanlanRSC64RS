package com.pointguide.android

import org.json.JSONArray
import org.json.JSONObject

object ConfigLoader {
    fun parseAny(rawText: String): GuideConfig {
        val trimmed = rawText.trimStart()
        return if (trimmed.startsWith("{")) {
            parse(rawText)
        } else {
            parseSimpleYaml(rawText)
        }
    }

    fun parse(jsonText: String): GuideConfig {
        val obj = JSONObject(jsonText)
        val homographyArr = obj.getJSONArray("homography")
        require(homographyArr.length() == 3) { "homography 必须是 3x3 矩阵" }
        val homography = (0 until 3).map { r ->
            val row = homographyArr.getJSONArray(r)
            require(row.length() == 3) { "homography 必须是 3x3 矩阵" }
            (0 until 3).map { c -> row.getDouble(c) }
        }

        val targetClasses = mutableListOf<String>()
        val clsArr: JSONArray? = obj.optJSONArray("target_classes")
        if (clsArr != null) {
            for (i in 0 until clsArr.length()) {
                targetClasses.add(clsArr.getString(i))
            }
        }

        val ptsArr = obj.getJSONArray("points")
        val points = (0 until ptsArr.length()).map { idx ->
            val p = ptsArr.getJSONObject(idx)
            Phosphene(
                id = p.getString("id"),
                x = p.getDouble("x"),
                y = p.getDouble("y"),
                width = p.optDouble("width", 0.055),
                height = p.optDouble("height", 0.065),
                angle = p.optDouble("angle", 0.0),
                shape = p.optString("shape", "ellipse"),
                brightness = p.optDouble("brightness", 0.9),
                enabled = p.optBoolean("enabled", true),
                channelId = p.optInt("channel_id", idx),
                currentMa = p.optDouble("current_ma", 1.0),
                frequencyHz = p.optInt("frequency_hz", 50),
                pulseWidthUs = p.optInt("pulse_width_us", 200),
                durationSec = p.optDouble("duration_sec", 0.25),
            )
        }
        validatePoints(points)

        return GuideConfig(
            schemaVersion = obj.optInt("schema_version", 1),
            name = obj.optString("name", ""),
            simulated = obj.optBoolean("simulated", true),
            viewAspect = obj.optDouble("view_aspect", 1.0),
            viewFovDeg = obj.optDouble("view_fov_deg", 24.0),
            viewingDistanceCm = obj.optDouble("viewing_distance_cm", 50.0),
            homography = homography,
            activationMode = obj.optString("activation_mode", "regions"),
            maxDistance = obj.optDouble("max_distance", 0.04),
            switchMargin = obj.optDouble("switch_margin", 0.0),
            switchDwellMs = obj.optDouble("switch_dwell_ms", 0.0),
            smoothingMs = obj.optDouble("smoothing_ms", 0.0),
            detectionConfidence = obj.optDouble("detection_confidence", 0.25),
            detectionStride = obj.optInt("detection_stride", 3),
            detectorGraceMs = obj.optDouble("detector_grace_ms", 500.0),
            targetClasses = targetClasses,
            handGuidance = obj.optBoolean("hand_guidance", false),
            points = points,
        )
    }

    private fun validatePoints(points: List<Phosphene>) {
        require(points.isNotEmpty()) { "光点列表不能为空" }
        val seenIds = HashSet<String>(points.size)
        val seenEnabledChannels = HashSet<Int>(points.size)
        for ((idx, p) in points.withIndex()) {
            require(p.id.isNotBlank()) { "第 ${idx + 1} 个光点缺少 id" }
            require(seenIds.add(p.id)) { "存在重复的光点 id：${p.id}" }
            require(p.x in 0.0..1.0 && p.y in 0.0..1.0) {
                "光点 ${p.id} 坐标 (${p.x}, ${p.y}) 超出 [0, 1] 范围"
            }
            require(p.width > 0.0 && p.height > 0.0) {
                "光点 ${p.id} 尺寸 (${p.width}, ${p.height}) 必须大于 0"
            }
            require(p.channelId in 0..63) {
                "光点 ${p.id} 的通道号 ${p.channelId} 超出 0..63 范围"
            }
            if (p.enabled) {
                require(seenEnabledChannels.add(p.channelId)) {
                    "存在重复启用的通道号：${p.channelId} (光点 ${p.id})"
                }
            }
            require(p.currentMa in 0.0..QuanlanStimulatorClient.MAX_SAFE_CURRENT_MA) {
                "光点 ${p.id} 电流 ${p.currentMa} mA 超出安全范围 (0..${QuanlanStimulatorClient.MAX_SAFE_CURRENT_MA} mA)"
            }
            require(p.frequencyHz in 1..200) {
                "光点 ${p.id} 频率 ${p.frequencyHz} Hz 超出 1..200 Hz 范围"
            }
            require(p.pulseWidthUs in 50..1000) {
                "光点 ${p.id} 脉宽 ${p.pulseWidthUs} us 超出 50..1000 us 范围"
            }
            require(p.durationSec in 0.05..5.0) {
                "光点 ${p.id} 时长 ${p.durationSec} s 超出 0.05..5.0 s 范围"
            }
        }
    }

    /**
     * Lightweight parser for Experica-style YAML phosphene calibration files.
     * Supports normalized [0, 1] coordinates (x/y) or visual-angle degrees (az/el or coord_unit: deg).
     */
    private fun parseSimpleYaml(yamlText: String): GuideConfig {
        var name = "Imported YAML"
        var viewFovDeg = 24.0
        var coordUnit = ""
        val targetClasses = mutableListOf<String>()
        val rawPoints = mutableListOf<MutableMap<String, String>>()
        var current: MutableMap<String, String>? = null
        var inPoints = false

        for (rawLine in yamlText.lines()) {
            val line = rawLine.substringBefore('#').trim()
            if (line.isEmpty()) continue
            if (line == "points:" || line == "phosphenes:") {
                inPoints = true
                continue
            }
            if (!inPoints) {
                val idx = line.indexOf(':')
                if (idx > 0) {
                    val k = line.substring(0, idx).trim().lowercase()
                    val v = line.substring(idx + 1).trim().trim('"', '\'')
                    when (k) {
                        "name" -> if (v.isNotEmpty()) name = v
                        "view_fov_deg" -> v.toDoubleOrNull()?.let { viewFovDeg = it }
                        "coord_unit", "unit" -> coordUnit = v.lowercase()
                        "target_classes" -> {
                            v.removePrefix("[").removeSuffix("]")
                                .split(',')
                                .map { it.trim().trim('"', '\'') }
                                .filter { it.isNotEmpty() }
                                .forEach { targetClasses.add(it) }
                        }
                    }
                }
                continue
            }
            if (line.startsWith("-")) {
                current = mutableMapOf()
                rawPoints.add(current)
                val rest = line.removePrefix("-").trim()
                val idx = rest.indexOf(':')
                if (idx > 0) {
                    current[rest.substring(0, idx).trim().lowercase()] =
                        rest.substring(idx + 1).trim().trim('"', '\'')
                }
            } else if (current != null) {
                val idx = line.indexOf(':')
                if (idx > 0) {
                    current[line.substring(0, idx).trim().lowercase()] =
                        line.substring(idx + 1).trim().trim('"', '\'')
                }
            }
        }

        require(viewFovDeg > 0.0) { "view_fov_deg 必须大于 0" }
        require(rawPoints.isNotEmpty()) { "YAML 中未找到 points/phosphenes 列表" }
        val forceDeg = coordUnit == "deg" || coordUnit == "degree" || coordUnit == "degrees"
        val points = rawPoints.mapIndexed { idx, map ->
            val hasAzEl = map.containsKey("az") || map.containsKey("el")
            val useDeg = forceDeg || hasAzEl
            val rawX = (if (hasAzEl) map["az"] else map["x"])?.toDoubleOrNull()
                ?: throw IllegalArgumentException("第 ${idx + 1} 个光点缺少 x/az 坐标")
            val rawY = (if (hasAzEl) map["el"] else map["y"])?.toDoubleOrNull()
                ?: throw IllegalArgumentException("第 ${idx + 1} 个光点缺少 y/el 坐标")
            val normX = if (useDeg) (0.5 + rawX / viewFovDeg).coerceIn(0.05, 0.95) else rawX
            val normY = if (useDeg) (0.5 - rawY / viewFovDeg).coerceIn(0.05, 0.95) else rawY
            Phosphene(
                id = map["id"] ?: "E${idx + 1}",
                x = normX,
                y = normY,
                width = map["width"]?.toDoubleOrNull() ?: 0.075,
                height = map["height"]?.toDoubleOrNull() ?: 0.085,
                enabled = map["enabled"]?.lowercase()?.let { it != "false" && it != "0" } ?: true,
                channelId = map["channel_id"]?.toIntOrNull() ?: map["channel"]?.toIntOrNull() ?: idx,
                currentMa = map["current_ma"]?.toDoubleOrNull() ?: map["current"]?.toDoubleOrNull() ?: 1.0,
                frequencyHz = map["frequency_hz"]?.toIntOrNull() ?: map["freq"]?.toIntOrNull() ?: 50,
                pulseWidthUs = map["pulse_width_us"]?.toIntOrNull() ?: map["pw"]?.toIntOrNull() ?: 200,
                durationSec = map["duration_sec"]?.toDoubleOrNull() ?: 0.25,
            )
        }
        validatePoints(points)
        return GuideConfig(
            name = name,
            simulated = false,
            viewFovDeg = viewFovDeg,
            activationMode = "regions",
            targetClasses = targetClasses,
            points = points,
        )
    }
}
