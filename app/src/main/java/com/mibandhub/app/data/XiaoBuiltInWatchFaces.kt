package com.mibandhub.app.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.mibandhub.app.proto.xiaomi.XiaomiWatchfacePreviewStore
import org.json.JSONArray

/** manifest.json 里的一条 8 Pro 内置表盘。 */
data class XiaoBuiltInWatchFace(
    /** 表盘容器内的数字 id（已补丁成唯一的，避免手环侧互相覆盖）。 */
    val id: String,
    val name: String,
    val author: String,
    val source: String,
    val license: String,
    /** 风格分类（Scenic / Analog / Modern / Fitness / Retro），旧条目没有这个字段。 */
    val category: String?,
    val sizeBytes: Int,
    /** assets/watchfaces8pro/ 下的 .bin 文件名。 */
    val file: String,
    /** assets/watchfaces8pro/ 下的预览图文件名。 */
    val preview: String,
    val note: String?,
)

/**
 * 随 APK 打包的小米手环 8 Pro 内置表盘（assets/watchfaces8pro/）。
 *
 * 与手环 5 的 [BuiltInWatchFaces]（华米 UIHH 容器）完全独立：
 * 8 Pro 的表盘是小米 Vela 容器（5A A5 头），两者不通用，所以清单、读取、
 * 界面都各自一份 —— 型号分开是硬边界，不要图省事合并目录。
 *
 * 表盘 id 已在打包前补丁成唯一值（小米表盘按 id 管理槽位，同 id 安装会互相覆盖）；
 * 补丁与校验工具在 tools/watchfaces8pro/prepare_faces.py，往里加新表盘用它。
 */
object XiaoBuiltInWatchFaces {

    private const val DIR = "watchfaces8pro"

    /** manifest 解析失败就当没有内置表盘 —— 这只是入口之一，别让它崩掉整页。 */
    fun load(context: Context): List<XiaoBuiltInWatchFace> = runCatching {
        val json = context.assets.open("$DIR/manifest.json").use { it.readBytes().decodeToString() }
        val array = JSONArray(json)
        (0 until array.length()).map { i ->
            val o = array.getJSONObject(i)
            XiaoBuiltInWatchFace(
                id = o.getString("id"),
                name = o.getString("name"),
                author = o.getString("author"),
                source = o.getString("source"),
                license = o.getString("license"),
                category = o.optString("category").takeIf { it.isNotEmpty() },
                sizeBytes = o.getInt("sizeBytes"),
                file = o.getString("file"),
                preview = o.getString("preview"),
                note = o.optString("note").takeIf { it.isNotEmpty() },
            )
        }
    }.getOrDefault(emptyList())

    /** 表盘包本体（.bin 字节），字节原样交给手环。 */
    fun readPayload(context: Context, face: XiaoBuiltInWatchFace): ByteArray =
        context.assets.open("$DIR/${face.file}").use { it.readBytes() }

    /** 预览图；解码失败返回 null，界面降级成无图卡片。 */
    fun readPreview(context: Context, face: XiaoBuiltInWatchFace): Bitmap? = runCatching {
        context.assets.open("$DIR/${face.preview}").use {
            BitmapFactory.decodeStream(it)
        }
    }.getOrNull()

    /**
     * 把所有内置表盘的预览按 id 同步进 [XiaomiWatchfacePreviewStore]。
     *
     * 手环的 WF_LIST 只回 id/名字，不回预览图；之前只有在 App UI 里点「安装」才会
     * 写缓存，导致用 adb 调试通道（或从别处）装上的内置表盘在列表里全变成无图卡片。
     * 启动时幂等同步一次，任何安装路径都能显示预览。返回成功写入的张数。
     */
    fun syncPreviews(context: Context): Int =
        load(context).count { face ->
            val bitmap = readPreview(context, face) ?: return@count false
            XiaomiWatchfacePreviewStore.save(context, face.id, bitmap)
            true
        }
}
