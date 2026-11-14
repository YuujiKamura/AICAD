package com.jpaver.trianglelist.agent

import com.jpaver.trianglelist.cadview.AwtCadPanel
import com.jpaver.trianglelist.dxf.SfcParser
import java.awt.image.BufferedImage
import java.io.File
import java.nio.charset.Charset
import javax.imageio.ImageIO

/** SFC を絵にする(目視用の PNG と、電子納品支援の縮小画像 JPEG)。描画は AICAD のビューワ(AwtCadPanel) */
object DrawingImages {

    private fun draw(sfc: File, w: Int, h: Int, guides: Boolean, whiteBack: Boolean): BufferedImage {
        System.setProperty("java.awt.headless", "true")
        val back = SfcParser().parse(sfc.readText(Charset.forName("MS932")))
        val panel = AwtCadPanel()
        panel.setBounds(0, 0, w, h)
        if (!guides) panel.showGuides = false
        panel.setParseResult(back.copy(texts = back.texts.filter { it.text.isNotEmpty() }))
        val img = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        img.createGraphics().also { g ->
            if (whiteBack) { g.color = java.awt.Color.WHITE; g.fillRect(0, 0, w, h) }
            panel.paint(g); g.dispose()
        }
        return img
    }

    /** 目視用 1800x1272 の PNG(`<in> <out.sfc> --png` と同じ絵) */
    fun png(sfc: File, out: File) {
        ImageIO.write(draw(sfc, 1800, 1272, guides = true, whiteBack = false), "png", out)
    }

    /** 電子納品支援の縮小画像: SFC を 200x200 の白地に描いて JPEG にする(手本の取り込みの縮小画像も 200x200 JPEG) */
    fun thumbnailJpeg(sfc: File): ByteArray =
        java.io.ByteArrayOutputStream().also { ImageIO.write(draw(sfc, 200, 200, guides = false, whiteBack = true), "jpg", it) }.toByteArray()
}
