# 照片尺寸扩展与 UX 调整方案（标准 5 寸 3.5×5 + 4×6 近似）

- 日期：2026-12-07
- 状态：已实施（v1.0.10）；见 `docs/features/20261207-photo-size-5inch.md`
- 关联版本：v1.0.9 之后的下一个版本
- 前置：PDF 输入已在 v1.0.9 实现，本方案只改照片排版路径，不影响 PDF/分栏拆印。

## 1. 固定认知

| 项目 | 结论 |
| --- | --- |
| 输出纸张 | 永远 A4 210×297mm，不改系统打印纸张 |
| 4×6 近似 | 99×148.5mm，2:3，2×2 = 4 张/页；**数值、网格、间隙、逻辑全部不动** |
| 5 寸（3.5×5） | 88.9×127mm，5:7，2×2 = 4 张/页；这是本次主要新增目标 |
| 默认尺寸 | 4×6 近似 |
| 「每页一张」 | 保持现状：照片落在该尺寸 2×2 网格的左上格，不居中 |
| 图片填充方式 | 选项和逻辑维持现状，仅把「填满 4×6」文案改为「填满格子」 |
| 输出精度 | 维持现状 |

4×6 只在显示名和文档里补上「近似」，不改排版逻辑。
5 寸内部按 3.5 英寸精确值 `88.9mm` 计算，UI 显示取整后的 `89×127mm`。

## 2. 已确认的 UX

### 2.1 顶层模式

- `4×6 照片` → **`照片排版`**
- `分栏拆印` 不变
- 代码枚举 `PrintTaskMode.PHOTO_4X6` 改名为 `PHOTO_LAYOUT`

### 2.2 照片尺寸控件

使用「尺寸 ComboBox + 排版方式 Radio」：

```
功能模式
  (•) 照片排版
  ( ) 分栏拆印

照片排版
  照片尺寸   [ 3.5×5 (五寸) · 89×127mm             ▼ ]
               - 3.5×5 (五寸) · 89×127mm
               - 4×6 近似 (六寸) · 99×148.5mm
  排版模式   (•) 每页多张（按尺寸自动）   ( ) 每页一张
  图片填充方式 (•) 完整显示（不裁切）      ( ) 填满格子（裁切边缘）
  输出精度   (•) 300DPI 打印优化           ( ) 原始分辨率
```

说明：

- 尺寸列表顺序：5 寸在前、4×6 近似在后；默认选中 4×6 近似。
  若希望默认项排第一，把两项顺序对调即可，不影响逻辑。
- `精确` 二字不出现在 UI；3.5×5 通过 `89×127mm` 表达尺寸。
- 4×6 必须保留「近似」字样。
- 尺寸与密度分开：这样可以组合出「5 寸 + 每页一张」，未来加 7 寸、8 寸只动下拉列表。
- 「A4 四宫格」文案不再准确，改为「每页多张（按尺寸自动）」；枚举 `A4_GRID` 可保留
  （内部含义是「按 preset 网格排多张」），只改文案。

### 2.3 每页一张

保持现有 `buildSlot(row = 0, columnIndex = 0)` 行为，不做居中：

- 4×6 近似单张：左上角约 `(3.5, 0)mm`（含 -0.5mm 横向校准）。
- 5 寸单张：左上格约 `(10.2, 14.3)mm`，不是页面 `(0,0)`，也不是居中。

这是「保持现状左上角」的直接结果；如果以后希望贴页面角或居中，需要单独改锚点。

## 3. 范围与非目标

本次做：

- 新增标准 5 寸（3.5×5）精确尺寸，4 张/页。
- 照片模式更名为「照片排版」。
- 尺寸改用 Spinner；排版模式保留 Radio。
- 4×6 文案补「近似」，逻辑不变。
- 同步 README / architecture / CHANGELOG。

本次不做：

- 不改打印纸张尺寸（仍 A4）。
- 不新增 3×5、7 寸、8 寸、10 寸、A6、钱包照、证件照。
- 不把「每页一张」改成居中或铺满 A4。
- 不改 PDF 输入、分栏拆印、切分线、填充逻辑、输出精度。
- 不改 4×6 的 99×148.5 / 2×2 / 4mm 横向间隙 / 0 纵向间隙。

