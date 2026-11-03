# AGENTS.md - AICAD Control Plane & Visual Grounding Guide for AI Agents

本リポジトリ（`AICAD`）は、AIエージェントが**「人間が見ているCAD画面を遠隔操作し、視覚的に合意形成（指差し対話）を行う」**ために設計されたAI-Native CADプラットフォームです。

---

## 1. エージェントが厳守すべき起動プロトコル

### ❌ やってはならないこと（プロセス即死トラップ）
エージェントのシェル環境（`pwsh`）はジョブオブジェクトおよび隔離仮想デスクトップ配下にあります。
`Start-Process` や `java` を直接バックグラウンド起動すると、コマンド完了時にプロセスが強制終了（道連れ即死）され、ユーザー画面には何も表示されません。

### ⭕ やるべきこと（`launch-gui` 経由のWMI持続起動）
必ずルートに配備された **`.\launch-aicad.cmd`** を実行してください。
内部で `launch-gui`（`Win32_Process.Create`）を呼び出し、ユーザーの対話型セッション（`WinSta0\Default`）に持続起動・ウィンドウ最前面化まで一発で完了します。

```powershell
# AICAD の持続起動
.\launch-aicad.cmd
```

---

## 2. Control Plane (CP 9876) コマンドリファレンス

AICAD は起動後、ローカル TCP ポート `127.0.0.1:9876` で外部コマンドを常時待受しています。
AIは **`.\cad-cp.cmd "<コマンド>"`**（または `pwsh -File .\cad-cp.ps1 "<コマンド>"`）で操作します。

| コマンド | 引数 | 説明 | 応答例 |
|---|---|---|---|
| **`open`** | `<abs-path>` | DXF/SFC/CSV を再起動なしで開く（パスはスラッシュ推奨） | `ok` |
| **`fit`** | - | 図面全体が画面に収まるよう自動スケール・センタリング | `ok fit` |
| **`state`** | - | 現在のスケール倍率とオフセット座標を取得 | `scale=0.015 offset=Offset(...)` |
| **`inspector`** | - | 図面内のテキスト数、文字高分布（min/avg/max）を高速プロファイリング | `texts_count=379 ...` |
| **`pick`** | `<i>` | 指定インデックスのエンティティを青マーカーでハイライト表示（指差し） | `selected index=0` |
| **`capture`** | `<abs-path>` | 現在の画面描画結果を指定パスのPNG画像として保存 | `ok C:\...\preview.png` |
| **`denshi_check`** | `<abs.sfc>` | 電子納品の SFC 検査(レイヤ名・用紙・輪郭の余白と線幅・色・破損)。ERROR があれば ng、WARN だけなら ok | `ok 実施_第4号.sfc: error=0 warn=0` |
| **`denshi_convert`** | `<in.tfv\|in.dxf> => <out.sfc> [fixframe]` | tfv/DXF を基準レイヤの SFC にして検査まで。出力先が既にあれば上書きしない。`fixframe` は輪郭の余白を A1 の 20mm に直す。納品用は CADWe'll の SXF 保存を正とする(編集の正本は tfv) | `ok frame margin 10.0mm -> 20.0mm (moved=27 ...) \| ...` |
| **`view`** | `<scale> <ox> <oy>` | 絶対値でスケールと表示位置を指定（ズームイン・パン） | `ok` |
| **`part`** | `<layer> <kind> ...` | 部品（コーン、看板、矢印等）をエージェントレイヤに配置 | `ok` |

---

## 3. 「これと同じにして」に対する視覚グラウンディング合意形成手順

現場から「この図面と同じにして」という曖昧な依頼を受けた際、生DXFのgrep走査や当てずっぽうな総当たり編集は厳禁です。

1. **投影**: `.\cad-cp.cmd "open C:/path/to/target.dxf"` $\rightarrow$ `.\cad-cp.cmd "fit"`
2. **分析**: `.\cad-cp.cmd "inspector"` で主要テキストやブロックを把握。
3. **指差し**: `.\cad-cp.cmd "pick 0"` で該当要素をハイライトし、`.\cad-cp.cmd "capture C:/path/to/focus.png"`
4. **質問**: キャプチャ画像を示しながら、「同じにするのはハイライトした【A: 測点旗のフォーマット】【B: 台形区間の幾何分割】【C: レイヤ色体系】のどれですか？」と質問する。
5. **実行**: 人間の回答を得てから決定論的に生成し、新図面を `open` して実画面で引き渡す。

---

## 4. ビルドと依存関係

- **JDK 21**: `C:\Program Files\Java\jdk-21`（`$env:JAVA_HOME`）
- **Gradle Wrapper**: `.\gradlew.bat :desktop:compileKotlin :desktop:dumpRuntimeClasspath`
- **ランタイムクラスパス**: `desktop/build/viewer-classpath.txt`
