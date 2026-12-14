# VoxFigura-Android 视觉设计系统（Editorial Phonetic Lab）

## 1. 风格定调与品牌继承

- 脱胎于上游桌面端 `minimal` 旗舰分支，保留 Codex 品牌蓝、干净 CAD 矢状面解剖线条、1.6dp 线性矢量图标与全端零 Emoji 的克制学术气质。
- 放弃移动端轻新拟态大投影与高耗电整屏高斯模糊，默认禁用 Material 3 Dynamic Color 以保证声道器官与声学曲线色标语义恒定。
- 四套内置主题：`LIGHT`（亮色）、`OLED_DARK`（OLED 暗色）、`PROOF`（宣纸护眼）、`NORD`（冰川灰蓝）。

## 2. 核心色彩 Token

| Token | Light | OLED Dark | Proof 宣纸 | Nord 冰川 |
| :--- | :--- | :--- | :--- | :--- |
| `bgApp` | `#F6F7F9` | `#0B0E13` | `#F7F5EE` | `#ECEFF4` |
| `surface` | `#FFFFFF` | `#141922` | `#FDFBF5` | `#F8FAFC` |
| `surfaceSub` | `#EEF1F5` | `#1B222E` | `#EDE9DD` | `#E2E8F0` |
| `border` | `#D4DCE4` | `#293342` | `#D9D2C2` | `#CBD5E1` |
| `text` | `#1C2128` | `#E8EDF4` | `#2E2C24` | `#2E3440` |
| `muted` | `#57606A` | `#95A2B3` | `#6E6A5C` | `#4C566A` |
| `accent` | `#0969DA` | `#79AAFF` | `#75642B` | `#466680` |
| `selected` | `#E6F0FC` | `#182942` | `#EFE9D6` | `#DDE7F0` |
| `tractStageBg` | `#FFFFFF` | `#07090D` | `#FCF9F1` | `#F4F7FB` |

## 3. 固定声学与解剖色板（禁止跟随主题漂移）

- 舌体填充/描边：亮 `#D67E7C`(36%) / `#B05856`，暗 `#E08A88`(30%) / `#EC9E9C`
- 气腔 / `A(x)`：亮 `#1D7F7A`，暗 `#80C6C2`
- F0 基频曲线：亮 `#8A5A13`，暗 `#E9C17E`
- 声门下压 `PR`：亮 `#6F52A3`，暗 `#C6B4EC`
- 播放头与闭塞告警：亮 `#B33448`，暗 `#F69BA1`
- 校验通过：亮 `#267544`，暗 `#86C99A`

## 4. 语音学排版规范

- 所有 IPA 展示与键盘音素强制绑定 `PTBIPAPlus-Regular.ttf`（SIL OFL 1.1），**禁止设置 `includeFontPadding = false`**，以免声调符号与上下附标被裁切。
- 展示 IPA：`24–28sp` / 行高 `1.55`；音标键与卡片：`18–20sp` / 行高 `1.45`；方言词目：`17sp`；声学读数：`11–12sp` + `tnum` 等宽数字。
