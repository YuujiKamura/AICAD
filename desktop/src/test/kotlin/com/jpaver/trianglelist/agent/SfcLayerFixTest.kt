package com.jpaver.trianglelist.agent

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertTrue

class SfcLayerFixTest {
    private val names = listOf("D-STR", "S-BGD", "M-BMK-TXT", "C-TTL", "V-nasSTD", "通常", "日本語レイヤ")
    private fun layer(name: String, visible: Int, n: Int) = "#$n = layer_feature(\\'$name\\','$visible')"
    private fun geometry(index: Int) = "#900 = line_feature('$index','2','1','1','1','2','3','4')"
    private fun sample(names: List<String>, visibility: List<Int>, nl: String): String =
        (listOf("HEADER keep this", "#80 = drawing_sheet_feature('A1','1','1','841','594')") + names.mapIndexed { i,n -> layer(n,visibility[i],100+i) } + listOf(geometry(names.size), "END untouched")).joinToString(nl, postfix = nl)

    @Test fun generatedNameVisibilityMergeAndRestoreAxes() {
        var cases=0
        for (name in names) for (visible in 0..1) for (merge in listOf(false,true)) for (mode in 0..2) for (nl in listOf("\n","\r\n")) {
            val ns= mutableListOf(name); val vs= mutableListOf(visible)
            if(merge) { ns += if(name.startsWith("D-")) name.replaceFirst("D-","S-") else "D-"+name.removePrefix("C-").removePrefix("S-").removePrefix("M-"); vs += 1-visible }
            val input=sample(ns,vs,nl)
            val original=sample(ns,listOf(0)+vs.drop(1),nl)
            val useRestore=mode!=0; val toC=mode!=1
            val fixed=SfcLayerFix.apply(input,toC,if(useRestore) original else null)
            val actuallyMerges=merge && toC && name.matches(Regex("^[DSMC]-.+"))
            val expectedCount=if(actuallyMerges) ns.size-1 else ns.size
            val fixedLayers=Regex("(?m)^#\\d+ = layer_feature").findAll(fixed).count()
            assertEquals(expectedCount,fixedLayers,"$name visible=$visible merge=$merge mode=$mode")
            assertEquals(1,Regex("(?m)^#900 = line_feature").findAll(fixed).count())
            assertEquals(1,Regex("(?m)^#80 = drawing_sheet_feature").findAll(fixed).count())
            assertTrue(fixed.contains("HEADER keep this$nl")); assertTrue(fixed.endsWith("END untouched$nl"))
            if(nl=="\r\n") assertEquals(0,Regex("(?<!\\r)\\n").findAll(fixed).count()) else assertEquals(0,Regex("\\r").findAll(fixed).count())
            if(actuallyMerges) assertTrue(fixed.contains("line_feature('1'"))
            if(toC) {
                val remaining=Regex("""layer_feature\(\\?'([^'\\]*)""").findAll(fixed).map { it.groupValues[1] }.toList()
                assertTrue(remaining.all { !it.matches(Regex("^[DSM]-.+")) })
            }
            cases++
        }
        assertEquals(names.size*2*2*3*2,cases)
    }

    @Test fun restoreThenToCKeepsHiddenInOutputText() {
        // A納図の保存後(表示)+ 原本(非表示)+ --to-c(統合あり)。出力の本文でも非表示のまま
        for (nl in listOf("\n","\r\n")) {
            val after=sample(listOf("D-BMK-SRVR","D-BGD","S-BGD"),listOf(1,1,1),nl)
            val before=sample(listOf("D-BMK-SRVR","D-BGD","S-BGD"),listOf(0,1,1),nl)
            val out=SfcLayerFix.apply(after,true,before).text
            assertTrue(out.contains("layer_feature(\\'C-BMK-SRVR\\','0')"), out)
            assertTrue(out.contains("layer_feature(\\'C-BGD\\','1')"))
        }
    }

    @Test fun restoresOnlyHiddenAndRejectsLayerCountMismatch() {
        val after=sample(listOf("D-STR","S-BGD"),listOf(1,1),"\r\n")
        val before=sample(listOf("D-STR","S-BGD"),listOf(0,1),"\r\n")
        val restored=SfcLayerFix.apply(after,restoreHiddenFrom=before)
        assertTrue(restored.contains("layer_feature(\\'D-STR\\','0')")); assertTrue(restored.contains("layer_feature(\\'S-BGD\\','1')"))
        assertFails { SfcLayerFix.apply(after,restoreHiddenFrom=sample(listOf("D-STR"),listOf(0),"\r\n")) }
    }

