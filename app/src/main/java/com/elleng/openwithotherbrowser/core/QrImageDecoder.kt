package com.elleng.openwithotherbrowser.core

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import com.google.zxing.BinaryBitmap
import com.google.zxing.ReaderException
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.multi.qrcode.QRCodeMultiReader
import com.google.zxing.qrcode.QRCodeReader

/**
 * 从图片中识别二维码内容（仅做解码，不判读是否为链接）。
 *
 * 复用 build.gradle 已引入的 com.google.zxing:core 核心库，
 * 与 BottomSheet 生成二维码用的是同一套 ZXing，避免为解码再引入新依赖。
 */
object QrImageDecoder {

    /**
     * 解码用最长边上限（px）。原图往往数千像素，二维码定位点稳定，
     * 1K 已绰绰有余；再大只会拖慢识别、徒增内存压力。
     */
    private const val MAX_SIDE = 1024

    /**
     * @return 图片中所有二维码的文本内容（去重、保序）；无二维码或解码失败返回空列表
     */
    fun decode(context: Context, uri: Uri): List<String> {
        // 授权中途被收回时 contentResolver.openInputStream 抛 SecurityException
        // （审查 P2）：识别失败按「无二维码」处理，不让调用方崩溃。
        val bitmap = try {
            loadBitmap(context, uri)
        } catch (e: SecurityException) {
            null
        } ?: return emptyList()
        val width = bitmap.width
        val height = bitmap.height
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        bitmap.recycle()

        val source = RGBLuminanceSource(width, height, pixels)
        val texts = LinkedHashSet<String>() // 去重且保留首次出现顺序

        // 1) 单码优先：QRCodeReader 对单码更稳、更快
        try {
            QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source)))
                .text?.takeIf { it.isNotBlank() }?.let(texts::add)
        } catch (_: ReaderException) {
            // 单码未命中：交给多码读码器兜底
        }

        // 2) 多码读码器：能解单码，也能拾回 1) 漏掉的并列二维码
        if (texts.isEmpty()) {
            try {
                QRCodeMultiReader().decodeMultiple(BinaryBitmap(HybridBinarizer(source)))
                    .forEach { it.text?.takeIf { t -> t.isNotBlank() }?.let(texts::add) }
            } catch (_: ReaderException) {
                // 确实没有可识别的二维码
            }
        }

        return texts.toList()
    }

    /**
     * 以边界优先的方式解码图片，约束最长边不超过 [MAX_SIDE]，避免一次性读入原图撑爆内存。
     */
    private fun loadBitmap(context: Context, uri: Uri): Bitmap? {
        val resolver = context.contentResolver

        // 先只取边界算出采样率
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        val (w, h) = bounds.outWidth to bounds.outHeight
        if (w <= 0 || h <= 0) return null

        val sample = maxOf(1, (maxOf(w, h).toFloat() / MAX_SIDE).toInt())
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val raw = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
            ?: return null

        // getPixels 要求 ARGB_8888；解码出其它 config 时转一份，避免读取异常
        return if (raw.config == Bitmap.Config.ARGB_8888) {
            raw
        } else {
            raw.copy(Bitmap.Config.ARGB_8888, false).also { raw.recycle() }
        }
    }
}
