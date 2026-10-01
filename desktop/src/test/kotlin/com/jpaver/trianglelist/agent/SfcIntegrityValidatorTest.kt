package com.jpaver.trianglelist.agent

import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SfcIntegrityValidatorTest {

    @Test
    fun `属性ヘッダーブロック直後にテキストが混入した破損SFCをCRITICALとして検出すること`() {
        val corruptedSfc = """
ISO-10303-21;
HEADER;
ENDSEC;
DATA;
/*SXF
#10 = layer_feature('A','1')
SXF*/
/*SXF3
#20 = drawing_attribute_feature(' ',' ',' ',' ',' ',' ',' ','0','1','1',' ',' ')
SXF3*/
/*SXF
#30 = text_string_feature('1','2','2',\'（設計照査）\','448.0','550.0','10.0','60.0','100.0','0.0','0.0','1','1')
SXF*/
/*SXF
#40 = drawing_sheet_feature('シート1','1','1','841','594')
SXF*/
ENDSEC;
END-ISO-10303-21;
        """.trimIndent()

        val result = SfcIntegrityValidator.validateContent(corruptedSfc)
        assertFalse(result.isValid, "属性ヘッダー直後のテキスト混入は不正と判定されること")
        assertTrue(
            result.errors.any { it.contains("CRITICAL CORRUPTION") && it.contains("drawing_attribute_feature") },
            "属性ヘッダー破壊エラーが含まれること"
        )
    }

    @Test
    fun `重複エンティティID（ハンドル重複）を検出して拒絶すること`() {
        val duplicateIdSfc = """
ISO-10303-21;
HEADER;
ENDSEC;
DATA;
/*SXF
#10 = layer_feature('A','1')
SXF*/
/*SXF
#20 = line_feature('1','1','1','1','0.0','0.0','100.0','100.0')
SXF*/
/*SXF
#20 = text_string_feature('1','2','1',\'テスト\','0.0','0.0','5.0','20.0','0.0','0.0','0.0','1','1')
SXF*/
/*SXF
#30 = drawing_sheet_feature('シート1','1','1','841','594')
SXF*/
ENDSEC;
END-ISO-10303-21;
        """.trimIndent()

        val result = SfcIntegrityValidator.validateContent(duplicateIdSfc)
        assertFalse(result.isValid, "重複IDは不正と判定されること")
        assertTrue(result.errors.any { it.contains("Duplicate entity IDs") }, "重複IDエラーが含まれること")
    }

    @Test
    fun `正常なSFC構造はバリデーションに合格すること`() {
        val validSfc = """
ISO-10303-21;
HEADER;
ENDSEC;
DATA;
/*SXF
#10 = layer_feature('A','1')
SXF*/
/*SXF
#20 = line_feature('1','1','1','1','0.0','0.0','100.0','100.0')
SXF*/
/*SXF
#30 = text_string_feature('1','2','1',\'テスト\','0.0','0.0','5.0','20.0','0.0','0.0','0.0','1','1')
SXF*/
/*SXF
#40 = drawing_sheet_feature('シート1','1','1','841','594')
SXF*/
ENDSEC;
END-ISO-10303-21;
        """.trimIndent()

        val result = SfcIntegrityValidator.validateContent(validSfc)
        assertTrue(result.isValid, "正常なSFCは合格すること: ${result.errors}")
    }

    @Test
    fun `Google Drive配備の横断図1および横断図2のSFCファイルが完全合格すること`() {
        val driveDir = File("""I:\マイドライブ\〇一般県道　熊本空港線（戸島西工区）舗装補修工事（２工区）\一般県道　熊本空港線（戸島西工区）舗装補修工事（２工区）\１０測量と設計照査\照査平面図""")
        if (!driveDir.exists()) return

        val sfc1 = File(driveDir, "02＿横断図（1）_設計照査朱書き.SFC")
        assertTrue(sfc1.exists(), "横断図1が存在すること")
        val res1 = SfcIntegrityValidator.validateFile(sfc1)
        assertTrue(res1.isValid, "横断図1のSFCバリデーションに完全合格すること: ${res1.errors}")

        val sfc2 = File(driveDir, "03＿横断図（2）_設計照査朱書き.SFC")
        assertTrue(sfc2.exists(), "横断図2が存在すること")
        val res2 = SfcIntegrityValidator.validateFile(sfc2)
        assertTrue(res2.isValid, "横断図2のSFCバリデーションに完全合格すること: ${res2.errors}")
    }
}

