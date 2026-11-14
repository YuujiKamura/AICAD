package com.jpaver.trianglelist.dxf

/*
 * 図形の拡大・縮小はここだけに書く。
 *
 * 呼ぶ側で `copy(x = x * k, height = height * k, …)` と項目を並べると、長さの項目を後から足した時に
 * 掛け忘れる(2026-11-14: 文字の charWidth / charSpacing を足した後、縮尺を掛ける所と文字高を寄せる所の
 * 2 か所で掛け忘れ、SFC の文字幅が 1/500 になった)。図形に長さの項目を足したら、この下の該当する関数と
 * DxfScaleTest の分類表の両方に足す。分類表に無い項目があるとテストが落ちる。
 *
 * - scaled(k): 原点を中心に図形全体を k 倍する(位置も大きさも)。
 * - resized(k): 位置はそのままで大きさだけ k 倍する(文字だけ。文字高を基準値に寄せる時に使う)。
 */

private fun List<Pair<Double, Double>>.scaled(k: Double) = map { it.first * k to it.second * k }

fun DxfLine.scaled(k: Double) = copy(x1 = x1 * k, y1 = y1 * k, x2 = x2 * k, y2 = y2 * k)

fun DxfCircle.scaled(k: Double) = copy(centerX = centerX * k, centerY = centerY * k, radius = radius * k)

fun DxfArc.scaled(k: Double) = copy(centerX = centerX * k, centerY = centerY * k, radius = radius * k)

fun DxfLwPolyline.scaled(k: Double) = copy(vertices = vertices.scaled(k))

fun DxfHatch.scaled(k: Double) = copy(vertices = vertices.scaled(k))

/** 点マーカは位置だけ動く。[DxfPointMarker.scale] はマーカの倍率(長さではない)なので掛けない */
fun DxfPointMarker.scaled(k: Double) = copy(x = x * k, y = y * k)

fun DxfEllipse.scaled(k: Double) = copy(centerX = centerX * k, centerY = centerY * k, radiusX = radiusX * k, radiusY = radiusY * k)

/** 文字の大きさ(文字高・字の幅・文字間隔)を k 倍する。位置は変えない */
fun DxfText.resized(k: Double) = copy(height = height * k, charWidth = charWidth?.times(k), charSpacing = charSpacing * k)

/** 文字を原点中心に k 倍する(位置と大きさ) */
fun DxfText.scaled(k: Double) = resized(k).copy(x = x * k, y = y * k)

/**
 * 図面の図形を全部 k 倍する。SFC の生の引数を持つ [DxfParseResult.preservedSfcFeatures] は形式ごとに
 * 長さの位置が違うので、呼ぶ側(DenshiPipeline.toModelSpace)が扱う。
 */
fun DxfParseResult.scaledEntities(k: Double) = copy(
    lines = lines.map { it.scaled(k) },
    circles = circles.map { it.scaled(k) },
    arcs = arcs.map { it.scaled(k) },
    lwPolylines = lwPolylines.map { it.scaled(k) },
    texts = texts.map { it.scaled(k) },
    hatches = hatches.map { it.scaled(k) },
    pointMarkers = pointMarkers.map { it.scaled(k) },
    ellipses = ellipses.map { it.scaled(k) },
)
