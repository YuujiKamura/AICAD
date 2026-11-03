package com.jpaver.trianglelist.agent

import java.io.File
import java.nio.charset.Charset

/**
 * SXF (SFC) ファイルの構文・構造・破損を厳格に検査するバリデータ。
 * CADWELLなどのSXF CADでハングやクラッシュを引き起こす破損パターンを網羅的に検出・防止する。
 */
object SfcIntegrityValidator {

    data class ValidationResult(
        val isValid: Boolean,
        val errors: List<String>,
        val warnings: List<String> = emptyList()
    )

    /** 先頭引数がレイヤ番号ではない定義系・複合系の feature（提出済み実図面で誤検出を確認） */
    private val NON_LAYER_FIRST_ARG = setOf(
        "composite_curve_org_feature", "user_defined_colour_feature", "pre_defined_colour_feature",
        "user_defined_font_feature", "pre_defined_font_feature", "width_feature", "text_font_feature",
        "layer_feature", "drawing_sheet_feature", "drawing_attribute_feature",
    )

    fun validateFile(file: File): ValidationResult {
        if (!file.exists()) {
            return ValidationResult(false, listOf("File not found: ${file.absolutePath}"))
        }
        val content = try {
            file.readText(Charset.forName("MS932"))
        } catch (e: Exception) {
            return ValidationResult(false, listOf("Encoding error (not valid MS932/Shift-JIS): ${e.message}"))
        }
        return validateContent(content)
    }

    fun validateContent(content: String): ValidationResult {
        val errors = mutableListOf<String>()
        val warnings = mutableListOf<String>()

        // 1. 必須セクションマーカーの検査
        val requiredSections = listOf("ISO-10303-21;", "HEADER;", "ENDSEC;", "DATA;", "ENDSEC;", "END-ISO-10303-21;")
        for (sec in requiredSections) {
            if (!content.contains(sec)) {
                errors.add("Missing required section marker: '$sec'")
            }
        }

        // 2. SXFコメントブロックの整合性 (/*SXF and SXF*/)
        val sxfOpens = Regex("""/\*SXF[3]?""").findAll(content).count()
        val sxfCloses = Regex("""SXF[3]?\*/""").findAll(content).count()
        if (sxfOpens != sxfCloses) {
            errors.add("SXF comment block count mismatch: open=$sxfOpens, close=$sxfCloses")
        }

        // 3. エンティティ定義の抽出と重複検査
        val lines = content.lines()
        val idMatches = mutableListOf<Triple<Int, Int, String>>() // (id, lineNumber, lineText)
        for ((idx, line) in lines.withIndex()) {
            val m = Regex("""^\s*#(\d+)\s*=""").find(line)
            if (m != null) {
                val eid = m.groupValues[1].toIntOrNull()
                if (eid != null) {
                    idMatches.add(Triple(eid, idx + 1, line))
                }
            }
        }

        if (idMatches.isEmpty()) {
            errors.add("No entity definitions (#ID =) found in SFC content")
        } else {
            val seen = HashSet<Int>()
            val duplicates = mutableSetOf<Int>()
            for ((eid, _, _) in idMatches) {
                if (!seen.add(eid)) {
                    duplicates.add(eid)
                }
            }
            if (duplicates.isNotEmpty()) {
                errors.add("Duplicate entity IDs found: $duplicates")
            }
        }

        // 4. レイヤ定義とレイヤ参照の整合性検査
        val layerDefs = Regex("""#\d+\s*=\s*layer_feature\((.*?)\)""").findAll(content).toList()
        val numLayers = layerDefs.size
        if (numLayers == 0) {
            errors.add("No layer_feature definitions found in drawing")
        }

        for ((eid, lineNo, line) in idMatches) {
            val mFeat = Regex("""^\s*#\d+\s*=\s*([a-zA-Z0-9_]+)\('([^']+)'""").find(line)
            if (mFeat != null) {
                val fname = mFeat.groupValues[1]
                val layerStr = mFeat.groupValues[2]
                val layerNum = layerStr.toIntOrNull()
                if (layerNum != null && fname !in NON_LAYER_FIRST_ARG) {
                    if (fname == "sfig_locate_feature") {
                        if (layerNum < 0 || layerNum > numLayers) {
                            errors.add("Line $lineNo (#$eid $fname): Invalid layer '$layerStr' (allowed 0..$numLayers)")
                        }
                    } else {
                        if (layerNum < 1 || layerNum > numLayers) {
                            errors.add("Line $lineNo (#$eid $fname): Invalid layer '$layerStr' (defined layers: 1..$numLayers)")
                        }
                    }
                }
            }
        }

        // 5. 図面属性ヘッダー破壊の防止検査 (CADWELLハングの最重要防御)
        // drawing_attribute_feature の直後に text_string_feature が挿入されていないこと
        for (i in idMatches.indices) {
            val (_, _, line) = idMatches[i]
            if (line.contains("drawing_attribute_feature")) {
                if (i + 1 < idMatches.size) {
                    val (nextEid, nextLineNo, nextLine) = idMatches[i + 1]
                    if (nextLine.contains("text_string_feature")) {
                        errors.add(
                            "CRITICAL CORRUPTION at line $nextLineNo (#$nextEid): text_string_feature immediately follows drawing_attribute_feature! " +
                            "(Attribute header block destroyed by misplaced text)"
                        )
                    }
                }
            }
        }

        // 6. 文字列エスケープの完全性検査 (\'...\')
        for ((eid, lineNo, line) in idMatches) {
            if (line.contains("text_string_feature")) {
                if (!Regex("""\\\'[^\\]*\\\'""").containsMatchIn(line)) {
                    errors.add("Line $lineNo (#$eid): text_string_feature has invalid string escaping: ${line.take(60)}")
                }
            }
        }

        // 7. 用紙シート定義の存在検査
        if (!content.contains("drawing_sheet_feature")) {
            errors.add("No drawing_sheet_feature found in drawing")
        }

        return ValidationResult(errors.isEmpty(), errors, warnings)
    }
}
