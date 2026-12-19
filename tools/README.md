# tools — どこを直せば何が変わるか

路線図・区画線数量図・規制図の Python 道具。コマンドはどれも `python tools/kiseizu_grid.py <コマンド>`。

| 直したいこと | ファイル | 主な関数・定数 |
|---|---|---|
| 区画線の数量（丸め、外側線・中央線の延長、破線の本数、カラー） | `marking_sheet.py` | `mark_quantities`、`MARK_ROUND`、`round_half_up` |
| 数量図の内訳表（列、並び順、規格の書き方） | `marking_sheet.py` | `add_mark_layouts`、`mark_by_type`、`mark_spec`、`mark_totals` |
| 図の中のラベル（線種＋L=、角度、旗揚げ、避ける物） | `marking_sheet.py` | `draw_marks`、`along_label`、`straight_run`、`MARK_SEG_LABEL` |
| 展開図の L=・W= の寸法表示 | `marking_sheet.py` | `draw_area_dims`、`area_dims` |
| 字の幅の見積り、折り返し、白地の札、表題欄、字と線の重なり検査 | `sheet_text.py` | `text_width_drawn`（`TEXT_EM`）、`wrap_text`、`title_block`、`layout_text_collisions` |
| 路線図（広域、Layout1）、レイアウトの組み立て、PDF、一括下地 | `route_dxf.py` | `write_route_dxf`、`add_route_layout`、`layouts_to_pdf`、`cmd_route_prep` |
| 施工範囲 JSON (`areas.json`) の検証・要約・汎用部抽出 | `area_schema.py` | `validate_areas`、`load_areas`、`strip_marks`、`summarize_areas` |
| 背景の地図・航空写真・方眼 | `kiseizu_grid.py` | `cmd_build`、`cmd_add_image`、`compose_background` |
| 規制図（看板・保安施設・スライド） | `kiseizu_grid.py` | `site_plan`、`add_map_page`、`cmd_pptx` |

- 案件のデータ（施工範囲・区画線の種類・図の設定）はコードに書かず、案件フォルダの `areas.json`・`sheet.json` に書く。見本は東区1工区 43 秋津町秋田の `４計画・資料/路線図_広域/`。
- 区画線の決まりごと（丸め・ラベル・呼び名）は construction-skills の `kumamoto-koji-shorui-goui`「区画線」の項。コードを直したら合意集と食い違っていないか見る。
- 出したら `python -m pytest tools/test_kiseizu_grid.py` と、PDF を開いて目で見る。DXF の字が線にかかっていないかは AICAD 本体の `desktop/scripts/denshi.ps1 --textfit <dxf> --paper` でも調べられる。
- 古い呼び方 `kiseizu_grid.mark_quantities` なども通る（`kiseizu_grid.__getattr__` が分けたモジュールから引く）。新しく書くコードは分けたモジュールを直接 import する。
- 汎用下地（`build` → `fetch-google` → `route-dxf` → `layout-pdf`）は `python tools/kiseizu_grid.py route-prep --spec <prep.json> --pdf` で一括実行でき、事前に `python tools/kiseizu_grid.py validate-areas <areas.json>` で座標データの検証と面積要約ができる。

## AICAD 本体（Kotlin）の部品
- `part <レイヤ> table cols="No.|線種|規格|数量(m)::r|単価番号::r" rows="1|外側線|実線 W=15cm|41.30|701;..." sort=単価番号 x= y= h=`
  表を列名と行で置く。列幅は字から決め、幅を決めた列だけ折り返す（`desktop/.../agent/TablePart.kt`）。
- `textfit [pad] [minh]`（control plane）／`--textfit <dxf> [--paper]`（コマンドライン）: 字が線に 0.8mm 以内・緑の字・小さい字を一覧にする（`TextFit.kt`）。

## 舗装展開図（求積計算表）— `tenkai.py`

測点の座標から、道路区域展開図と求積計算表（A3 横の Layout1）を作る。107 若葉6丁目・108 長嶺南6丁目でその場のスクリプトで作っていたものを道具にした（2026-12-19）。

```
python tools/tenkai.py spec.json out.dxf --pdf out.pdf
```

| 直したいこと | 場所 |
|---|---|
| 求積の区画の L・W・三角形の書き方 | `block_row`（四角形は 延長→横断→延長→横断 の順に測点を並べる） |
| 区画の合計と範囲の座標求積の突き合わせ | `calc_table`（0.05 m2 より違えば warn、コマンドは終了コード 1） |
| 測点の振り方（ピッチ・追加の断面） | `station_list`、spec の `centerlines[].pitch` / `extra` |
| 幅員の測り方 | `section_width`・`station_width`（道路区域 `road` で測る。`max_w` 超は書かない） |
| 字の置き場所（重ならない所へ逃がす） | `place_labels`・`label_box`（置けなかった字は `collisions` に出る） |
| 表・表題欄・縮尺 | `write_tenkai_dxf` の後半、`sheet_text.title_block` |

spec: `points`（測点名→[x,y]）、`target`（施工範囲の測点名）、`road`（道路区域の外形、任意）、`blocks`、`centerlines`、`block`（表題欄）。点は `tfv_to_areas.py` や測量図の DXF から取る。
