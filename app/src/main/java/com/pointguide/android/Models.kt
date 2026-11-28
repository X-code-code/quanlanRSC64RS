package com.pointguide.android

import kotlin.math.max
import kotlin.math.min

data class Box(
    val x1: Double,
    val y1: Double,
    val x2: Double,
    val y2: Double,
) {
    val centerX: Double get() = (x1 + x2) / 2.0
    val centerY: Double get() = (y1 + y2) / 2.0
    val area: Double get() = max(0.0, x2 - x1) * max(0.0, y2 - y1)

    fun valid(): Boolean =
        x1.isFinite() && y1.isFinite() && x2.isFinite() && y2.isFinite() &&
            x1 >= 0.0 && x2 <= 1.0 && y1 >= 0.0 && y2 <= 1.0 &&
            x1 < x2 && y1 < y2 && area > 1e-5

    fun iou(other: Box): Double {
        val inter = max(0.0, min(x2, other.x2) - max(x1, other.x1)) *
            max(0.0, min(y2, other.y2) - max(y1, other.y1))
        return inter / max(1e-9, area + other.area - inter)
    }
}

data class Detection(
    val box: Box,
    val confidence: Double,
    val label: String,
    val classId: Int = -1,
)

data class TargetResult(
    val status: String = "searching",
    val box: Box? = null,
    val label: String = "",
    val confidence: Double? = null,
    val source: String = "none",
)

data class GuideResult(
    val pointId: String? = null,
    val centerX: Double? = null,
    val centerY: Double? = null,
    val distance: Double? = null,
    val reason: String = "no_target",
)

data class Phosphene(
    val id: String,
    val x: Double,
    val y: Double,
    val width: Double = 0.055,
    val height: Double = 0.065,
    val angle: Double = 0.0,
    val shape: String = "ellipse",
    val brightness: Double = 0.9,
    val enabled: Boolean = true,
    val channelId: Int = 0,
    val currentMa: Double = 1.0,
    val frequencyHz: Int = 50,
    val pulseWidthUs: Int = 200,
    val durationSec: Double = 0.25,
)

data class GuideConfig(
    val schemaVersion: Int = 1,
    val name: String = "",
    val simulated: Boolean = true,
    val viewAspect: Double = 1.0,
    val viewFovDeg: Double = 24.0,
    val viewingDistanceCm: Double = 50.0,
    val homography: List<List<Double>> = listOf(
        listOf(1.0, 0.0, 0.0),
        listOf(0.0, 1.0, 0.0),
        listOf(0.0, 0.0, 1.0),
    ),
    val activationMode: String = "regions",
    val maxDistance: Double = 0.04,
    val switchMargin: Double = 0.0,
    val switchDwellMs: Double = 0.0,
    val smoothingMs: Double = 0.0,
    val detectionConfidence: Double = 0.25,
    val detectionStride: Int = 3,
    val detectorGraceMs: Double = 500.0,
    val targetClasses: List<String> = emptyList(),
    val handGuidance: Boolean = false,
    val points: List<Phosphene> = emptyList(),
)

object CocoClasses {
    val NAMES: List<String> = listOf(
        "person", "bicycle", "car", "motorcycle", "airplane", "bus", "train", "truck", "boat", "traffic light",
        "fire hydrant", "stop sign", "parking meter", "bench", "bird", "cat", "dog", "horse", "sheep", "cow",
        "elephant", "bear", "zebra", "giraffe", "backpack", "umbrella", "handbag", "tie", "suitcase", "frisbee",
        "skis", "snowboard", "sports ball", "kite", "baseball bat", "baseball glove", "skateboard", "surfboard",
        "tennis racket", "bottle", "wine glass", "cup", "fork", "knife", "spoon", "bowl", "banana", "apple",
        "sandwich", "orange", "broccoli", "carrot", "hot dog", "pizza", "donut", "cake", "chair", "couch",
        "potted plant", "bed", "dining table", "toilet", "tv", "laptop", "mouse", "remote", "keyboard",
        "cell phone", "microwave", "oven", "toaster", "sink", "refrigerator", "book", "clock", "vase",
        "scissors", "teddy bear", "hair drier", "toothbrush",
    )

    private val DISPLAY = mapOf(
        "person" to "人", "bicycle" to "自行车", "car" to "汽车", "motorcycle" to "摩托车", "airplane" to "飞机",
        "bus" to "公交车", "train" to "火车", "truck" to "卡车", "boat" to "船", "traffic light" to "红绿灯",
        "fire hydrant" to "消防栓", "stop sign" to "停车标志", "parking meter" to "停车计时器", "bench" to "长椅",
        "bird" to "鸟", "cat" to "猫", "dog" to "狗", "horse" to "马", "sheep" to "羊", "cow" to "牛",
        "elephant" to "大象", "bear" to "熊", "zebra" to "斑马", "giraffe" to "长颈鹿", "backpack" to "背包",
        "umbrella" to "雨伞", "handbag" to "手提包", "tie" to "领带", "suitcase" to "行李箱", "frisbee" to "飞盘",
        "skis" to "滑雪板", "snowboard" to "单板滑雪板", "sports ball" to "球", "kite" to "风筝",
        "baseball bat" to "棒球棒", "baseball glove" to "棒球手套", "skateboard" to "滑板",
        "surfboard" to "冲浪板", "tennis racket" to "网球拍", "bottle" to "瓶子", "wine glass" to "高脚杯",
        "cup" to "杯子", "fork" to "叉子", "knife" to "刀", "spoon" to "勺子", "bowl" to "碗",
        "banana" to "香蕉", "apple" to "苹果", "sandwich" to "三明治", "orange" to "橙子", "broccoli" to "西兰花",
        "carrot" to "胡萝卜", "hot dog" to "热狗", "pizza" to "披萨", "donut" to "甜甜圈", "cake" to "蛋糕",
        "chair" to "椅子", "couch" to "沙发", "potted plant" to "盆栽", "bed" to "床", "dining table" to "桌子",
        "toilet" to "马桶", "tv" to "显示器", "laptop" to "笔记本电脑", "mouse" to "鼠标", "remote" to "遥控器",
        "keyboard" to "键盘", "cell phone" to "手机", "microwave" to "微波炉", "oven" to "烤箱",
        "toaster" to "烤面包机", "sink" to "水槽", "refrigerator" to "冰箱", "book" to "书", "clock" to "时钟",
        "vase" to "花瓶", "scissors" to "剪刀", "teddy bear" to "玩具熊", "hair drier" to "吹风机",
        "toothbrush" to "牙刷",
    )

    fun display(name: String): String = DISPLAY[name] ?: name
}
