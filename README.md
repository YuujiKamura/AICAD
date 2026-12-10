# AICAD - AI-Native CAD Engine & Viewer

Kotlin Compose Desktop で実装された、**AIエージェントとの協調・外部遠隔制御に特化した超軽量・高速CADエンジン＆ビューワ**です。

熊本県の土木・舗装工事における展開図照査、交通規制図作図、道路線形描画などのビジュアルグラウンディングUI基盤として設計されています。

> **🤖 AI Agents Onboarding**:
> 外部AI（Claude Code, Gemini CLI, OpenAI Codex等）が本リポジトリで作業または連携する場合は、**[`AGENTS.md`](./AGENTS.md)** を参照してください。Control Plane（CP 9876）による完全自動制御プロトコルが定義されています。

---

## 主な特徴

1. **超高速・軽量デスクトップ描画**:
   - Kotlin Compose Desktop / Swing ダイレクト描画により、重い汎用CADと異なり**わずか数秒で起動**。
   - 1,000エンティティ以上の複雑な土木図面・ハッチング・寸法線を瞬時にレンダリング。
2. **AI協調のための Control Plane (CP 9876)**:
   - バックドアに TCP ソケットサーバーを常駐。
   - 外部スクリプトやAIエージェントから、再起動なしで図面切替（`open`）、視点調整（`fit`/`view`）、要素検査（`inspector`）、青マーカー指差し（`pick`）、画面スクショ（`capture`）をミリ秒で実行。
3. **日本語CAD文字コード自動判別**:
   - DXF/SFC のテキストを「厳密 UTF-8 デコード $\rightarrow$ 失敗時に MS932(CP932) フォールバック」で自動判定し、現場図面の文字化けを完全防止。
4. **マルチエージェント作図・編集機構**:
   - 1エージェント = 1レイヤの所有権管理（`AgentLayers`）。
   - コーンや看板などの保安施設部品（`Parts`）を座標指定で配置・代表点編集・DRC（デザインルールチェック）。

---

## クイックスタート

### 1. 必要要件
- **JDK 21**: `C:\Program Files\Java\jdk-21`（`$env:JAVA_HOME` に設定）
- **PowerShell 7 (`pwsh`)**

### 2. 起動方法

```powershell
# 対話型デスクトップへ持続プロセスとして起動 (WMI隔離脱出)
.\launch-aicad.cmd

# または DXF を指定して起動
.\launch-aicad.cmd "C:\path\to\drawing.dxf"
```

### 3. AI / 外部スクリプトからの遠隔操作 (CP 9876)

```powershell
# 図面の切替（再起動不要）
.\cad-cp.cmd "open C:/path/to/drawing.dxf"

# 使用できる空間を表示し、紙面に切り替えて全体フィット
.\cad-cp.cmd "layouts"
.\cad-cp.cmd "layout Layout1"

# 全景フィット
.\cad-cp.cmd "fit"

# 要素プロファイリング（テキスト数、文字高など）
.\cad-cp.cmd "inspector"

# 特定要素を青マーカーでハイライト（指差し）
.\cad-cp.cmd "pick 0"

# スクリーンショット撮影
.\cad-cp.cmd "capture C:/path/to/screenshot.png"
```

### 4. Ghostty のタブ内に表示する

Windows x64 の Visual Studio C++ Build Tools と Windows SDK を使って、D3D11 共有テクスチャ用の DLL をビルドします。Ghostty では、AICAD 用のタブを開いておきます。

```powershell
.\gradlew.bat :desktop:compileKotlin :desktop:dumpRuntimeClasspath :desktop:buildGhosttySurface
Get-ChildItem \\.\pipe\ | Where-Object Name -Like 'ghostty-winui3-*'
.\launch-aicad.cmd --ghostty-pipe '\\.\pipe\ghostty-winui3-<session>-<pid>' --ghostty-tab '0'
.\cad-cp.cmd "open C:/path/to/drawing.dxf"
.\cad-cp.cmd "layout Layout1"
```

AICAD は指定タブの右スロットに表示されます。タブの既定値は先頭（`0`）で、`id=t_001` の形式でも指定できます。スロット内でホイール拡大・縮小、ドラッグによるパン、クリックによる要素選択が使えます。CP は通常起動と同じポート `9876` を使い、埋め込み時の `capture` は CAD の描画バッファを PNG に保存します。

---

## リポジトリ構成

- **`desktop/`**: Compose Desktop アプリケーション本体、UI描画、CPソケットサーバー
- **`common/`**: DXF / SFC / CSV パーサー、寸法・ラベル計算、エージェント編集モデル
- **`legacy_v1_python/`**: 2025年2月当初の Tkinter ベース試作版（歴史的資産として保存）

---

## 設定

| 名前 | 既定値 | 説明 |
|---|---|---|
| `AICAD_COMPANY`(環境変数)/ `-Daicad.company=...`(システムプロパティ、こちらが優先) | 空 | 書き出す DXF の図面プロパティ「最終保存者」(OBJECTS の `DWGPROPS COOKIE`、グループコード 8)に入れる会社名。改行以降は捨てる |

---

## テスト

```powershell
.\gradlew.bat :common:allTests :desktop:test
```

一部のテストは、リポジトリに含めない実データ(現場の図面など)を読みます。置き場所は中立なキーで引き、
環境変数 `AICAD_DATA_<KEY>`(例 `AICAD_DATA_SITE_A`)か、リポジトリ直下の `local-data.properties`
(git 管理外。`local-data.properties.example` を写して書く)で設定します。未設定ならそのテストはスキップされます。

---

## ライセンス

MIT License — [`LICENSE`](./LICENSE) を参照。Copyright (c) 2026 Yuuji Kamura

---

## 背景画像

「ファイル」→「背景画像を読み込む...」で JPEG / PNG を図面の背面に表示できます。読み込み後、左下座標・幅・高さ・不透明度を入力するか、「背景を2点で配置」で画像の対角を図面上で指定します。2点指定では指定した矩形に合わせて画像が伸縮し、回転はできません。図形の座標は変わりません。

「背景設定を保存...」で画像への参照と配置を保存できます。図面と同じフォルダーに `図面名.dxf.background.properties` の名前で保存すると、次回その図面を開いた際に自動で読み込みます。画像と設定ファイルは図面と一緒に保管してください。背景は画面表示用であり、DXF や PDF に画像を埋め込みません。画像の位置や縮尺を合わせる際は、既知の基準点を確認してください。
