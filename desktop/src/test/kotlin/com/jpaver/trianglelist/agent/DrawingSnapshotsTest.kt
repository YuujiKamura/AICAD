package com.jpaver.trianglelist.agent

import com.jpaver.trianglelist.agent.DrawingSnapshots.EntityKind
import com.jpaver.trianglelist.agent.TfvTextRestyle.Polyline
import com.jpaver.trianglelist.agent.TfvTextRestyle.Text
import com.jpaver.trianglelist.dxf.TfvCodes
import com.jpaver.trianglelist.dxf.TfvContainer
import com.jpaver.trianglelist.dxf.TfvDecoder
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import java.nio.file.Files
import java.time.LocalDateTime
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DrawingSnapshotsTest {

    private val ms932: Charset = Charset.forName("MS932")
    private val fontBytes = "ＭＳ ゴシック".toByteArray(ms932)

    private fun tmpDir(): File = Files.createTempDirectory("snapshots-test-").toFile()

    /** TfvTextRestyleTest と同じ形式で、レイヤ表・ポリライン・塗り・線・円・円弧・文字を持つ合成 tfv バイト列を作る */
    internal data class Spec(
        val layers: List<TfvDecoder.Layer> = listOf(
            TfvDecoder.Layer(13, "C-BGD", 3),
            TfvDecoder.Layer(14, "D-STR", 3),
        ),
        val lines: List<Pair<Int, Double>> = emptyList(), // (layerId, y)
        val circles: List<Pair<Int, Double>> = emptyList(), // (layerId, r)
        val arcs: List<Pair<Int, Double>> = emptyList(), // (layerId, r)
        val polylines: List<Pair<Int, Polyline>> = emptyList(), // (layerId, poly)
        val fills: List<Pair<Int, List<Pair<Double, Double>>>> = emptyList(), // (layerId, 3+ pts)
        val texts: List<Pair<Int, Text>> = emptyList(), // (layerId, text)
    )

    companion object {
        private val ms932: Charset = Charset.forName("MS932")
        private val fontBytes = "ＭＳ ゴシック".toByteArray(ms932)

        private fun le(n: Int): ByteBuffer = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN)

        private fun wrapRecord(body: ByteArray): ByteArray =
            le(10 + body.size + 5).put(0x1E).putInt(body.size).put(0x0F).putInt(body.size).put(body).put(0x1E).putInt(0).array()

        private fun layerTableChunk(entries: List<TfvDecoder.Layer>): ByteArray {
            val out = java.io.ByteArrayOutputStream()
            for (e in entries) {
                val nb = e.name.toByteArray(ms932)
                out.write(byteArrayOf(0x0F, nb.size.toByte(), 0, 0, 0))
                out.write(nb)
                out.write(byteArrayOf(0x0A, 0x05, 0x14, e.flag.toByte()))
            }
            return out.toByteArray()
        }

        internal fun makeTfv(spec: Spec = Spec()): ByteArray {
            val header = ByteArray(TfvContainer.HEADER_SIZE).also { "TFAS".toByteArray().copyInto(it) }
            val chunks = mutableListOf(
                TfvContainer.Chunk(0x1001, 5, layerTableChunk(spec.layers)),
                TfvContainer.Chunk(0x1003, 5, ByteArray(0)),
            )
            var nextId = 40
            fun emit(type: Int, body: ByteArray) {
                chunks += TfvContainer.Chunk(2, 5, le(8).putInt(nextId++).putInt(type).array())
                chunks += TfvContainer.Chunk(3, 5, wrapRecord(body))
                chunks += TfvContainer.Chunk(5, 5, ByteArray(0))
            }
            // 水平線 (recLen = 0x28 = 40, tval = 24)
            for ((layerId, y) in spec.lines) {
                val body = le(40).putInt(24).putShort(layerId.toShort()).putShort(0).putInt(1).putShort(1).putShort(1)
                    .putDouble(y).putDouble(10.0).putDouble(100.0).array()
                emit(24, body)
            }
            // 円 (recLen = 0x28 = 40, tval = 64)
            for ((layerId, r) in spec.circles) {
                val body = le(40).putInt(64).putShort(layerId.toShort()).putShort(0).putInt(1).putShort(1).putShort(1)
                    .putDouble(50.0).putDouble(50.0).putDouble(r).array()
                emit(64, body)
            }
            // 円弧 (recLen = 72, tval = 72)
            for ((layerId, r) in spec.arcs) {
                val body = le(72).putInt(TfvCodes.TYPE_ARC).putShort(layerId.toShort()).putShort(0).putInt(1).putShort(1).putShort(1)
                    .putDouble(50.0).putDouble(50.0).putDouble(r).putDouble(50.0 + r).putDouble(50.0).putDouble(50.0).putDouble(50.0 + r).array()
                emit(TfvCodes.TYPE_ARC, body)
            }
            // ポリライン (種別 56)
            for ((layerId, p) in spec.polylines) {
                val v = p.vertices
                val body = le(24 + 16 * v.size).putInt(TfvCodes.TYPE_POLY3).putShort(layerId.toShort()).putShort(0x0E00.toShort())
                    .putInt(4).putShort(1).putShort(7)
                    .putInt(v.size).putInt(p.openFlag).apply { v.forEach { (x, y) -> putDouble(x); putDouble(y) } }.array()
                emit(TfvCodes.TYPE_POLY3, body)
            }
            // 塗り (種別 56 or FILL_FLAG)
            for ((layerId, v) in spec.fills) {
                val body = le(24 + 16 * v.size).putInt(TfvCodes.TYPE_POLY3 or TfvCodes.FILL_FLAG).putShort(layerId.toShort()).putShort(0x0E00.toShort())
                    .putInt(4).putShort(1).putShort(7)
                    .putInt(v.size).putInt(0).apply { v.forEach { (x, y) -> putDouble(x); putDouble(y) } }.array()
                emit(TfvCodes.TYPE_POLY3, body)
            }
            // 文字 (種別 112)
            for ((layerId, t) in spec.texts) {
                val strBytes = t.text.toByteArray(ms932)
                // p+0..15 header, +16 x, +24 y, +32 rot, +40 height, +48 width, +56 spacing, +74 vertical, +75 align, +76 fontBytes, 0, strBytes, 0
                val rawLen = 76 + fontBytes.size + 1 + strBytes.size + 1
                // N頂点ポリライン判定 (len > 72 && (len - 24) % 16 == 0) でも tvalType == 112 で文字になるが、80 以上にする
                val len = maxOf(88, rawLen)
                val body = le(len).apply {
                    putInt(112)
                    putShort(layerId.toShort())
                    putShort(0)
                    putInt(1)
                    putShort(1)
                    putShort(1)
                    position(16)
                    putDouble(t.x)
                    putDouble(t.y)
                    putDouble(0.0)
                    putDouble(t.height)
                    putDouble(t.width)
                    putDouble(t.spacing)
                    position(74)
                    put(if (t.vertical) 1 else 0)
                    put(t.align.toByte())
                    put(fontBytes)
                    put(0)
                    put(strBytes)
                    put(0)
                }.array()
                emit(112, body)
            }
            val sections = (0 until TfvContainer.SECTION_COUNT).map { i ->
                if (i == 4) listOf(TfvContainer.Chunk(0x2001, 5, TfvContainer.deflate(TfvContainer.joinChunks(chunks)))) else null
            }
            return TfvContainer(header, sections).write()
        }
    }

    @Test
    fun `save dedupes by sha256 and list filters by file name`() {
        val root = tmpDir()
        try {
            val store = File(root, "store")
            val f1 = File(root, "図面A.tfv").also { it.writeBytes(makeTfv()) }
            val f2 = File(root, "図面B.tfv").also { it.writeBytes(makeTfv(Spec(lines = listOf(13 to 10.0)))) }

            val t1 = LocalDateTime.of(2026, 11, 16, 9, 0, 0)
            val r1 = DrawingSnapshots.save(store, listOf(f1, f2), label = "初回", now = t1)
            assertEquals(listOf(true, true), r1.items.map { it.saved })
            assertEquals(2, DrawingSnapshots.list(store).size)

            // 内容が同じなら再保存しても複製しない
            val t2 = LocalDateTime.of(2026, 11, 16, 9, 5, 0)
            val r2 = DrawingSnapshots.save(store, listOf(f1), label = "同じ内容", now = t2)
            assertFalse(r2.items.single().saved)
            assertEquals(2, DrawingSnapshots.list(store).size)

            // 内容が変われば新しい控えが増える
            f1.writeBytes(makeTfv(Spec(lines = listOf(13 to 20.0))))
            val r3 = DrawingSnapshots.save(store, listOf(f1), label = "編集後", now = t2)
            assertTrue(r3.items.single().saved)
            assertEquals(3, DrawingSnapshots.list(store).size)
            assertEquals(2, DrawingSnapshots.list(store, "図面A.tfv").size)
            assertEquals(1, DrawingSnapshots.list(store, "図面B.tfv").size)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `pin marks newest copy and prune deletes oldest unpinned while keeping pinned and newest per file`() {
        val root = tmpDir()
        try {
            val store = File(root, "store")
            val fA = File(root, "A.bin")
            val fB = File(root, "B.bin")
            val chunk = ByteArray(100_000) // ~100 KB

            // A を 4 回、B を 1 回保存 (合計約 500 KB)
            for (v in 1..4) {
                fA.writeBytes(chunk.copyOf().also { it[0] = v.toByte() })
                DrawingSnapshots.save(store, listOf(fA), label = "A-v$v", now = LocalDateTime.of(2026, 11, 16, 10, v, 0))
                if (v == 2) {
                    // A-v2 をピン留め
                    val pinned = DrawingSnapshots.pin(store, fA, "提出版 2026-11-16")
                    assertTrue(pinned.pinned)
                    assertEquals("提出版 2026-11-16", pinned.label)
                }
            }
            fB.writeBytes(chunk.copyOf().also { it[0] = 99 })
            DrawingSnapshots.save(store, listOf(fB), label = "B-v1", now = LocalDateTime.of(2026, 11, 16, 10, 5, 0))

            assertEquals(5, DrawingSnapshots.list(store).size)

            // 上限を 0.35 MB (~367 KB) にすると、古い未ピン A-v1 と A-v3 が順に消え、A-v2(pinned)・A-v4(newest)・B-v1(newest) の 3 件(~300 KB)が残る
            val deleted1 = DrawingSnapshots.prune(store, maxMb = 0.35)
            assertEquals(listOf("A-v1", "A-v3"), deleted1.map { it.label })
            val rem1 = DrawingSnapshots.list(store)
            assertEquals(listOf("提出版 2026-11-16", "A-v4", "B-v1"), rem1.map { it.label })
            assertTrue(rem1.all { File(store, it.copyName).isFile })
            assertTrue(deleted1.none { File(store, it.copyName).exists() })

            // 上限を 0 MB にしても、pinned(A-v2) と各ファイルの最新(A-v4, B-v1) は絶対に消えない
            val deleted2 = DrawingSnapshots.prune(store, maxMb = 0.0)
            assertTrue(deleted2.isEmpty())
            assertEquals(3, DrawingSnapshots.list(store).size)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `checkLoss detects closed polylines loss entity count loss per layer and text style loss while ignoring gains moves and flag notes`() {
        val rect1 = listOf(10.0 to 10.0, 20.0 to 10.0, 20.0 to 20.0, 10.0 to 20.0)
        val rect2 = listOf(30.0 to 10.0, 40.0 to 10.0, 40.0 to 20.0, 30.0 to 20.0)
        val triFill = listOf(0.0 to 0.0, 5.0 to 0.0, 2.5 to 5.0)
        val baseSpec = Spec(
            layers = listOf(
                TfvDecoder.Layer(13, "C-BGD", 3),
                TfvDecoder.Layer(14, "D-STR", 3),
            ),
            lines = listOf(13 to 10.0, 14 to 20.0),
            circles = listOf(13 to 5.0),
            arcs = listOf(13 to 8.0),
            polylines = listOf(13 to Polyline(rect1, 0), 14 to Polyline(rect2, 0)),
            fills = listOf(13 to triFill),
            texts = listOf(
                13 to Text("路線名", 100.0, 200.0, 1750.0, 1750.0, 0.0, false, 1),
                14 to Text("白線", 300.0, 400.0, 1750.0, 1750.0, 70.0, true, 0x40),
            ),
        )
        val oldBytes = makeTfv(baseSpec)

        // 1. 同一または図形を同じレイヤ内で平行移動・追加・閉ポリライン増加・レイヤ表示非表示変更のみ → loss なし
        val movedAndHiddenSpec = baseSpec.copy(
            layers = listOf(
                TfvDecoder.Layer(13, "C-BGD", 3),
                TfvDecoder.Layer(14, "D-STR", 0), // 表示(3) -> 非表示(0) は note
            ),
            polylines = listOf(
                13 to Polyline(rect1.map { (x, y) -> (x + 500.0) to (y - 500.0) }, 0), // 移動しても閉のまま同レイヤなので loss ではない
                14 to Polyline(rect2, 0),
                13 to Polyline(rect1, 0), // 閉ポリライン追加(gain)
            ),
        )
        val okReport = DrawingSnapshots.checkLoss(oldBytes, makeTfv(movedAndHiddenSpec))
        assertFalse(okReport.hasLoss, okReport.lines().joinToString("\n"))
        assertEquals(2, okReport.oldClosedPolylines)
        assertEquals(3, okReport.newClosedPolylines)
        assertEquals(1, okReport.notes.size)
        assertTrue(okReport.notes.single().contains("D-STR"))

        // 2. 閉ポリラインが 1 本開になった (2 -> 1)
        val openPolySpec = baseSpec.copy(
            polylines = listOf(13 to Polyline(rect1, 1), 14 to Polyline(rect2, 0)),
        )
        val polyLoss = DrawingSnapshots.checkLoss(oldBytes, makeTfv(openPolySpec))
        assertTrue(polyLoss.hasLoss)
        assertTrue(polyLoss.closedPolylinesLost)
        assertEquals(2 to 1, polyLoss.oldClosedPolylines to polyLoss.newClosedPolylines)

        // 3. レイヤ別の各図形種別 (線・円・円弧・ポリライン・文字・塗り) の減少をそれぞれ検出
        val fewerEntitiesSpec = baseSpec.copy(
            lines = listOf(13 to 10.0), // D-STR の線が 1 -> 0
            circles = emptyList(), // C-BGD の円が 1 -> 0
            arcs = emptyList(), // C-BGD の円弧が 1 -> 0
            fills = emptyList(), // C-BGD の塗りが 1 -> 0
        )
        val entLoss = DrawingSnapshots.checkLoss(oldBytes, makeTfv(fewerEntitiesSpec))
        assertTrue(entLoss.hasLoss)
        assertEquals(
            setOf(
                "C-BGD" to EntityKind.CIRCLE,
                "C-BGD" to EntityKind.ARC,
                "C-BGD" to EntityKind.FILL,
                "D-STR" to EntityKind.LINE,
            ),
            entLoss.entityLosses.map { it.layer to it.kind }.toSet(),
        )

        // 4. 同じ文字列・同じ位置(1e-3 以内)で 字幅・字間・縦横の向き が変わった文字を検出
        val degradedTextSpec = baseSpec.copy(
            texts = listOf(
                13 to Text("路線名", 100.0 + 5e-4, 200.0 - 5e-4, 1750.0, 1750.0 * 1.0607, 0.0, false, 1), // width 変化
                14 to Text("白線", 300.0, 400.0, 1750.0, 1750.0, 0.0, false, 1), // spacing と vertical(縦->横) 変化
            ),
        )
        val txtLoss = DrawingSnapshots.checkLoss(oldBytes, makeTfv(degradedTextSpec))
        assertTrue(txtLoss.hasLoss)
        assertEquals(2, txtLoss.textLosses.size)
        val t1 = txtLoss.textLosses.single { it.text == "路線名" }
        assertEquals(1750.0, t1.oldWidth)
        assertTrue(t1.oldVertical == t1.newVertical)
        val t2 = txtLoss.textLosses.single { it.text == "白線" }
        assertTrue(t2.oldVertical && !t2.newVertical)
        assertEquals(70.0 to 0.0, t2.oldSpacing to t2.newSpacing)
    }

    @Test
    fun `real files catches degradation on 1 and 5 and passes repair on 1 and 5`() {
        val cDir = File("I:/マイドライブ/〇一般県道　熊本空港線（戸島西工区）舗装補修工事（２工区）/一般県道　熊本空港線（戸島西工区）舗装補修工事（２工区）/１９実施数量/作成中")
        val refDir = File("_ref")
        fun find(relInC: String): File? {
            val fRef = File(refDir, File(relInC).name)
            if (fRef.isFile) return fRef
            val fC = File(cDir, relInC)
            return if (fC.isFile) fC else null
        }

        // 1. 劣化ペア(第1号・第5号): 必ず hasLoss = true、閉ポリライン激減(第1号 119->0, 第5号 110->1)、文字様式変化多数
        val deg1Old = find("テスト用/試作_実施_第1号_平面図.tfv")
        val deg1New = find("テスト用/完成図面_第1号_平面図_字幅修正前.tfv")
        if (deg1Old != null && deg1New != null) {
            val r = DrawingSnapshots.checkLoss(deg1Old.readBytes(), deg1New.readBytes())
            assertTrue(r.hasLoss)
            assertTrue(r.closedPolylinesLost)
            assertEquals(119 to 0, r.oldClosedPolylines to r.newClosedPolylines)
            assertTrue(r.textLosses.size >= 150, "第1号の文字様式変化: ${r.textLosses.size}")
            assertTrue(r.entityLosses.isNotEmpty())
        }

        val deg5Old = find("テスト用/実施_第5号_区画線平面図_方位記号移動前.tfv")
        val deg5New = find("テスト用/完成図面_第5号_区画線平面図_字幅修正前.tfv")
        if (deg5Old != null && deg5New != null) {
            val r = DrawingSnapshots.checkLoss(deg5Old.readBytes(), deg5New.readBytes())
            assertTrue(r.hasLoss)
            assertTrue(r.closedPolylinesLost)
            assertEquals(110 to 1, r.oldClosedPolylines to r.newClosedPolylines)
            assertTrue(r.textLosses.size >= 150, "第5号の文字様式変化: ${r.textLosses.size}")
            assertTrue(r.entityLosses.isNotEmpty())
        }

        // 2. 修復ペア(第1号・第5号): 閉ポリライン 0->105 / 1->110 は gain なので hasLoss = false
        val rep1Old = find("テスト用/完成図面_第1号_平面図_閉じ情報修正前.tfv")
        val rep1New = find("テスト用/完成図面_第1号_平面図_旗揚げ修正前.tfv")
        if (rep1Old != null && rep1New != null) {
            val r = DrawingSnapshots.checkLoss(rep1Old.readBytes(), rep1New.readBytes())
            assertFalse(r.hasLoss, r.lines().joinToString("\n"))
            assertEquals(0 to 105, r.oldClosedPolylines to r.newClosedPolylines)
        }

        val rep5Old = find("テスト用/完成図面_第5号_区画線平面図_閉じ情報修正前.tfv")
        val rep5New = find("テスト用/完成図面_第5号_区画線平面図_旗揚げ修正前.tfv")
        if (rep5Old != null && rep5New != null) {
            val r = DrawingSnapshots.checkLoss(rep5Old.readBytes(), rep5New.readBytes())
            assertFalse(r.hasLoss, r.lines().joinToString("\n"))
            assertEquals(1 to 110, r.oldClosedPolylines to r.newClosedPolylines)
        }
    }

    @Test
    fun `cli subcommands save list diff pin prune and usage errors`() {
        val root = tmpDir()
        try {
            val store = File(root, "store")
            val rect = listOf(10.0 to 10.0, 20.0 to 10.0, 20.0 to 20.0, 10.0 to 20.0)
            val f = File(root, "plan.tfv").also {
                it.writeBytes(makeTfv(Spec(polylines = listOf(13 to Polyline(rect, 0)))))
            }

            val (cSave, lSave) = DrawingSnapshots.runCli(listOf("save", store.path, f.path, "--label", "initial"))
            assertEquals(0, cSave)
            assertTrue(lSave.single().startsWith("saved\t"))

            val (cPin, lPin) = DrawingSnapshots.runCli(listOf("pin", store.path, f.path, "--label", "提出版 2026-11-16"))
            assertEquals(0, cPin)
            assertTrue(lPin.single().contains("提出版 2026-11-16"))

            val (cList, lList) = DrawingSnapshots.runCli(listOf("list", store.path, "plan.tfv"))
            assertEquals(0, cList)
            assertEquals(1, lList.size)
            assertTrue(lList.single().contains("\tpinned\t提出版 2026-11-16\t"))

            // 劣化なし diff -> code 0
            val (cDiffOk, _) = DrawingSnapshots.runCli(listOf("diff", store.path, f.path))
            assertEquals(0, cDiffOk)

            // 閉ポリラインを開に変えて diff -> code 2
            f.writeBytes(makeTfv(Spec(polylines = listOf(13 to Polyline(rect, 1)))))
            val (cDiffLoss, lDiffLoss) = DrawingSnapshots.runCli(listOf("diff", store.path, f.path))
            assertEquals(2, cDiffLoss)
            assertTrue(lDiffLoss.any { it.startsWith("loss closed_polylines: 1 -> 0") })

            val (cPrune, lPrune) = DrawingSnapshots.runCli(listOf("prune", store.path, "--max-mb", "50"))
            assertEquals(0, cPrune)
            assertTrue(lPrune.last().contains("max_mb=50.0"))
            assertEquals(50.0, DrawingSnapshots.maxMb(store))

            for (bad in listOf(emptyList(), listOf("unknown"), listOf("save", store.path), listOf("pin", store.path, f.path), listOf("prune", store.path))) {
                assertFailsWith<IllegalArgumentException> { DrawingSnapshots.runCli(bad) }
            }
        } finally {
            root.deleteRecursively()
        }
    }
}
