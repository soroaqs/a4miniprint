# 5 寸照片尺寸与照片排版 UX 实施记录

- 日期：2026-12-07
- 版本：1.0.10（versionCode 11）
- 方案：`docs/plans/20261207-photo-size-5inch.md`
- 状态：已实施；构建通过；用户真机反馈功能正确、下拉 UI 观感确认

## 1. 关键决策

| 决策点 | 结论 |
| --- | --- |
| 输出纸张 | 固定 A4，不改系统打印纸张 |
| 尺寸预设 | `PrintPreset` 自带单张尺寸、网格行列数和下拉文案资源 |
| 5 寸 | 3.5×5 英寸 = `88.9×127mm`，5:7，2×2，每页 4 张 |
| 4×6 近似 | `99×148.5mm`，2:3，2×2；数值、间隙、排版逻辑完全不变 |
| 尺寸选择 | Spinner，列表 5 寸在前、4×6 近似在后；默认 4×6 近似 |
| 顶层模式 | `PHOTO_4X6` → `PHOTO_LAYOUT`，UI 文案「照片排版」 |
| 排版模式 | 枚举 `A4_GRID` 保留；UI 文案改为「每页多张（按尺寸自动）」 |
| 每页一张 | 继续落在网格左上格，不居中 |
| 填充方式 | 逻辑不变；「填满 4×6」文案改为「填满格子」 |
| 输出精度 | 不变（PDF 仍固定 300DPI） |
| 状态保留 | 重新选择照片时保留当前尺寸；冷启动回到默认 4×6 近似 |

## 2. 与方案的偏差

无逻辑偏差。实现细节：

- Spinner 先 `setSelection` 再挂监听，初始布局回调写入的仍是默认值，不会覆盖用户选择。
- `PrintPreset.labelRes` 直接引用 `R.string`，满足「用户可见文案放入 strings.xml」。
- `PrintConfig` 删除了 `gridColumns / gridRows / slotSize`，`preset` 改名 `defaultPreset`。

## 3. 实施过程

1. `data/PrintModels.kt`：`PrintTaskMode.PHOTO_4X6` → `PHOTO_LAYOUT`。
2. `config/PrintConfig.kt`：
   - `preset` → `defaultPreset`；删除 `gridColumns / gridRows / slotSize`。
   - `PrintPreset` 增加 `labelRes / gridColumns / gridRows`。
   - 新增 `EXACT_3_5X5_ON_A4`（88.9×127，2×2）。
   - `NEAR_4X6_ON_A4` 改为 99×148.5，2×2，标签「4×6 近似 (六寸) · 99×148.5mm」。
3. `layout/PrintLayoutPlanner.kt`：`plan()` 增加 `preset` 参数；分页、行列、单张尺寸、间隙全部从 preset 读取。
4. `ui/MainActivity.kt`：
   - 新增 `selectedPreset` 与 Spinner 初始化/监听。
   - 删除 `presetLabelText` 赋值。
   - `startPrint` 把 `selectedPreset` 传给 planner。
   - `PHOTO_4X6` 全部改为 `PHOTO_LAYOUT`。
5. `res/values/strings.xml`：新增 `photo_size`、`preset_3_5x5`、`preset_4x6_near`；
   更新 `task_photo`、`mode_grid`、`fit_cover`；删除 `preset_label`。
6. `res/layout/activity_main.xml`：照片选项区新增「照片尺寸」+ Spinner；删除预设标签。
7. 版本号 1.0.10（versionCode 11）。
8. 同步 README / architecture / CHANGELOG。

## 4. 坐标核算

4×6 近似（与 v1.0.9 相同）：

```text
水平空隙 = (210 - 99×2) / 3 = 4mm
垂直空隙 = (297 - 148.5×2) / 3 = 0mm
左列 4 - 103mm，右列 107 - 206mm
纵向 0 - 148.5mm、148.5 - 297mm
校准后左列 3.5 - 102.5mm，右列 106.5 - 205.5mm
```

5 寸：

```text
水平空隙 = (210 - 88.9×2) / 3 ≈ 10.7333mm
垂直空隙 = (297 - 127×2) / 3 ≈ 14.3333mm
未校准：左列 10.73 - 99.63mm，右列 110.37 - 199.27mm
        纵向 14.33 - 141.33mm、155.67 - 282.67mm
校准后：左列 10.2 - 99.1mm，右列 109.9 - 198.8mm
每页一张（左上格）：约 (10.2, 14.3)mm
```

