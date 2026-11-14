package com.jpaver.trianglelist.agent

import com.jpaver.trianglelist.cadview.DrawnText
import com.jpaver.trianglelist.dxf.DxfLine
import com.jpaver.trianglelist.dxf.DxfParseResult
import com.jpaver.trianglelist.pdf.DrawingPdfExporter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.geom.Point2D
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import java.util.zip.Deflater

class ViewerPerceptionTest {
    private val ms932 = Charset.forName("MS932")
    private fun le(n: Int) = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN)
    private fun textRecord(x: Double, y: Double, value: String, vertical: Boolean): ByteArray {
        val body = ByteArrayOutputStream()
        body.write(le(80).putInt(112).putShort(13).putShort(0).putInt(8).putShort(1).putShort(1)
            .putDouble(x).putDouble(y).putDouble(0.0).putDouble(1750.0).putDouble(1500.0)
            .putDouble(70.0).putDouble(0.0).put(0x09).put(0x00)
            .put(if (vertical) 0x21 else 0x20).put(0x00).put(0x64).put(0x40).put(0x02).put(0x40).array())
        body.write("ＭＳ ゴシック".toByteArray(ms932)); body.write(0)
        body.write(value.toByteArray(ms932)); body.write(0); body.write(ByteArray(8))
        val bytes = body.toByteArray()
        return ByteArrayOutputStream().also { o ->
            o.write(byteArrayOf(0x03,0x00,0x05,0x00,0x1e))
            o.write(le(4).putInt(bytes.size).array()); o.write(0x0f)
            o.write(le(4).putInt(bytes.size).array()); o.write(bytes)
        }.toByteArray()
    }
    private fun tfv(): ByteArray {
        val raw = textRecord(5000.0,5000.0,"横書",false) +
            textRecord(15000.0,5000.0,"白線(実線）",true)
        val deflater = Deflater().also { it.setInput(raw); it.finish() }
        val buffer = ByteArray(65536); val packed = ByteArrayOutputStream()
        while (!deflater.finished()) packed.write(buffer,0,deflater.deflate(buffer))
        deflater.end()
        return "TFAS".toByteArray() + ByteArray(4) + packed.toByteArray()
    }

    /** Five production entry labels x two formats x two directions. The GUI's three entry points call loadCadFile. */
    @Test fun entryModelsAgreeForAllTwentyCombinations() {
        val cwd = File(System.getProperty("user.dir"))
        val root = if (cwd.name == "desktop") cwd.parentFile else cwd
        val dir = File(root, "_viewer_fix/test-fixtures").apply { mkdirs() }
        val tfv = File(dir,"entry.tfv").also { it.writeBytes(tfv()) }
        assertEquals(listOf(1,2), com.jpaver.trianglelist.pdf.TfvTextStyles.read(tfv.readBytes()).map { it.recordNumber })
        val base = DenshiPipeline.load(tfv)!!
        assertEquals(2,base.texts.size)
        val framed = base.copy(lines=listOf(DxfLine(0.0,0.0,84100.0,0.0)))
        val sfc = File(dir,"entry.sfc").also { it.writeText(DxfToSfc.convert(framed,"entry","entry.sfc").sfc,ms932) }
        for (file in listOf(tfv,sfc)) {
            val canonical = DenshiPipeline.load(file)!!
            assertEquals(2, canonical.texts.size)
            for (entry in listOf("menu","drag","cp","png","pdf")) {
                val actual = if (entry == "pdf") DrawingPdfExporter.load(file)!! else DenshiPipeline.load(file)!!
                assertEquals("$entry ${file.extension}",canonical,actual)
                for (vertical in listOf(false,true)) {
                    val text = actual.texts.single { it.vertical == vertical }
                    assertEquals("$entry ${file.extension} direction=$vertical",
                        if (vertical) "白線(実線）" else "横書",text.text)
                    assertTrue("$entry ${file.extension} width",text.charWidth!! > 0)
                    if (vertical || file.extension == "tfv")
                        assertTrue("$entry ${file.extension} spacing",text.charSpacing > 0)
                }
            }
        }
    }

    private fun drawn(i: Int, content: String, x0: Double, y0: Double, x1: Double, y1: Double,
                      vertical: Boolean = false): DrawnText {
        val corners = listOf(Point2D.Double(x0,y0),Point2D.Double(x1,y0),
            Point2D.Double(x1,y1),Point2D.Double(x0,y1))
        return DrawnText(i,content,i,"text",7,vertical,5.0,0.0,corners,
            listOf(DrawnText.Glyph('A',corners)))
    }

    @Test fun overlapUsesActualGlyphsAndIgnoresSeparatedText() {
        val records = listOf(drawn(0,"A",0.0,0.0,10.0,10.0),
            drawn(1,"B",5.0,0.0,15.0,10.0),drawn(2,"C",20.0,0.0,30.0,10.0))
        val result = LayoutReport.analyze(records,DxfParseResult(),emptyMap(),null)
        assertEquals(1,result.summary.overlaps)
        assertEquals(listOf(0,1),result.findings.single().indices)
    }

    @Test fun titleCellOverflowAndSourceDirectionAreDetected() {
        val lines = listOf(DxfLine(700.0,10.0,700.0,100.0),
            DxfLine(820.0,10.0,820.0,100.0),
            DxfLine(700.0,10.0,820.0,10.0),
            DxfLine(700.0,100.0,820.0,100.0))
        val record = drawn(0,"outside",698.0,-60.0,712.0,-50.0)
        val result = LayoutReport.analyze(listOf(record),DxfParseResult(lines=lines),
            mapOf(0 to true),doubleArrayOf(0.0,0.0,841.0,594.0))
        assertEquals(1,result.summary.overflow)
        assertEquals(1,result.summary.wrongDirection)
    }

    @Test fun referencePositionDeviationIsDetected() {
        val record = drawn(0,"A",100.0,-100.0,110.0,-90.0)
        val result = LayoutReport.analyze(listOf(record),DxfParseResult(),emptyMap(),
            doubleArrayOf(0.0,0.0,841.0,594.0),
            listOf(LayoutReport.ReferenceText("A",120.0,499.0,10.0)))
        assertEquals(1,result.summary.referenceDeviation)
    }
}