## 4. 排版规格

### 4.1 PrintPreset

每个 preset 自带网格，避免未来大尺寸套用全局 2×2 出现负边距：

| 预设 | 单张 (mm) | 比例 | 网格 | 每页 | 水平间隙 | 垂直间隙 |
| --- | --- | --- | --- | --- | --- | --- |
| `NEAR_4X6_ON_A4`（现状） | 99×148.5 | 2:3 | 2×2 | 4 | 4mm | 0 |
| `EXACT_3_5X5_ON_A4`（新增） | 88.9×127 | 5:7 | 2×2 | 4 | 10.73mm | 14.33mm |

计算（含 -0.5mm 横向校准后）：

- 4×6：左列 `3.5–102.5`，右列 `106.5–205.5`；纵向 `0–148.5`、`148.5–297`。与现状一致。
- 5 寸：左列 `10.2–99.1`，右列 `109.9–198.8`；纵向 `14.3–141.3`、`155.7–282.7`。

注意：5 寸内部用 `88.9mm`（3.5 英寸精确值），UI 显示 `89×127mm`；
0.1mm 的显示取整不影响打印。

### 4.2 Planner 改动

`PrintLayoutPlanner.plan()` 增加 `preset` 参数：

```kotlin
fun plan(
    photos: List<PhotoMetadata>,
    preset: PrintPreset,
    mode: PrintLayoutMode,
    fitMode: PhotoFitMode,
    resolutionMode: PhotoResolutionMode
): List<PrintPage>
```

- `planGridPages` / `buildGridPage` 用 `preset.gridColumns`、`preset.gridRows` 分页与算行列。
- `buildSlot` 用 `preset.portraitSlot` 和 `preset.gridColumns/gridRows` 算间隙。
- `PrintConfig.gridColumns/gridRows/slotSize` 不再需要，删除。
- `PrintConfig.preset` 改名为 `defaultPreset`，只作为 UI 初始默认；实际排版用 UI 选中的 preset。

### 4.3 单页模式

`planSinglePages` 继续调用 `buildSlot(row = 0, columnIndex = 0)`，不另写居中逻辑。
因此 5 寸单张落在 2×2 网格的左上格 `(10.2, 14.3)mm`。

## 5. 数据与 UI 改动清单

| 文件 | 改动 |
| --- | --- |
| `data/PrintModels.kt` | `PrintTaskMode.PHOTO_4X6` → `PHOTO_LAYOUT`；更新注释 |
| `config/PrintConfig.kt` | `PrintPreset` 增加 `gridColumns`、`gridRows`、`labelRes`；新增 `EXACT_3_5X5_ON_A4`；`NEAR_4X6_ON_A4` 标签改为「4×6 近似 (六寸) · 99×148.5mm」；`preset` → `defaultPreset`；删除 `gridColumns/gridRows/slotSize`；`defaultTaskMode` 改 `PHOTO_LAYOUT` |
| `layout/PrintLayoutPlanner.kt` | `plan()` 增加 `preset` 参数；所有网格/格子尺寸从 preset 读取 |
| `ui/MainActivity.kt` | 新增 `selectedPreset` 状态与 Spinner 监听；删除 `presetLabelText`；`startPrint` 把 `selectedPreset` 传给 planner；`PHOTO_4X6` 全部改 `PHOTO_LAYOUT` |
| `res/layout/activity_main.xml` | `photo_options_section` 内新增「照片尺寸」标签 + `Spinner`；删除 `preset_label_text` |
| `res/values/strings.xml` | `task_photo`、`mode_grid`、`fit_cover` 改文案；新增 `photo_size`、`preset_3_5x5`、`preset_4x6_near`；删除 `preset_label` |
| `README.md` | 功能列表、使用步骤、选项表、4×6/5 寸说明、「填满格子」文案 |
| `docs/architecture.md` | `PHOTO_4X6` → `PHOTO_LAYOUT`；PrintPreset/Planner 说明；5 节新增 5 寸；验证清单 |
| `docs/plans/20261127-pdf-column-split.md` | 历史方案里的 `PHOTO_4X6` 同步改为 `PHOTO_LAYOUT`（或加注） |
| `CHANGELOG.md` | 下一版本用户可见记录 |

## 6. 文案

