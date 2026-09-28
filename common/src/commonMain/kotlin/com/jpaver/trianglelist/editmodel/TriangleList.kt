package com.jpaver.trianglelist.editmodel

import com.jpaver.trianglelist.Bounds
import com.jpaver.trianglelist.viewmodel.TextScaleCalculator
import com.jpaver.trianglelist.angleUnconnectedSide
import com.jpaver.trianglelist.getChainedLengthOrZero
import com.jpaver.trianglelist.getTapLength
import com.jpaver.trianglelist.myName_
import com.jpaver.trianglelist.parentSide
import com.jpaver.trianglelist.pointCenter_
import com.jpaver.trianglelist.setDimPath
import com.jpaver.trianglelist.setDimPoint
import com.jpaver.trianglelist.setLengthStr
import com.jpaver.trianglelist.toStrings
import com.jpaver.trianglelist.viewmodel.InputParameter

fun printTriangle(t: Triangle) {
    TriLog.d("Triangle", t.toStrings())
}

fun print_trilist(tl: TriangleList, callername:String = "undefined caller") {
    TriLog.d("TriangleList", callername + "-TriangleList size ${tl.size()} hash ${tl.hashCode()}")
    for (i in 0 until tl.size()) {
        printTriangle(tl[i]) // Indexing directly to i assuming `tl[i]` is valid and starts from 0
    }
    TriLog.d("TriangleList", "") // To add the newline effect, although Logcat naturally separates logs
}

open class TriangleList : EditList<Triangle> {

    fun rotate(
        basepoint: com.example.trilib.PointXY,
        angle: Float,
        startnumber: Int,
        separationFreeMode: Boolean = false
    ) {

        var startindex = startnumber - 1

        // 0番からすべて回転させる場合
        if (!(startnumber > 1 && trilist[startindex].connectionSide >= 9) || !separationFreeMode) {
            this.angle += angle
            this.basepoint = basepoint.clone()
            startindex = 0
        }
        // 開始インデックス以降の要素に対してのみ処理を行う
        trilist.drop(startindex).forEach {
            it.control_rotate(basepoint, angle)
        }
    }

    // region parameters
    var trilist: ArrayList<Triangle>
    var trilistStored_: ArrayList<Triangle>
    var outlineList_: ArrayList<ArrayList<com.example.trilib.PointXY>>? = null
    var lastTapNumber = 0
    var lastTapSide = -1
    var lastTapCollideNum_ = 0
    var selectedNumber = 0
    var scale = 1f
    var angle = 0f
    var myBounds = Bounds(0.0, 0.0, 0.0, 0.0)
    var myCenter = com.example.trilib.PointXY(0f, 0f)
    var myLength = com.example.trilib.PointXY(0f, 0f)
    var outlineStr_ = ""
    var isDoubleTap = false

    //endregion parameters

    fun toStrings() {
        forEach { triangle -> triangle.toStrings() }
    }

