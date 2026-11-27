package com.jpaver.trianglelist.datamanager

/**
 * DXF の図面プロパティ(OBJECTS の DWGPROPS COOKIE、グループコード 8 = 最終保存者)に書く名前。
 * desktop では システムプロパティ `aicad.company` → 環境変数 `AICAD_COMPANY` の順に読み、無ければ空文字。
 * 改行は DXF のグループ値を壊すので、1 行目だけを使う。
 */
expect fun dxfLastSavedBy(): String

internal fun sanitizeDxfValue(v: String?): String = v?.lineSequence()?.firstOrNull()?.trim().orEmpty()