    @Test fun mergedVisibilityIsHiddenOnlyWhenEverySourceIsHidden() {
        val allHidden=sample(listOf("D-X","S-X"),listOf(0,0),"\n")
        val oneVisible=sample(listOf("D-X","S-X"),listOf(0,1),"\n")
        assertTrue(SfcLayerFix.apply(allHidden,toC=true).contains("layer_feature(\\'C-X\\','0')"))
        assertTrue(SfcLayerFix.apply(oneVisible,toC=true).contains("layer_feature(\\'C-X\\','1')"))
    }

    @Test fun everyDocumentedLayerReferenceRetainsItsLayerAfterMerge() {
        val nl="\r\n"
        val types=listOf("line_feature","point_marker_feature","fill_area_style_hatching_feature","externally_defined_hatch_feature","sfig_locate_feature")
        val source=(listOf(layer("D-X",1,1),layer("S-X",1,2)) + types.mapIndexed { i,t -> "#${100+i} = ${t}('2','1')" } + listOf("#200 = sfig_locate_feature('0',\\'base\\','0','0','0','1','1')","#201 = composite_curve_org_feature('2','1','1','0')")).joinToString(nl,postfix=nl)
        val fixed=SfcLayerFix.apply(source,toC=true)
        assertTrue(fixed.contains("C-X"))
        types.forEach { assertTrue(fixed.contains(it + "(" + 39.toChar() + "1" + 39.toChar()), it) }
        assertTrue(fixed.contains("sfig_locate_feature('0'"))
        assertTrue(fixed.contains("composite_curve_org_feature('2'"))
    }

    @Test fun unknownNumericFirstArgumentFailsOnlyWhenMergeMakesItAmbiguous() {
        val source=(listOf(layer("D-X",1,1),layer("S-X",1,2),"#900 = mystery_feature('2','x')")).joinToString("\n",postfix="\n")
        assertFails { SfcLayerFix.apply(source,toC=true) }
        val single=listOf(layer("D-X",1,1),"#900 = mystery_feature('1','x')").joinToString("\n",postfix="\n")
        assertTrue(SfcLayerFix.apply(single,toC=true).contains("mystery_feature('1'"))
    }

    @Test fun recordCoversAllOptionCombinationsAndIsDeterministic() {
        val gson=com.google.gson.GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create()
        for(merge in listOf(false,true)) for(restore in listOf(false,true)) for(toC in listOf(false,true)) {
            val layerNames=if(merge) listOf("D-X","S-X") else listOf("D-X","V-Y")
            val input=sample(layerNames,listOf(1,1),"\r\n")
            val original=sample(layerNames,listOf(0,1),"\r\n")
            val args=if(restore) original else null
            val first=SfcLayerFix.apply(input,toC,args,"before.SFC","after.SFC",if(restore) "source.SFC" else null)
            val second=SfcLayerFix.apply(input,toC,args,"before.SFC","after.SFC",if(restore) "source.SFC" else null)
            val record=first.record
            val didMerge=merge && toC
            assertEquals(gson.toJson(record),gson.toJson(second.record))
            assertEquals(if(didMerge) 1 else 0,record.merges.size)
            assertEquals(if(didMerge) listOf("S-X") else emptyList(),record.merges.firstOrNull()?.mergedOldNames ?: emptyList())
            assertEquals(if(restore) listOf("D-X") else emptyList(),record.restoredHidden)
            assertEquals(2,record.layers.size)
            assertEquals("D-X",record.layers[0].oldName)
            assertEquals(if(toC) "C-X" else "D-X",record.layers[0].newName)
            assertEquals(if(didMerge) 1 else null,record.layers[1].mergedIntoNumber)
            assertEquals(1,record.featureCounts.getValue("line_feature").before)
            assertEquals(record.featureCounts.getValue("line_feature").before,record.featureCounts.getValue("line_feature").after)
            assertEquals("before.SFC",record.input?.name); assertEquals("after.SFC",record.output?.name)
            assertEquals(if(restore) "source.SFC" else null,record.original?.name)
            assertEquals(64,record.input!!.sha256.length); assertEquals(64,record.output!!.sha256.length)
        }
    }
}