| key | 文案 |
| --- | --- |
| `task_photo` | 照片排版 |
| `photo_size` | 照片尺寸 |
| `preset_3_5x5` | 3.5×5 (五寸) · 89×127mm |
| `preset_4x6_near` | 4×6 近似 (六寸) · 99×148.5mm |
| `mode_grid` | 每页多张（按尺寸自动） |
| `mode_single` | 每页一张 |
| `fit_contain` | 完整显示（不裁切） |
| `fit_cover` | 填满格子（裁切边缘） |
| `layout_mode` | 排版模式 |
| `fit_mode` | 图片填充方式 |
| `resolution_mode` / `resolution_print` / `resolution_original` | 不变 |
| `preset_label` | 删除 |

字号/样式沿用现有：尺寸标签 14sp、Spinner 默认样式、其余 RadioGroup 不变。

## 7. 状态与生命周期

- 冷启动默认 `defaultPreset = NEAR_4X6_ON_A4`。
- 照片模式下载入新图片时，保留用户当前选择的尺寸（与填充方式、输出精度一致），
  不强制重置；只有任务模式按现有逻辑回到 `PHOTO_LAYOUT`。
- 切换到分栏拆印或载入 PDF 时，照片选项区隐藏，尺寸选择保留但不参与排版。
- PDF 的「锁定照片模式 / 固定 300DPI」逻辑不变，只把枚举名改为 `PHOTO_LAYOUT`。

## 8. 验证

### 8.1 自动

- `./gradlew assembleDebug --no-daemon`
- `./gradlew assembleRelease --no-daemon`
- 确认 Manifest 无新增权限。

### 8.2 需要真机 / Save as PDF 实测

1. 冷启动：默认选中「4×6 近似」，下拉文案与 6 节一致。
2. 4×6 回归：4 张/页、99×148.5、水平 4mm / 垂直 0，与 v1.0.9 输出坐标一致。
3. 5 寸：4 张/页、88.9×127、水平 10.73mm / 垂直 14.33mm。
4. 每页多张 / 每页一张切换：
   - 4×6 单张约 `(3.5, 0)mm`；
   - 5 寸单张约 `(10.2, 14.3)mm`，确认没有居中。
5. 图片填充：
   - 「完整显示」不裁切、留白；
   - 「填满格子」按格子比例裁切。
6. PDF 回归：载入 PDF → 自动分栏拆印，照片选项隐藏，逐页切分线/预览/打印不变。
7. 真实打印：5 寸成品量尺；注意系统打印服务/打印机可能缩放。

## 9. 风险与待确认

| 风险 | 说明 |
| --- | --- |
| 88.9 vs 89 显示取整 | 内部按 3.5 英寸 = 88.9mm 排版，UI 显示 89mm；0.1mm 差异不影响打印，但与尺子量会有极小误差。 |
| 打印机缩放 | 5 寸的 PDF 坐标精确，但系统打印服务/打印机可能缩放，成品尺寸需实测。 |
| 单页左上角 | 5 寸单张落在网格左上格 `(10.2,14.3)mm`，不是页面 `(0,0)`；这是「保持现状」的直接结果。 |
| Spinner 初始回调 | `setSelection` 可能触发 `onItemSelected`；实现时先设默认值或加标志位，避免误覆盖。 |
| 未来 1×1 尺寸 | 7 寸等 1×1 preset 用同一 `buildSlot` 会自然居中；若仍要求左上角，需要单独处理。 |
| 「5 寸」与 4×6 的命名一致性 | 5 寸是标准尺寸（3.5×5 = 88.9×127mm）；4×6 是近似（99×148.5mm），必须保留「近似」。 |

## 10. 4×6 名称修正

- 代码：`NEAR_4X6_ON_A4` 保留，标签改为 `4×6 近似 (六寸) · 99×148.5mm`。
- 文档：README / architecture 统一写「4×6 近似」，不再暗示精确 4×6。
- 逻辑：不改。

## 11. 完成后的记录

实施完成后新增 `docs/features/20261207-photo-size-5inch.md`，记录：

- 实际改动文件；
- 4×6 回归对比结果；
- 5 寸的 Save as PDF / 真机实测数据；
- 单页锚点是否符合预期；
- 遗留问题（未来尺寸、打印机缩放）。
