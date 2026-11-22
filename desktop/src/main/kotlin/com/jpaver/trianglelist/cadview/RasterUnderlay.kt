package com.jpaver.trianglelist.cadview

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import org.jetbrains.skia.Image
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO

/** Axis-aligned image placement in the CAD model's own units, with Y up. */
data class RasterPlacement(val x: Double, val y: Double, val width: Double, val height: Double, val opacity: Float) {
    init {
        require(x.isFinite() && y.isFinite() && width.isFinite() && height.isFinite()) { "座標は有限の数値にしてください" }
        require(width > 0 && height > 0) { "幅と高さは正の数値にしてください" }
        require(opacity.isFinite() && opacity in 0f..1f) { "不透明度は0〜1にしてください" }
        require(x.toFloat().isFinite() && y.toFloat().isFinite() && width.toFloat().isFinite() && height.toFloat().isFinite()) { "座標が大きすぎます" }
    }

    companion object {
        /** Places the image inside two opposite model-space corners. */
        fun fromCorners(x1: Double, y1: Double, x2: Double, y2: Double, opacity: Float) =
            RasterPlacement(minOf(x1, x2), minOf(y1, y2), kotlin.math.abs(x2 - x1), kotlin.math.abs(y2 - y1), opacity)
    }
}

/** Holds both renderers' cached representation; the original drawing is untouched. */
data class RasterUnderlay(val file: File, val image: BufferedImage, val bitmap: ImageBitmap, val placement: RasterPlacement) {
    companion object {
        fun load(file: File, placement: RasterPlacement): RasterUnderlay {
            require(file.isFile) { "画像ファイルが見つかりません: $file" }
            val bytes = file.readBytes()
            val awt = ImageIO.read(bytes.inputStream()) ?: error("対応していない画像形式です")
            require(awt.width > 0 && awt.height > 0) { "画像が空です" }
            return RasterUnderlay(file.absoluteFile, awt, Image.makeFromEncoded(bytes).toComposeImageBitmap(), placement)
        }
    }
}
