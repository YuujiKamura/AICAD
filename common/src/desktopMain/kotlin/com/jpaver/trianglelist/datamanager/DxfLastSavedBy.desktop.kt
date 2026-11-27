package com.jpaver.trianglelist.datamanager

actual fun dxfLastSavedBy(): String =
    sanitizeDxfValue(System.getProperty("aicad.company") ?: System.getenv("AICAD_COMPANY"))