    override fun clone(): TriangleList {
        val b = TriangleList()
        try {
            b.basepoint = basepoint.clone()
            b.myBounds = myBounds
            b.myCenter = myCenter.clone()
            b.myLength = myLength.clone()
            //b = new TriangleList();
            b.selectedNumber = selectedNumber
            b.lastTapNumber = lastTapNumber
            b.lastTapSide = lastTapSide
            b.scale = scale
            b.angle = angle
            b.basepoint = basepoint.clone()
            b.outlineList_ = outlineList_
            for (i in trilist.indices) {
                b.trilist.add(trilist[i].clone())
                //b.myTriListAtView.add(this.myTriListAtView.get(i).clone());
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }

        //ノードポインターのリコネクト
        if (trilist.size > 0) b.resetAllNode()
        return b
    }

    fun getSokutenList(start: Int, pitch: Int): ArrayList<Triangle> {
        val allSokTriList = allSokutenList
        val sokTriList = ArrayList<Triangle>()
        for (i in allSokTriList.indices) {
            // No.Stringから数値を抜き出してIntに変換する
            val s = allSokTriList[i].name
            val nameInt = s.replace("[^0-9]".toRegex(), "").toInt()

            // 剰余演算子%を使ってpitch(4)の倍数の場合を判定する
            if ((nameInt - start) % pitch == 0 || nameInt == start) {
                sokTriList.add(allSokTriList[i].clone())
            }
        }

        // 最後にいっこ足す
        if (sokutenListVector > 0 && sokTriList.size > 1) {
            val lasttri = sokTriList[sokTriList.size - 1]
            val pasttri = sokTriList[sokTriList.size - 2]
            val lastx = lasttri.point[0].x
            val pastx = pasttri.point[0].x
            sokTriList.add(Triangle(5f, 5f, 5f))
            sokTriList[sokTriList.size - 1].point[0].x = lastx + (lastx - pastx)
            sokTriList[sokTriList.size - 1].lengthNotSized[0] = lasttri.lengthNotSized[0]
            sokTriList[sokTriList.size - 1].length[0] = lasttri.length[0]
        }

        // 最初にいっこ足す
        if (sokutenListVector < 0 && sokTriList.size > 1) {
            val firsttri = sokTriList[0]
            val secondtri = sokTriList[1]
            val first = firsttri.point[0]
            val second = secondtri.point[0]
            sokTriList.add(0, Triangle(5f, 5f, 5f))
            sokTriList[0].point[0] = first.minus(second).plus(first)
            sokTriList[0].lengthNotSized[0] = firsttri.lengthNotSized[0]
            sokTriList[0].length[0] = firsttri.length[0]
        }
        return sokTriList
    }

    val allSokutenList: ArrayList<Triangle>
        // 全ての測点リストを返す
        get() {
            val numTriList = ArrayList<Triangle>()
            for (i in trilist.indices) {
                if (trilist[i].name.contains("No.")) {
                    numTriList.add(trilist[i].clone())
                }
            }
            return numTriList
        }

    val sokutenListVector: Int
        // 測点のリストの順逆を返す。正の時は三角形リストと同じ方向、負の時は逆方向
        get() {
            val allSokutenList = allSokutenList
            if (allSokutenList.size > 1) {
                // No.Stringから数値を抜き出してIntに変換する
                val sf = allSokutenList[0].name
                val fnInt = sf.replace("[^0-9]".toRegex(), "").toInt()
                val ss = allSokutenList[1].name
                val snInt = ss.replace("[^0-9]".toRegex(), "").toInt()
                return snInt - fnInt
            }
            return 0
        }

    // テキストスケールを計算する
    fun getPrintTextScale(drawingScale: Float, exportFileType: String): Float {
        val calculator = TextScaleCalculator()
        val printScale = getPrintScale(drawingScale) * 10
        return calculator.getTextScale(printScale, exportFileType)
    }

    fun getPrintScale(drawingScale: Float): Float {
        // 最初にスケーリングして最長辺を測定
        scale(com.example.trilib.PointXY(0f, 0f), 1 / drawingScale)
        val longestLine = measureMostLongLine()
        val longsidex = longestLine.x
        val longsidey = longestLine.y
        scale(com.example.trilib.PointXY(0f, 0f), drawingScale) // 元のスケールに戻す

        // ペーパーサイズ
        val paperWidth = 38f
        val paperHeight = 25f

        // スケールの倍数と倍率の配列
        val scales = arrayOf(0.5f, 1.0f, 1.5f, 2.0f, 2.5f, 3.0f, 4.0f, 4.5f, 5.0f, 6.0f, 7.0f, 8.0f, 9.0f, 10.0f, 15f)
        val limits = arrayOf(0.5f, 1.0f, 1.4f, 1.9f, 2.5f, 3.0f, 4.0f, 4.5f, 5.0f, 5.0f, 5.0f, 5.0f, 5.0f, 10.0f, 15f)

        // 適切なスケールを見つける
        val minLength = minOf(scales.size, limits.size)
        for (index in 0 until minLength) {
            val scale = scales[index]
            val limit = limits[index]
            if (longsidex <= paperWidth * scale && longsidey <= paperHeight * limit) {
                return scale
            }
        }

        // 最大スケールを超えた場合
        return 15f
    }


    /**
     * リスト全体の bbox。
     *
     * 2026-08-25 修正: 種を `Bounds(0,0,0,0)` にしていたため **bbox が常に原点を含んで**
     * いた。expandBoundaries は種を「既存の範囲」として min/max を取るので、原点を種に
     * するのは「原点も図形の一部」と宣言したのと同じ ── 図形が原点から遠いほど中心が
     * 原点側へ引っ張られる。三角形を (100,100) に置くと bbox が 0..105 になり中心 52.5、
     * その分 move しても今度は bbox が 0..52 になって中心 23.75 が残る (= 冪等でない)。
     *
     * この 1 バグが 3 つの failing test の共通原因だった:
     *  - TriangleRotationTest.testCenteringLogic (23.75 が残る)
     *  - WebFrameTest.frame_outer_rect_centers (図面枠の中心が図形中心と 3.0 ずれる)
     *  - web-js fix-verification.test.ts (回転時に図形中心が画面上で動く)
     *
     * 正しくは最初の図形の bbox を種にする。空リストのときだけゼロ Bounds を返す
     * (呼び出し側が「図形が無い」を 0 で扱う既存挙動を維持)。
     */
    fun calcBounds(): Bounds {
        if (trilist.isEmpty()) {
            myBounds = Bounds(0.0, 0.0, 0.0, 0.0)
            return myBounds
        }
        // 種は「何も含まない範囲」= min/max の単位元 (反転した無限大)。expandBoundaries は
        // left/bottom に min、right/top に max を取るので、この種は 1 個目の図形の bbox を
        // そのまま通す。原点 (0,0) を種にすると原点が bbox に含まれてしまう。
        myBounds = Bounds(
            left = Double.POSITIVE_INFINITY,
            top = Double.NEGATIVE_INFINITY,
            right = Double.NEGATIVE_INFINITY,
            bottom = Double.POSITIVE_INFINITY,
        )
        for (i in trilist.indices) {
            myBounds = trilist[i].expandBoundaries(myBounds)
        }
        return myBounds
    }

    val center: com.example.trilib.PointXY
        get() {
            calcBounds()
            myCenter[(myBounds.right + myBounds.left) / 2] = (myBounds.top + myBounds.bottom) / 2
            return myCenter
        }

    fun measureMostLongLine(): com.example.trilib.PointXY {
        calcBounds()
        myLength[myBounds.right - myBounds.left] = myBounds.top - myBounds.bottom
        return myLength
    }

    fun measureLongLineNotScaled(): com.example.trilib.PointXY {
        return measureMostLongLine().scale(1.0 / scale)
    }

    fun rotateByLength(align: String): Float {
        var rot = 0f
        if (align == "laydown") {
            while (true) {
                rot -= 10f
                val beforeY = measureMostLongLine().y
                rotate(basepoint, rot, 0, false)
                if (measureMostLongLine().y >= beforeY) {
                    rotate(basepoint, -rot, 0, false)
                    return rot + 10f
                }
            }
        }
        if (align == "riseup") {
            while (true) {
                rot += 10f
                val beforeY = measureMostLongLine().y
                rotate(basepoint, rot, 0, false)
                if (measureMostLongLine().y <= beforeY) {
                    rotate(basepoint, -rot, 0, false)
                    return rot - 10f
                }
            }
        }
        return rot
    }

    constructor() {
        trilist = ArrayList()
        trilistStored_ = ArrayList()
        outlineList_ = ArrayList()
        selectedNumber = trilist.size
    }

    constructor(myFirstTriangle: Triangle) {
        trilist = ArrayList()
        trilistStored_ = ArrayList()
        trilist.add(myFirstTriangle)
        myFirstTriangle.setNumber(1)
        selectedNumber = trilist.size
    }

    fun setScale(bp: com.example.trilib.PointXY, sc: Float) {
        scale = sc
        basepoint = bp.clone()
        //        this.cloneByScale(basepoint, myScale);
    }

    fun scale(basepoint: com.example.trilib.PointXY, scale: Float) {
        this.scale *= scale
        forEach { triangle ->
            triangle.scale(basepoint, scale)
        }
    }

    //結構重い処理、リストが数百とかになると自動で走らせるのはかなりつらい。どうするか
    fun arrangePointNumbers() {
        resetAllNode()
        forEach { triangle ->
            triangle.pointNumber.resetAutoFlag()
            triangle.pointnumber = triangle.pointNumber.autoAlign(triangle, OutlineList(this))
        }
    }

    fun attachToTheView(
        basepoint: com.example.trilib.PointXY = com.example.trilib.PointXY(0f, 0f),
        scale: Float = this.scale,
        ts: Float = 5f,
        isArrangeDims: Boolean = true,
        isArrangePointNumbers: Boolean = true
    ): TriangleList {
        this.scale *= scale
        forEach { triangle ->
            triangle.scale(basepoint, scale, isArrangeDims)

            //これがないと結果が変わる、へんな揺らぎが起きたりする
            triangle.setDimPath(ts)
            //これがなくてDrawPDFに寸法値が出なくて長時間意味が分からなかった
            triangle.setLengthStr()
        }

        //全体のスケールが終わってから一度だけ呼ぶ
        // 衝突を避けた配置はここでは決めない。画面用の文字サイズ (px) で決めると
        // 同じ図面が画面と DXF で違う配置になるため ── 配置の正は
        // arrangeLabelsForDrawing (図面の文字サイズ) 側に一本化した (2026-08-27)
        if(isArrangePointNumbers) arrangePointNumbers()

        return this
    }

    /**
     * 既定配置のあと、**実際に衝突しているラベルだけ**を置き直す (2026-08-27)。
     *
     * 「書き出し時の補正」でも「描画時の補正」でもなく、モデルが自分の配置を決める工程の
     * 一部として置く (user 指示「この補正処理はモデル層の中でやってほしい」「図面に
     * 書き出すフェーズとか、画面に表示するときの補正という位置づけ…それもなんかなー」)。
     * 結果は pointnumber / dimHorizontal という既存の永続フィールドに入るだけなので、
     * 画面・DXF・SFC・PDF・CSV が同じ配置を見る。
     *
     * 順番は「自由に動ける番号サークルを先に、辺に縛られた寸法値を後に」。
     * user が自分で動かした配置には触らない (各 Escape が isMovedByUser で降りる)。
     *
     * ts は「その時に実際に描かれる文字の大きさ」。判定と描画の大きさがずれると
     * 避けたはずの所が重なるので、呼び出し側が渡している値をそのまま使う。
     * 衝突が無ければ検出だけで終わる (実データ 図形25 で約 5ms、EscapeCostTest)。
     */
    /**
     * 図面 (書き出し) の文字サイズで配置を確定する。**これが配置の正**。
     *
     * 画面と図面で配置が違うのはバグ (2026-08-27 user「基本アプリと図面が食い違うのは
     * バグだと思っていい。期待値と違うわけだから」)。画面用の文字サイズ (px) で画面の
     * コピーだけを別に整えると、同じ図面が画面と DXF で違う配置になる。
     *
     * 紙を正にする理由: 成果物は図面であり、画面はそのプレビュー。文字と図形の比は
     * 画面と紙で違う (実測: 画面は紙の約 2.5 倍で文字が大きい) ため、どちらかを正に
     * 決めるしかない。
     *
     * サイズは呼び出し側から受け取らない ── モデルが自分の縮尺から決める
     * (getPrintTextScale は DxfFileWriter.textscale_ と同じ経路)。
     */
    fun arrangeLabelsForDrawing() {
        // policy 判定を **getPrintTextScale より先**に置く。getPrintScale は測定のために
        // リストを一度 scale して戻す (= calcPoints が走り、user 未固定の番号位置が
        // 既定へ戻る) 副作用があるため、引数位置で評価すると OFF でも配置が動く
        // (2026-08-27 LabelArrangePolicyTest が検出)
        if (!com.jpaver.trianglelist.label.LabelArrangePolicy.enabled) return
        arrangeLabelsForDrawing(getPrintTextScale(1f, "dxf"))
    }

    /**
     * **実際に図面へ書かれる文字サイズ**を渡して配置を確定する。
     *
     * サイズを引数にした理由 (2026-08-27): アプリは writer.textscale_ に
     * myview.textSize * 0.016f (ADR 0001) を入れており、モデルの getPrintTextScale とは
     * 別の値だった。実測で 1.37〜1.92 倍のずれがあり、「0.25 の文字が入る前提で旗揚げを
     * 決めて 0.48 の文字を書く」状態になっていた ── デスクトップビューワで見ると
     * 接触判定と旗揚げの具合が違って見える、の原因。判定は必ず「実際に書くサイズ」で行う。
     */
    fun arrangeLabelsForDrawing(ts: Float) {
        // 設定で切られていたら既定配置のまま (LabelArrangePolicy 参照)
        if (!com.jpaver.trianglelist.label.LabelArrangePolicy.enabled) return
        arrangeLabelsWithoutCollision(ts)
    }

    fun arrangeLabelsWithoutCollision(ts: Float) {
        if (ts <= 0f) return
        // 手順は LabelArrange が持つ (巻き戻し → 番号 → 寸法)。書き出し経路と同じ入口を
        // 通すことで「画面と図面で配置が違う」を構造で防ぐ
        com.jpaver.trianglelist.label.LabelArrange.run(this, ts)

        // 判定は余白込みの少し大きい文字で行う (NumberCircleEscape.DEFAULT_CLEARANCE) ため、
        // その過程で dimHeight が判定用サイズのまま残る。画面は tri.dimHeight を使って
        // 寸法位置を計算する (MyViewDimensionSource) ので、**塗る大きさと配置計算の大きさが
        // ずれたまま**描かれてしまう。実際に描く ts に戻してからキャッシュを作り直す。
        forEach { triangle ->
            triangle.setDimPath(ts)
            triangle.setDimPoint()
        }
    }

    fun setDimPathTextSize(ts: Float) {
        forEach { triangle ->
            triangle.setDimPath(ts)
        }
    }

    fun forEach(action: (Triangle) -> Unit) {
        trilist.forEachIndexed { _, triangle ->
            action(triangle)
        }
    }

    // 基底 EditList の巡回 API を自前 trilist に向け直す (2026-08-27)。
    // TriangleList は SoT 一本化 (2026-06-15) の途中段階で、基底の list ではなく
    // trilist に実体を持っている。そのため基底の forEachItem 系は**常に空**を返し、
    // 基底 API を使う共通ロジック (ModelOverlapAnalyzer や自動配置) が TriangleList に
    // 対して何もしない状態だった ── 実データ 8 図形で box 17 件 vs 0 件で判明。
    override fun forEachItem(action: (CycleShape) -> Unit) {
        trilist.forEach { action(it) }
    }

    override fun forEachItemIndexed(action: (Int, CycleShape) -> Unit) {
        trilist.forEachIndexed { i, t -> action(i + 1, t) }
    }

    fun setDimsUnconnectedSideToOuter(target: Triangle?) {
        if(target == null ) return
        if (target.nodeA == null) target.dim.vertical.a = 1 else target.dim.vertical.a = 3
        // 子が特殊接続 (二重断面 type1 / フロート type2) なら親側の接続辺寸法も親の内側へ —
        // 重なる 2 つの寸法値がどちらの三角形のものか判別できなくなるため (2026-06-11 user バグ判定)。
        // 判定は connectionSide のコード (3-10) でなく connectionType_ (ConnParam.type) も見る:
        // CSV ロード経路 (ConnParam コンストラクタ → setConnectionType) は connectionSide に
        // コードを入れず、ローダの finalize (= add() の後) で入るため、コードだけ見ると
        // ロード時に必ず外れる (対話操作では効くのにロード後は戻る、の原因)。
        // 手動フラグが立っている辺は触らない — 手動配置優先
        val nb = target.nodeB
        if (!target.dim.flag[1].isMovedByUser) {
            if (nb == null) target.dim.vertical.b = 1
            else if (nb.connectionSide > 2 || nb.connectionType_ > 0) target.dim.vertical.b = 3
        }
        val nc = target.nodeC
        if (!target.dim.flag[2].isMovedByUser) {
            if (nc == null) target.dim.vertical.c = 1
            else if (nc.connectionSide > 2 || nc.connectionType_ > 0) target.dim.vertical.c = 3
        }
    }

    /**
     * 読み込み直後の一様なリスト回転の復元。全三角形を (angle - 180) だけ回す。
     *
     * さらに、CSV 列25 (angleInLocal_) が復元されている三角形については、一様回転から
     * 外れた分 = フロート図形の部分回転 (rotate の separationFreeMode 経路が
     * this.angle を進めずに一部だけ回すケース) を後から足し戻す。ListAngle だけでは
     * 部分回転を表現できないため、これが無いと共有/保存から復帰した時に
     * その回転だけ消える (2026-08-27 実機報告)。
     *
     * 列25 が無い旧 CSV は restoredAngleInLocal_ が null のまま = 差分 0 で従来と同じ挙動。
     */
    fun recoverState(bp: com.example.trilib.PointXY = com.example.trilib.PointXY(0f, 0f)) {
        basepoint = bp.clone()
        val listLocal = angle - 180
        
        // 剛体接続 (connectionSide < 9) の場合、親と同一の角度で回転しなければならない。
        // 追加タイミングのズレによる angleInLocal_ の非同期を無視し、フロート根本の値を継承する。
        fun getEffectiveRestoredAngle(tri: Triangle): Float {
            var current = tri
            var count = 0
            while (current.parentnumber > 0 && current.connectionSide < 9 && count < trilist.size) {
                val pIdx = current.parentnumber - 1
                if (pIdx in trilist.indices) {
                    current = trilist[pIdx]
                    count++
                } else {
                    break
                }
            }
            return current.restoredAngleInLocal_ ?: listLocal
        }

        // recover_rotate は angleInLocal_ を上書きするので、差分は先に確定させておく
        val extras = trilist.map { getEffectiveRestoredAngle(it) - listLocal }
        trilist.forEach { it.recover_rotate(basepoint, listLocal) }
        trilist.forEachIndexed { i, tri ->
            if (extras[i] != 0f) tri.rotateLocalBy(basepoint, extras[i])
        }
    }

    override fun size(): Int {
        return trilist.size
    }

    override fun addCurrent(num: Int): Int {
        selectedNumber = selectedNumber + num
        return selectedNumber
    }

    override fun retrieveCurrent(): Int {
        return selectedNumber
    }

    fun changeSelectedNumber(c: Int) {
        selectedNumber = c
    }

    fun validTriangle(tri: Triangle): Boolean {
        return if (tri.length[0] <= 0.0f || tri.length[1] <= 0.0f || tri.length[2] <= 0.0f) false else !(tri.length[0] + tri.length[1] <= tri.length[2]) &&
                !(tri.length[1] + tri.length[2] <= tri.length[0]) &&
                !(tri.length[2] + tri.length[0] <= tri.length[1])
    }

    fun add(pnum: Int, pbc: Int, A: Float, B: Float, C: Float): Boolean {
        return add(Triangle(get(pnum), pbc, A, B, C), true)
    }

    fun add(pnum: Int, pbc: Int, B: Float, C: Float): Boolean {
        return add(Triangle(get(pnum), pbc, B, C), true)
    }

    fun add(nextTriangle: Triangle, numbering: Boolean= true): Boolean {
        if (!validTriangle(nextTriangle)) return false

        // 番号を受け取る
        if (numbering) nextTriangle.mynumber = trilist.size + 1
        val pbc = nextTriangle.connectionSide
        if (nextTriangle.parentnumber > 0) {
            val parent = getBy(nextTriangle.parentnumber)
            if (parent.alreadyHaveChild(pbc)) {
                // すでに親の接続辺上に子供がいたら、挿入処理
                //nextTriangle.myNumber_ = nextTriangle.parentNumber_ +1;
                insertAndSlide(nextTriangle)
            } else {
                trilist.add(nextTriangle) // add by arraylist
            }

            // 親に告知する
            //if( nextTriangle.myNumber_ > 1 ) trilist_.get( nextTriangle.parentNumber_ -1 ).setChild(nextTriangle, nextTriangle.getParentBC());
        } else {
            trilist.add(nextTriangle) // add by arraylist
        }

        setDimsUnconnectedSideToOuter(nextTriangle)
        setDimsUnconnectedSideToOuter(nextTriangle.nodeA)

        selectedNumber = nextTriangle.mynumber
        return true
    }

    fun resetAllNode() {
        for (tri in trilist) {
            resetSingleNode(tri, tri.nodeA, 0)
            resetSingleNode(tri, tri.nodeB, 1)
            resetSingleNode(tri, tri.nodeC, 2)

            println("resetAllNode: ${tri.mynumber} - Node A: ${tri.nodeA?.hashCode()}, Node B: ${tri.nodeB?.hashCode()}, Node C: ${tri.nodeC?.hashCode()}")
        }
    }

    fun resetSingleNode(triangle: Triangle, node: Triangle?, side: Int) {
        node?.let {
            val index = it.mynumber - 1
            if (index in trilist.indices) {
                triangle.setNode(trilist[index], side)
            }
        }
    }

    fun setChildsToAllParents() {
        for (i in trilist.indices) {
            try {
                val pnForMe = trilist[i].parentnumber
                val me = trilist[i]
                if (pnForMe in 1..trilist.size) {
                    // 改善版
                    val parent = trilist[pnForMe - 1]
                    // 親に対して、
                    parent.setChild(me, me.connectionSide)
                }
            } catch (e: NullPointerException) {
                println("NullPointerException!! trilistsize:" + trilist.size + " index:" + i)
            }
        }
    }

    fun insertAndSlide(nextTriangle: Triangle) {
        trilist.add(nextTriangle.mynumber - 1, nextTriangle)
        getBy(nextTriangle.parentnumber).setChild(nextTriangle, nextTriangle.connectionSide)

        //次以降の三角形の親番号を全部書き換える、ただし連続しない親で、かつ自分より若い親の場合はそのままにする。
        rewriteAllNodeFrom(nextTriangle, +1)
        resetTriangles(nextTriangle.mynumber, nextTriangle)
    }

    //次以降の三角形の親番号を全部書き換える、ただし連続しない親で、かつ自分より若い親の場合はそのままにする。
    // この関数自体は、どの三角形も書き換えない。
    fun rewriteAllNodeFrom(target: Triangle, numberChange: Int) {
        for (i in target.mynumber until trilist.size) {
            val parent = trilist[i]
            if (parent.hasConstantParent() || parent.parentnumber > target.mynumber) {
                parent.parentnumber += numberChange
            }
            parent.mynumber += numberChange
        }
    }

    override fun remove(num: Int) {
        //トップ以外は消せないことにする
        if (num != trilist.size || num < 2) return
        val index = num - 1

        val target = trilist[index] //コピーを作る。内部参照は元の対象を指す

        trilist.removeAt(index)

        // 親ノードの参照を切断
        val parentTriangle = target.nodeA ?: if (target.parentnumber in 1..trilist.size) trilist[target.parentnumber - 1] else null
        parentTriangle?.removeNode(target)
        target.node.a?.let { (it as? Triangle)?.removeNode(target) }
        target.nodeA = null
        target.node.a = null

        if (parentTriangle != null) {
            resetTriangles(parentTriangle.mynumber, parentTriangle)
        }
        selectedNumber = num - 1
        lastTapNumber = num - 1
        lastTapSide = -1
    }

    fun rotateCurrentTriLCR(): ConnParam? {
        if(lastTapNumber < 2) return null
        val target = trilist[lastTapNumber - 1]
        val nodeA = target.nodeA

        if( nodeA == null ) return null
        val lengthChained = nodeA.getChainedLengthOrZero(target)

        if( lengthChained == 0f ) return null
        if( target.lengthAforce == lengthChained ) return null

        val cParam = target.rotateLCRandGet().cParam_.clone()
        //if( lastTapNum_ < myTriList.size() ) myTriList.get(lastTapNum_).resetByParent( curTri, myTriList.get(lastTapNum_).cParam_ );

        // 次以降の三角形を書き換えている
        for (i in trilist.indices) {
            val nextTri = trilist[i]
            if (i > 0) {
                val npmi = nextTri.nodeA!!.mynumber - 1
                if (npmi == target.mynumber - 1) nextTri.nodeA = target.clone()
                nextTri.resetByParent(trilist[npmi], nextTri.cParam_)
            }
        }
        //resetMyChild( myTriList.get(lastTapNum_-1), myTriList.get(lastTapNum_-1).cParam_ );
        return cParam
    }

    fun resetNodeByID(prms: InputParameter) {
        val doneObjectList = ArrayList<Triangle>()
        trilist[prms.number - 1].resetNode(prms, trilist[prms.pn - 1], doneObjectList)
    }

    fun resetFromParam(prms: InputParameter): Boolean {
        val ci = prms.number - 1
        val tri = trilist[ci]

        // 親番号が書き換わっている時は入れ替える。ただし現在のリストの範囲外の番号は除く。
        val pn = prms.pn
        if (pn != tri.parentnumber && pn < trilist.size && pn > 0) tri.setNode(
            trilist[pn - 1],
            0
        )
        tri.reset(prms)

        // 関係する三角形を書き換える
        resetTriangles(prms.number, tri)
        return true
    }

    fun resetTriangles(number: Int, curtri: Triangle?): Boolean {
        if (curtri == null) return false
        if (!curtri.isValid) return false

        //ノードの配列として定義した方がすっきりまとまる気がする。
        //親方向に走査するなら0、自身の接続方向がCなら２、二つの引数を渡して、総当たりに全方向走査する

        //trilistStored_ = (ArrayList<Triangle>) trilist_.clone();
        curtri.mynumber = number //useless?

        // 親がいるときは、子接続を書き換える
        if (curtri.parentnumber in 1..trilist.size && number - 2 >= 0) {
            val parent = trilist[curtri.parentnumber - 1]
            parent.childSide_ = curtri.connectionSide
            curtri.nodeA = parent //再リンクしないと位置と角度が連動しない。
            val curPareNum = trilist[number - 1].parentnumber
            // 自分の親番号と、親の三角形の番号が一致したとき？
            if ( curPareNum == parent.mynumber) { //trilist_.get(curPareNum-1)
                parent.resetByChild(curtri)
            }
        }

        // 自身の書き換え
        val me = trilist[number - 1]
        //me.setNode( trilist_.get( ));


        // 浮いてる場合、さらに自己番が最後でない場合、一個前の三角形の位置と角度を自分の変化にあわせて動かしたい。
        if (curtri.parentnumber <= 0 && trilist.size != number && notHave(curtri.nodeA)) {
            curtri.resetByChild(trilist[number])
        }
        me.reset(curtri) // ここがへん！ 親は自身の基準角度に基づいて形状変更をするので、それにあわせてもう一回呼んでいる。


        // 子をすべて書き換える
        if (trilist.size > 1 && number < trilist.size && curtri.hasChild()) resetMyChild(trilist[number - 1])

        //lastTapNum_ = 0;
        //lastTapSide_ = -1;
        return true
    }

    //　ターゲットポインターがリストの中にいたらtrue
    fun notHave(target: Triangle?): Boolean {
        if( target == null ) return false

        for (i in trilist.indices) {
            if (trilist[i] === target) return true
        }
        return false
        //return trilist_.contains( target );
    }

    fun resetMyChild(newParent: Triangle?) {
        //myTriList.get(2).reset(newParent, 1);
        var parent = newParent ?: return

        // 新しい親の次から
        for (i in parent.mynumber until trilist.size) {
            val target = trilist[i]

            // 連番と派生接続で分岐。
            if (target.parentnumber == parent.mynumber) {
                // ひとつ前の三角形の子接続を書き換える？
                if (i + 1 < trilist.size) parent.childSide_ = trilist[i + 1].connectionSide
                if (target.resetByParent(parent, target.connectionSide)) return
                // 自身が次の親になる
                parent = target
            } else { //連番でないとき
                //親を番号で参照する
                if (target.parentnumber !in 1..trilist.size) return
                val recent_parent = trilist[target.parentnumber - 1]

                if (target.resetByParent(recent_parent, target.connectionSide)) return
                trilist[target.parentnumber - 1].childSide_ = target.connectionSide
            }
            //else myTriList.get(i).reload();
        }
    }

    fun replace(number: Int, pnum: Int): Boolean {
        val me = trilist[number - 1]
        val pr = trilist[pnum - 1]
        me.setOn(pr, me.connectionSide, me.length[0], me.length[1], me.length[2])
        return true
    }


    // オブジェ��トポインタを返す。
    fun getBy(number: Int): Triangle {
        return if (number < 1 || number > trilist.size) Triangle() //under 0 is empty. cant hook null. can hook lenA is not 0.
        else trilist[number - 1]
    }

    /**
     * 最後にタップされた三角形。無ければ null。
     *
     * 呼び出し元は描画側の「画面の中心をどこに据えるか」だけ (MyView.kt:472,495)。
     * 「リストが空」「lastTapNumber が削除等で陳腐化して範囲外」はどちらも異常ではなく
     * 「中心に据える三角形が無い」という正当な状態なので、例外ではなく null で表す。
     * ここを例外にしていたために View 初期化順のズレがそのまま落ち、その回避として
     * onResume に復元処理をコピーする変更 (7f204c15, 2025-04-22) が入り、
     * 「resume のたびに生きたモデルを CSV で上書きする」二次被害を生んでいた。
     */
    fun lastTriangleOrNull(): Triangle? {
        if (trilist.isEmpty()) return null
        if (lastTapNumber <= 0) return trilist.last()
        if (lastTapNumber > trilist.size) return null
        return trilist[lastTapNumber - 1]
    }

    // by number start 1, not index start 0.
    override operator fun get(num: Int): Triangle {
        return getBy(num)
    }

    fun spritByColors(): ArrayList<TriangleList> {
        val listByColors = ArrayList<TriangleList>()
        listByColors.add(TriangleList()) //0 val lightColors_ = arrayOf(LightPink_, LightOrange_, LightYellow_, LightGreen_, LightBlue_)
        listByColors.add(TriangleList())
        listByColors.add(TriangleList())
        listByColors.add(TriangleList())
        listByColors.add(TriangleList()) //4
        for (colorindex in 4 downTo -1 + 1) {
            val listByColor = listByColors[colorindex]
            for (i in trilist.indices) {
                val t = trilist[i].clone()
                if (t.mycolor == colorindex) listByColor.add(
                    t,
                    false
                ) // 番号変更なしで追加する deep or shallow
                t.getIsColored
            }
            if (listByColor.trilist.size > 0) listByColor.outlineList()
        }
        return listByColors
    }

    fun outlineList() {
        if (trilist.size < 1) return
        val olplists = outlineList_
        val sb = StringBuilder()
        for (i in trilist.indices) {
            sb.setLength(0)
            val t = trilist[i]
            if (i == 0 || t.getIsFloating || t.isColored) {
                olplists!!.add(ArrayList())
                trace(olplists[olplists.size - 1], t, true)
                olplists[olplists.size - 1].add(trilist[i].pointAB) //今のindexでtriを取り直し
                outlineStr_ = sb.append(outlineStr_).append(trilist[i].mynumber).append("ab, ")
                    .toString() //outlineStr_ + ( trilist_.get( i ).myNumber_ + "ab, " );
            }
        }
    }

    fun trace(olp: ArrayList<com.example.trilib.PointXY>, tri: Triangle?, first: Boolean?): ArrayList<com.example.trilib.PointXY> {
        if (tri == null) return olp
        if ((tri.getIsFloating || tri.getIsColored) && !first!!) return olp
        addOlp(tri.pointAB, "ab,", olp, tri)
        trace(olp, tri.nodeB, false)
        addOlp(tri.pointBC, "bc,", olp, tri)
        trace(olp, tri.nodeC, false)
        addOlp(tri.point[0], "ca,", olp, tri)
        //trace( olp, tri.nodeTriangleA_, -1 ); //ネスト抜けながら勝手にトレースしていく筈
        return olp
    }

    fun addOlp(pt: com.example.trilib.PointXY, str: String, olp: ArrayList<com.example.trilib.PointXY>, node: Triangle) {
        if (notHave(pt, olp)) {
            olp.add(pt)
            outlineStr_ += node.mynumber.toString() + str
        }
    }

    // 同じポイントは二ついらない
    private fun notHave(it: com.example.trilib.PointXY, inthis: ArrayList<com.example.trilib.PointXY>): Boolean {
        //if( inthis.size() < 1 ) return false;
        for (i in inthis.indices) if (it.nearBy(inthis[i], 0.01)) return false
        return true
    }

    fun traceOrNot(node: Triangle?, origin: Int, olp: ArrayList<com.example.trilib.PointXY>) {
        if (node != null && !node.getIsFloating && !node.getIsColored) traceOrJumpForward(
            node.mynumber - 1,
            origin,
            olp,
            node
        )
    }

    fun branchOrNot(t: Triangle, origin: Int, olp: ArrayList<com.example.trilib.PointXY>) {
        if (t.nodeB != null && t.nodeC != null) if (notHave(
                t.nodeC!!.point[0],
                olp
            ) && !t.nodeC!!.isFloating && !t.nodeC!!.isColored
        ) traceOrJumpForward(t.nodeC!!.mynumber - 1, origin, olp, t.nodeC!!)
    }

    fun isCollide(tapP: com.example.trilib.PointXY): Int {
        for (i in trilist.indices) {
            if (trilist[i].isCollide(tapP)) return i + 1.also { lastTapCollideNum_ = it }
        }
        return 0
    }

    fun dedmapping(dedlist: DeductionList, axisY: Int) {
        // トライアングルリストのdedcountをリセット
        trilist.forEach { it.dedcount = 0f }

        // Deductionオブジェクトごとに処理
        dedlist.dedlist_.forEachIndexed { _, deduction ->
            processDeduction(deduction, axisY)
        }
    }

    private fun processDeduction(deduction: Deduction, axisY: Int) {
        trilist.forEach { tri ->
            // スケールされた点での衝突判定
            val isCol = tri.isCollide(deduction.point.scale(
                com.example.trilib.PointXY(
                    1f,
                    axisY.toFloat()
                )
            ))
            if (isCol) {
                tri.dedcount++
                deduction.overlap_to = tri.mynumber
                deduction.shapeAngle = tri.angleUnconnectedSide().toDouble()
            }
        }
    }

    fun getTapIndexArray(tapP: com.example.trilib.PointXY): IntArray {
        val tapIndexArray = IntArray(trilist.size)
        for (i in trilist.indices) {
            tapIndexArray[i] = trilist[i].getTapLength(tapP, 0.6f)
        }
        return tapIndexArray
    }

    fun getTapHitCount(tapP: com.example.trilib.PointXY): Int {
        var hitC = 0
        for (i in trilist.indices) {
            if (trilist[i].getTapLength(tapP, 0.6f) != -1) hitC++
        }
        return hitC
    }

    fun getTapNumber(tapP: com.example.trilib.PointXY, rangeRadius: Float): Int {
        val ltn = lastTapNumber + lastTapSide
        isCollide(tapP)
        for (i in trilist.indices) {
            lastTapSide = trilist[i].getTapLength(tapP, rangeRadius)
            if (lastTapSide != -1) {
                lastTapNumber = i + 1
                isDoubleTap = ltn == lastTapSide + lastTapNumber
                return lastTapNumber
            }
        }
        if (getTapHitCount(tapP) == 0) {
            lastTapNumber = 0
            isDoubleTap = false
        }

        return lastTapNumber
    }

    fun move(to: com.example.trilib.PointXY): ArrayList<Triangle> {
        for (i in trilist.indices) {
            trilist[i].move(to)
        }
        basepoint.add(to)
        return trilist
    }

    override fun getParams(num: Int): InputParameter {
        if (num > trilist.size) return InputParameter(
            "",
            "",
            0,
            0f,
            0f,
            0f,
            0,
            0,
            com.example.trilib.PointXY(0f, 0f),
            com.example.trilib.PointXY(0f, 0f)
        )
        val t = trilist[num - 1]
        return InputParameter(
            t.myName_(),
            "",
            t.mynumber,
            t.lengthA,
            t.lengthB,
            t.lengthC,
            t.parentnumber,
            t.connectionSide,
            t.pointCenter_(),
            t.pointnumber
        )
    }

    override fun getArea(): Float {
        var area = 0f
        for (i in trilist.indices) {
            area += trilist[i].getArea()
        }
        return (kotlin.math.floor(area * 100.0 + 0.5) * 0.01).toFloat()
    }

    fun addOutlinePoint(pt: com.example.trilib.PointXY, str: String, olp: ArrayList<com.example.trilib.PointXY>, node: Triangle?) {
        if (node != null && notHave(pt, olp)) {
            olp.add(pt)
            outlineStr_ += node.mynumber.toString() + str
        }
    }

    fun traceOrJumpForward(
        startindex: Int,
        origin: Int,
        olp: ArrayList<com.example.trilib.PointXY>,
        node: Triangle
    ): ArrayList<com.example.trilib.PointXY>? {
        if (startindex < 0 || startindex >= trilist.size) return null

        // AB点を取る。すでにあったらキャンセル
        addOutlinePoint(node.pointAB, "ab,", olp, node)

        // 再起呼び出しで派生方向に右手伝いにのびていく
        traceOrNot(node.nodeB, origin, olp)

        // BC点を取る。すでにあったらキャンセル
        addOutlinePoint(node.pointBC, "bc,", olp, node)

        // 再起呼び出しで派生方向に右手伝いにのびていく
        traceOrNot(node.nodeC, origin, olp)

        // 折り返し
        traceOrJumpBackward(origin, olp, node)
        return olp
    }

    fun traceOrJumpBackward(origin: Int, olp: ArrayList<com.example.trilib.PointXY>, node: Triangle) {

        // 派生（ふたつとも接続）していたらそっちに伸びる、フロート接続だったり、すでに持っている点を見つけたらスルー
        branchOrNot(node, origin, olp)

        //BC点を取る。すでにあったらキャンセル
        addOutlinePoint(node.pointBC, "bc,", olp, node)

        //CA点を取る。すでにあったらキャンセル
        addOutlinePoint(node.point[0], "ca,", olp, node)

        //AB点を取る。すでにあったらキャンセル
        addOutlinePoint(node.pointAB, "ab,", olp, node)

        //AB点を取る。ダブりを許容
        //if( t.nodeTriangleA_ == null || t.isColored_ || t.isFloating_ ){
        //  olp.add( t.pointAB_ );
        //outlineStr_ += t.myNumber_ + "ab, ";
        //}

        // 0まで戻る。同じ色でない時はリターン
        if (node.mynumber <= node.parentnumber) return
        if (node.nodeA != null && !node.getIsColored && !node.getIsFloating) traceOrJumpBackward(
            origin,
            olp,
            node.nodeA!!
        )
    }

    fun resetNumReverse(): TriangleList {
        val rev = clone()
        var iBackward = trilist.size
        //マイナンバーの書き換え
        for (i in trilist.indices) {
            rev.trilist[i].mynumber = iBackward
            iBackward--
        }
        return rev
    }

    override fun reverse(): TriangleList {
        for (i in trilist.indices) {
            //終端でなければ
            trilist.size // 連番でない時は
            //return this;//akirameru
        }

        // 番号だけを全部逆順に書き換え
        val numrev = resetNumReverse()
        for (i in trilist.indices) {
            val me = numrev.trilist[i]

            //接続情報の書き換え
            //終端でなければ
            if (i + 1 < trilist.size) {
                val next = numrev.trilist[i + 1]

                // 連番の時は
                if (i + 1 == next.parentnumber) {
                    // 自身の番号-1を親とする
                    me.parentnumber = me.mynumber - 1
                    me.rotateLengthBy(next.parentSide)
                    me.setNode(next, 0)

                    //たとえば次がB辺接続だった場合、自分のB辺がA辺となるように全体の辺長配置を時計回りに回す。
                    //それから、次の接続辺指定を自身に移植する。
                    //このとき、二重断面指定はたぶん逆になる。
                    //次がB辺接続だったとしても、そのまた次もB辺接続だったら、次のやつの辺長が配置換えされるので、接続がおかしくなる
                    //次のやつのB辺はC辺にあった。
                    //同じ接続方向が続いている時は、PBCをCtoB、BtoCに反転させる。
                    if (i + 2 < trilist.size) {
                        val nextnext = numrev.trilist[i + 2]
                        if (next.parentSide == nextnext.parentSide) me.setReverseDefSide(
                            next.connectionSide,
                            true
                        ) else if (i + 2 != nextnext.parentnumber && next.connectionSide != 1) me.setReverseDefSide(
                            -next.connectionSide + 3,
                            false
                        ) else me.setReverseDefSide(next.connectionSide, false)
                    } else me.setReverseDefSide(next.connectionSide, false)
                    next.setNode(me, me.parentSide)
                } else {
                    //連番でないときは
                    me.parentnumber = -1 //next.parentNumber_;
                    me.connectionSide = -1
                    me.rotateLengthBy(2)
                    me.setNode(me.nodeA, me.parentSide)

                    //next.parentNumber_ = trilist_.get( next.parentNumber_ - 1 ).myNumber_;
                    //next.parentBC_ =  trilist_.get( next.parentNumber_ - 1 ).parentBC_;
                }
            } else if (i + 1 == trilist.size) {
                // 終端の時、つまり一番最初のやつ。
                me.parentnumber = 0
                // 終端は、自身の接続辺をもとにいっこまえの接続が決まっているので、それに合わせて辺長を回す。
                // 最初の三角形になるので、接続情報は要らない。
                me.rotateLengthBy(-me.parentSide + 3)
            }
        }

        // 逆順にソートし、新に足していく。リビルドした方が考え方が楽。
        val rev = clone()
        rev.trilist.clear()
        for (i in trilist.size - 1 downTo -1 + 1) {
            val it = numrev.trilist[i]

            // 自身の番号よりも親番号が大きい場合を許容する
            // 子の三角形を指定して生成する。
            //rev.add( new Triangle( trilist_.get( it.parentNumber_), it.parentBC_, it.lengthAforce_, it.lengthBforce_, it.lengthCforce_ ) );
            if (it.parentnumber < 1) rev.add(
                it.clone(),
                true
            ) //new Triangle( it.lengthAforce_, it.lengthBforce_, it.lengthCforce_, it.point[0], it.angleInGlobal_)
            else rev.add(
                Triangle(
                    rev[it.parentnumber],
                    it.connectionSide,
                    it.lengthAforce,
                    it.lengthBforce,
                    it.lengthCforce
                ), true
            )
        }

        // 名前の書き換え、反転後のひとつ先の三角形に移設し、1番の名前は消去
        for (i in trilist.indices) {
            val it = numrev.trilist[trilist.size - i - 1]
            if (i + 2 <= trilist.size) rev[i + 2].name = it.name
        }
        rev[1].name = ""
        return rev
    }

    fun numbered(start: Int): TriangleList {
        val rev = TriangleList()
        for (i in trilist.indices) {
            val ti = trilist[i].clone()
            ti.mynumber = start + i
            rev.trilist.add(ti)
        }
        return rev
    }
} // end of class
