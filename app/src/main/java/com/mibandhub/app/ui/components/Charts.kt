package com.mibandhub.app.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.mibandhub.app.data.SleepNightRecord
import com.mibandhub.app.data.SleepStage

/** 折线图：带渐变填充，数值区间自动贴合数据（不写死 0 基线，心率看着才有起伏）。 */
@Composable
fun Sparkline(
    values: List<Float>,
    modifier: Modifier = Modifier,
    color: Color,
    strokeWidth: Dp = 2.5.dp,
    showFill: Boolean = true,
) {
    if (values.size < 2) {
        Box(modifier)
        return
    }
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val minV = values.min()
        val maxV = values.max()
        val range = (maxV - minV).takeIf { it > 0.0001f } ?: 1f
        val dx = w / (values.size - 1)

        fun yOf(v: Float) = h - ((v - minV) / range) * (h * 0.82f) - h * 0.09f

        val line = Path()
        values.forEachIndexed { i, v ->
            val x = i * dx
            val y = yOf(v)
            if (i == 0) line.moveTo(x, y) else line.lineTo(x, y)
        }

        if (showFill) {
            val filled = Path().apply {
                addPath(line)
                lineTo(w, h)
                lineTo(0f, h)
                close()
            }
            drawPath(
                path = filled,
                brush = Brush.verticalGradient(
                    listOf(color.copy(alpha = 0.30f), color.copy(alpha = 0.02f)),
                ),
            )
        }

        drawPath(
            path = line,
            color = color,
            style = Stroke(width = strokeWidth.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
        )
    }
}

/** 把一条曲线上的某个位置画个点（用于高亮最高/最低点）。 */
@Composable
fun SparklineMarker(
    values: List<Float>,
    index: Int,
    modifier: Modifier = Modifier,
    color: Color,
) {
    if (values.size < 2 || index !in values.indices) {
        Box(modifier)
        return
    }
    Canvas(modifier) {
        val minV = values.min()
        val maxV = values.max()
        val range = (maxV - minV).takeIf { it > 0.0001f } ?: 1f
        val dx = size.width / (values.size - 1)
        val x = index * dx
        val y = size.height - ((values[index] - minV) / range) * (size.height * 0.82f) - size.height * 0.09f
        drawCircle(color, radius = 4.dp.toPx(), center = Offset(x, y))
        drawCircle(Color.White, radius = 1.6.dp.toPx(), center = Offset(x, y))
    }
}

fun SleepStage.displayColor(): Color = when (this) {
    SleepStage.DEEP -> Color(0xFF5B4BE0)
    SleepStage.LIGHT -> Color(0xFF7C6CF7)
    SleepStage.REM -> Color(0xFF3AA0FF)
    SleepStage.AWAKE -> Color(0xFFFFA23A)
}

fun SleepStage.label(): String = when (this) {
    SleepStage.DEEP -> "深睡"
    SleepStage.LIGHT -> "浅睡"
    SleepStage.REM -> "快速眼动"
    SleepStage.AWAKE -> "清醒"
}

/** 睡眠分期条：按分钟数横向堆叠，一眼看出结构。 */
@Composable
fun SleepStageBar(
    segments: List<SleepStageSegment>,
    modifier: Modifier = Modifier,
    height: Dp = 14.dp,
) {
    val shape = RoundedCornerShape(height / 2)
    // 0 分钟的段不能进 weight() —— Compose 对 weight(0) 直接抛
    // IllegalArgumentException（真机闪退过），过滤掉；全部为 0 时画空轨道。
    val visible = segments.filter { it.minutes > 0 }
    if (visible.isEmpty()) {
        Box(
            modifier
                .height(height)
                .clip(shape)
                .background(MaterialTheme.colorScheme.surfaceVariant),
        )
        return
    }
    val total = visible.sumOf { it.minutes }.toFloat()
    Row(
        modifier
            .height(height)
            .clip(shape),
    ) {
        visible.forEach { seg ->
            Box(
                Modifier
                    .weight(seg.minutes / total)
                    .fillMaxHeight()
                    .background(seg.stage.displayColor()),
            )
        }
    }
}

/** 图表用的极简数据结构，避免把界面逻辑渗进数据层。 */
data class SleepStageSegment(val stage: SleepStage, val minutes: Int)

/**
 * 睡眠趋势图（Apple Health 风格）：Y 轴是「前一天 18:00 → 当天 18:00」的 24 小时刻度，
 * 每一晚画一根从入睡时刻铺到醒来时刻的竖条，条内按分期分钟数比例分色。
 *
 * 数据里只有各分期的**分钟数**、没有分期的具体时刻，所以条内分段是按比例近似摆放的
 * （深睡靠入睡侧、浅睡居中、REM 与清醒靠醒来侧），看趋势够用，别当精确翻身图看。
 * 分段总分钟数不足入睡跨度时按比例拉伸铺满整段。
 */