## 5. 构建验证

```text
./gradlew assembleDebug --no-daemon    -> BUILD SUCCESSFUL
./gradlew assembleRelease --no-daemon  -> BUILD SUCCESSFUL
```

Manifest 未新增权限。版本 1.0.10 / versionCode 11。

## 6. 真机 / Save as PDF 验证

用户真机反馈功能正确；以下细项未逐项提供数据，可按需抽查：

1. 冷启动默认选中「4×6 近似 (六寸) · 99×148.5mm」，下拉列表顺序为 5 寸在前。
2. 4×6 回归：每页 4 张，间距 4mm / 0mm，坐标与 v1.0.9 一致。
3. 5 寸：每页 4 张，Save as PDF 量取单张约 88.9×127mm，间距约 10.73 / 14.33mm。
4. 每页一张：
   - 4×6 近似单张约 `(3.5, 0)mm`；
   - 5 寸单张约 `(10.2, 14.3)mm`，确认未居中。
5. 填充：「完整显示」不裁切留白；「填满格子」按 5:7 / 2:3 裁切。
6. 切换尺寸后重新选择照片，确认尺寸选择保留。
7. PDF 回归：载入 PDF 自动进入分栏拆印，逐页切分线/预览/打印不变。
8. 真实打印机输出 5 寸成品量尺（系统打印服务/打印机可能缩放）。

## 7. 遗留问题

- 尺寸选择只在当前进程内保留；Activity 重建或冷启动会回到默认 4×6 近似（与现有选择不持久化行为一致）。
- 5 寸 UI 显示 89mm，内部按 88.9mm 排版，尺量可能有 0.1mm 级差异。
- 打印机物理缩放会直接影响成品尺寸，需真机确认。
- 本次不新增其他尺寸；未来 7 寸等 1×1 预设可直接复用 `PrintPreset` 网格机制。

## 8. 后续 UI 调整（真机反馈）

真机反馈照片尺寸下拉的两个观感问题，已调整：

- **弹层遮挡控件**：默认下拉弹层与 Spinner 顶部对齐，会盖住控件。
  在 Spinner 上显式设置 `android:overlapAnchor="false"`，并加 `dropDownVerticalOffset=4dp`，
  弹层从控件下方展开（AppCompat 的弹层会从 Spinner 的属性里读取这两个值）。
- **勾选离文字太远**：默认 `simple_spinner_dropdown_item` 把勾选放在整行最右端，
  弹层较宽时距离文字很远。改为自定义条目布局，勾选放到文字左侧，并隐藏未选中项的勾选。
- 控件外观：白底 8dp 圆角、1dp 描边、右侧 chevron；弹层白底圆角 + 6dp elevation。
  组件仍是 `Spinner` + `ArrayAdapter`，只替换 item 布局和背景资源，不改选择逻辑。
- 修复：`ArrayAdapter` 的 3 参构造会把条目根 View 强转成 `TextView`，
  自定义 `LinearLayout` 条目会在首次布局时 `ClassCastException` 闪退；
  改用 4 参构造显式指定 `android.R.id.text1`。

## 9. 改动文件清单

```text
app/build.gradle.kts
app/src/main/java/io/github/soroaqs/a4miniprint/config/PrintConfig.kt
app/src/main/java/io/github/soroaqs/a4miniprint/data/PrintModels.kt
app/src/main/java/io/github/soroaqs/a4miniprint/layout/PrintLayoutPlanner.kt
app/src/main/java/io/github/soroaqs/a4miniprint/ui/MainActivity.kt
app/src/main/res/drawable/bg_photo_size_popup.xml        (新增)
app/src/main/res/drawable/bg_photo_size_selector.xml     (新增)
app/src/main/res/drawable/ic_check.xml                   (新增)
app/src/main/res/drawable/ic_chevron_down.xml            (新增)
app/src/main/res/layout/activity_main.xml
app/src/main/res/layout/item_photo_size_dropdown.xml     (新增)
app/src/main/res/layout/item_photo_size_selected.xml     (新增)
app/src/main/res/values/strings.xml
docs/architecture.md
docs/plans/20261207-photo-size-5inch.md
docs/features/20261207-photo-size-5inch.md        (新增)
README.md
CHANGELOG.md
```