@Composable
fun SleepTrendChart(
    nights: List<SleepNightRecord>,
    modifier: Modifier = Modifier,
    selectedIndex: Int = -1,
    onBarTap: ((Int) -> Unit)? = null,
) {
    if (nights.isEmpty()) {
        Box(modifier)
        return
    }
    Row(modifier) {
        Box(
            Modifier
                .weight(1f)
                .fillMaxHeight()
                .then(
                    if (onBarTap != null) {
                        Modifier.pointerInput(nights, onBarTap) {
                            detectTapGestures { offset ->
                                val w = size.width.toFloat()
                                val gap = w * 0.02f
                                val slot = (w - gap * (nights.size - 1)) / nights.size + gap
                                val index = (offset.x / slot).toInt().coerceIn(0, nights.size - 1)
                                onBarTap(index)
                            }
                        }
                    } else {
                        Modifier
                    },
                ),
        ) {
            // MaterialTheme 的读取要在可组合作用域里做，DrawScope 内取不到
            val gridColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f)
            Canvas(Modifier.fillMaxSize()) {
                val w = size.width
                val h = size.height

                // 刻度线：18:00 起每 4 小时一条，共 7 条（首尾贴上下边缘）
                for (i in 0..6) {
                    val y = i / 6f * h
                    drawLine(gridColor, Offset(0f, y), Offset(w, y), strokeWidth = 1f)
                }

                val gap = w * 0.02f
                val barW = (w - gap * (nights.size - 1)) / nights.size
                val hasSelection = selectedIndex in nights.indices
                val anchor = 18 * 60

                fun frac(minuteOfDay: Int): Float =
                    (((minuteOfDay - anchor) % 1440 + 1440) % 1440) / 1440f

                nights.forEachIndexed { i, night ->
                    val startF = frac(night.bedMinutes)
                    val endF = frac(night.wakeMinutes)
                    // 入睡→醒来在「18:00 锚点」轴上的总跨度；跨零点自动绕回
                    val spanF = (endF - startF + 1f) % 1f
                    if (spanF <= 0.0001f) return@forEachIndexed

                    // 条内分段：深睡靠入睡侧 → 浅睡 → REM → 清醒靠醒来侧
                    val segs = listOf(
                        SleepStage.DEEP to night.deepMinutes,
                        SleepStage.LIGHT to night.lightMinutes,
                        SleepStage.REM to night.remMinutes,
                        SleepStage.AWAKE to night.awakeMinutes,
                    )
                    val sumMin = segs.sumOf { it.second }
                    if (sumMin <= 0) return@forEachIndexed

                    val baseAlpha = if (hasSelection && i != selectedIndex) 0.45f else 1f
                    val x = i * (barW + gap)

                    var cursor = startF
                    segs.forEach { (stage, minutes) ->
                        if (minutes <= 0) return@forEach
                        val lenF = minutes / sumMin.toFloat() * spanF
                        // 分段可能跨过轴底（18:00），拆成两段画
                        var a = cursor
                        var remaining = lenF
                        while (remaining > 1e-5f) {
                            val segEnd = minOf(a + remaining, 1f)
                            drawRect(
                                color = stage.displayColor().copy(alpha = baseAlpha),
                                topLeft = Offset(x, a * h),
                                size = androidx.compose.ui.geometry.Size(barW, (segEnd - a) * h),
                            )
                            remaining -= segEnd - a
                            a = 0f
                        }
                        cursor = (cursor + lenF) % 1f
                    }
                }
            }
        }

        // Y 轴时刻标签：7 个刻度均匀分布，和上面的刻度线一一对齐
        Column(
            Modifier
                .padding(start = 6.dp)
                .fillMaxHeight(),
            verticalArrangement = Arrangement.SpaceBetween,
            horizontalAlignment = Alignment.End,
        ) {
            listOf("18:00", "22:00", "02:00", "06:00", "10:00", "14:00", "18:00").forEach {
                Text(
                    it,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/**
 * 柱状图：近 N 天的睡眠时长。
 *
 * 传 [onBarTap] 后整张图可点 —— 按 x 落点换算成第几根柱子，睡眠页靠它实现
 * 「点任意一天看那一晚」。已选中时其余柱子压暗一点，选中项一眼可见。
 */
@Composable
fun MiniBarChart(
    values: List<Float>,
    modifier: Modifier = Modifier,
    color: Color,
    selectedIndex: Int = -1,
    selectedColor: Color = color,
    onBarTap: ((Int) -> Unit)? = null,
) {
    if (values.isEmpty()) {
        Box(modifier)
        return
    }
    Box(
        modifier.then(
            if (onBarTap != null) {
                Modifier.pointerInput(values, onBarTap) {
                    detectTapGestures { offset ->
                        val w = size.width.toFloat()
                        val gap = w * 0.02f
                        val slot = (w - gap * (values.size - 1)) / values.size + gap
                        val index = (offset.x / slot).toInt().coerceIn(0, values.size - 1)
                        onBarTap(index)
                    }
                }
            } else {
                Modifier
            },
        ),
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val maxV = values.max().takeIf { it > 0f } ?: 1f
            val gap = size.width * 0.02f
            val barW = (size.width - gap * (values.size - 1)) / values.size
            val hasSelection = selectedIndex in values.indices
            values.forEachIndexed { i, v ->
                val h = (v / maxV) * size.height
                val x = i * (barW + gap)
                val base = if (i == selectedIndex) selectedColor else color
                val paint = if (hasSelection && i != selectedIndex) base.copy(alpha = 0.55f) else base
                drawRoundRect(
                    color = paint,
                    topLeft = Offset(x, size.height - h),
                    size = androidx.compose.ui.geometry.Size(barW, h),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(barW / 2.5f, barW / 2.5f),
                )
            }
        }
    }
}
