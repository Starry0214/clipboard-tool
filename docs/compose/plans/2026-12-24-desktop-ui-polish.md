# 桌面端 UI 轻量精修施工文档

> 适用项目：`e:\工具\剪切板工具开发\ClipboardTool`（WPF, `net9.0-windows`）  
> 目标：在不推翻现有类 Fluent 亮色卡片风格、不改动业务与交互逻辑的前提下，消除明显粗糙感、统一主窗口/悬浮窗/设置窗视觉细节。  
> 编写日期：2026-12-24  
> 协作定位：可直接由 `dsh` 按任务包派发给多个 agent 执行（详见 §4）。

---

## 1. 目标与范围边界

### 要做的（高性价比精修）
1. 全局补充细长圆角 `ScrollBar` 样式（当前为 WPF 默认灰宽滚动条，最显老旧）。
2. 搜索框占位符去掉彩色 Emoji `🔍`，改为单色线性矢量放大镜；搜索栏改为 `Grid` 自动分列，去掉写死的 `Padding="0,0,96,0"` / `"0,0,90,0"`，防止来源筛选显示时重叠。
3. 统一 [MainWindow.xaml](file:///e:/工具/剪切板工具开发/ClipboardTool/MainWindow.xaml) 与 [OverlayWindow.xaml](file:///e:/工具/剪切板工具开发/ClipboardTool/OverlayWindow.xaml) 的列表项样式与选中/悬停配色（全部复用 `App.xaml` 的 `FluentListBoxItem`），并清理两份重复的矢量图标定义（抽成 `Geometry` 资源或共享模板，**不改后台 `x:Name` 与事件签名**）。
4. [OverlayWindow.xaml](file:///e:/工具/剪切板工具开发/ClipboardTool/OverlayWindow.xaml) 底部新增一行极淡的快捷键提示条（`Enter 粘贴 · Ctrl+Enter 纯文本 · 双击预览 · Esc 关闭`）。
5. [SettingsWindow.xaml](file:///e:/工具/剪切板工具开发/ClipboardTool/SettingsWindow.xaml) 上半截（全局热键、历史条数、悬浮列表高度）统一包入 `CardBorder` 分组卡片，调整默认尺寸避免展开多端同步后过于局促。

### 明确不做的
- **不做深色模式**：现有大量硬编码色值（`White`、`#1A1A1A`、`#ECECEC`），改造面大，独立另立需求。
- **不给 `OverlayWindow` 加 Mica/亚克力/模糊背景或 `DropShadowEffect`**：本机 HAGS + 虚拟显卡环境下易引发闪黑及 ~47MB 软件渲染内存开销（见 `AGENTS.md`）。
- **不改动窗口动画逻辑**：保持 `AnimateIn` / `AnimateOut` 的纯 `Opacity` 淡入/淡出，禁改回 Clip 或位移几何动画。
- **不改任何业务逻辑、热键、同步、数据库、多文件组（`files`）逻辑**：若工作区已存在 `files` 类型相关的 XAML 触发器或图标模板，施工时必须完整保留。

---

## 2. 现状问题定位（精确到文件与行号）

| 编号 | 文件 | 现状问题 | 影响 |
|---|---|---|---|
| P1 | [App.xaml](file:///e:/工具/剪切板工具开发/ClipboardTool/App.xaml) | 未定义 `ScrollBar` 隐式或显式样式 | 所有列表和设置窗仍用 Windows 经典灰宽滚动条 |
| P2 | [MainWindow.xaml](file:///e:/工具/剪切板工具开发/ClipboardTool/MainWindow.xaml#L24-L30) | 占位符使用 `🔍 搜索历史记录` 且未设 `IsHitTestVisible="False"`；`TextBox` 写死 `Padding="0,0,96,0"` | 风格割裂、点文字可能遮挡聚焦、来源筛选展开后长词易重叠 |
| P3 | [OverlayWindow.xaml](file:///e:/工具/剪切板工具开发/ClipboardTool/OverlayWindow.xaml#L36-L58) | 占位符同样使用 `🔍 搜索历史`；`TextBox` 写死 `Padding="0,0,90,0"` | 同 P2 |
| P4 | [OverlayWindow.xaml](file:///e:/工具/剪切板工具开发/ClipboardTool/OverlayWindow.xaml#L160-L195) | 自写一份 `ListBoxItem` 模板，未复用 `FluentListBoxItem` | 选中态/悬停色与主窗不一致（`#E8F0FE/#F5F7FA` vs `#DCE9F7/#F0F4F9`） |
| P5 | [App.xaml](file:///e:/工具/剪切板工具开发/ClipboardTool/App.xaml#L254-L280) | `FilterIconButton` 仍残留无用的 `FontFamily="Segoe MDL2 Assets"` | 冗余样式声明 |
| P6 | [MainWindow.xaml](file:///e:/工具/剪切板工具开发/ClipboardTool/MainWindow.xaml#L31-L116) / [OverlayWindow.xaml](file:///e:/工具/剪切板工具开发/ClipboardTool/OverlayWindow.xaml#L60-L147) | 4 个类型筛选矢量图标 + 3 个来源筛选矢量图标在两窗各复制了一份 | 维护成本高（后续加图标需改两处） |
| P7 | [OverlayWindow.xaml](file:///e:/工具/剪切板工具开发/ClipboardTool/OverlayWindow.xaml) | 无底部操作提示 | 用户不易发现 `Ctrl+Enter` 纯文本粘贴、双击预览等快捷操作 |
| P8 | [SettingsWindow.xaml](file:///e:/工具/剪切板工具开发/ClipboardTool/SettingsWindow.xaml#L19-L47) | 前 3 个设置区裸排在窗口背景上，后 4 个区包了 `CardBorder`；默认 `Width="400" Height="420"` 偏小 | 视觉层级不统一，开启多端同步后滚动很长 |

---

## 3. 分项施工方案

### T1：`App.xaml` 全局样式补充与收口

**修改文件**：`ClipboardTool/App.xaml`

1. **新增细长圆角滚动条样式（隐式 `TargetType="ScrollBar"`）**
   - 垂直滚动条 `Width="6"`（`MinWidth="6"`），水平 `Height="6"`（`MinHeight="6"`）；
   - 轨道背景 `Transparent`，滑块为 `CornerRadius="3"` 的 `Border`，常态 `#C8CDD5`（低对比不抢眼），悬停 `#9AA3B0`，拖拽 `#7A8594`；
   - 去掉上下箭头按钮（`RepeatButton` 高度/宽度设为 0 或不放在模板里），让滚动条极简现代；
   - 隐式生效即可自动美化 `MainWindow`、`OverlayWindow`、`SettingsWindow` 以及 `TextPreviewWindow` 的滚动条。
2. **补充共享矢量图标几何资源（`Geometry` / `Style`）**
   - 在 `Application.Resources` 新增轻量 `Geometry` 或纯色画笔资源：
     - `DividerBrush` = `#ECECEC`
     - `SubtleBgBrush` = `#F7F8FA`
     - `IconSearchGeometry` = 单色放大镜路径（如 `M 11,4 A 7,7 0 1 0 11,18 A 7,7 0 1 0 11,4 Z M 16.2,16.2 L 20,20`，配合 `Stretch="Uniform"`、`StrokeThickness="1.8"`、`Width="14" Height="14"`）
     - （可选）将筛选栏的 `Path Data` 抽为 `Geometry` 资源供 `MainWindow` 与 `OverlayWindow` 共用，**保留各自窗口里的 `RadioButton` / `Button` 的 `x:Name` 和事件绑定不变**。
3. **清理 `FilterIconButton`**
   - 移除无用的 `<Setter Property="FontFamily" Value="Segoe MDL2 Assets"/>`。
   - 悬停背景 `#EDEFF2`、选中背景 `{StaticResource SelectedBgBrush}`、选中前景 `{StaticResource AccentBrush}` 保持清晰层次。
4. **微调 `FluentListBoxItem`**
   - 统一主窗口和悬浮窗的选中/悬停视觉：
     - 常态：`Transparent`
     - 悬停：`{StaticResource HoverBgBrush}`（`#F0F4F9`）
     - 选中：`{StaticResource SelectedBgBrush}`（`#DCE9F7`）
     - 同时触发 `IsSelected=True` 且 `IsMouseOver=True` 时保持选中色（把 `IsSelected` 放在 `IsMouseOver` 后面或补 `MultiTrigger`，避免鼠标移到已选条目上颜色反而变浅——**顺手修这个现有小瑕疵**）。
   - 将底部 `Rectangle` 分隔线色值改为 `{StaticResource DividerBrush}`，并确认 `ListBoxItem` 的 `AlternationCount` 或 `Margin="10,0"` 下视觉清爽。若想去掉最后一条多余分隔线，可用 `OverlayWindow` / `MainWindow` 仅在列表间距上微调或保持极浅色 `#F0F0F0`（**不要**为了去最后一条线引入复杂的 Converter 或破坏 `VirtualizationMode="Recycling"`）。
5. **微调 `FluentCheckBox`**
   - 当前默认 `Margin="0,0,0,8"` 导致卡片内最后一项多余下边距，可保留默认或按需在 `SettingsWindow` 内显式归零最后一项下边距。

---

### T2：`MainWindow.xaml` 搜索栏与列表精修

**修改文件**：`ClipboardTool/MainWindow.xaml`

1. **搜索栏改为 `Grid` 自动分列**：
   ```xml
   <Grid>
       <Grid.ColumnDefinitions>
           <ColumnDefinition Width="Auto"/> <!-- 放大镜图标 -->
           <ColumnDefinition Width="*"/>    <!-- 输入框 + 占位符 -->
           <ColumnDefinition Width="Auto"/> <!-- 右侧筛选图标组 -->
       </Grid.ColumnDefinitions>
       <!-- Col 0: 矢量放大镜 -->
       <Path Grid.Column="0" Data="{StaticResource IconSearchGeometry}"
             Stroke="{StaticResource TextMutedBrush}" StrokeThickness="1.8"
             StrokeStartLineCap="Round" StrokeEndLineCap="Round"
             Stretch="Uniform" Width="14" Height="14"
             Margin="2,0,8,0" VerticalAlignment="Center" IsHitTestVisible="False"/>
       <!-- Col 1: 占位符（必加 IsHitTestVisible="False"）+ SearchBox -->
       <Grid Grid.Column="1">
           <TextBlock Text="搜索历史记录" FontSize="13"
                      Foreground="{StaticResource TextMutedBrush}"
                      VerticalAlignment="Center" IsHitTestVisible="False"
                      Visibility="{Binding Text.Length, ElementName=SearchBox, Converter={StaticResource StringToVisibility}}"/>
           <TextBox x:Name="SearchBox" BorderThickness="0" Background="Transparent"
                    FontSize="13" VerticalContentAlignment="Center"
                    CaretBrush="{StaticResource AccentBrush}"/>
       </Grid>
       <!-- Col 2: 原有筛选图标组（保持所有 x:Name 和 Click/Checked 不变） -->
       <StackPanel Grid.Column="2" Orientation="Horizontal" VerticalAlignment="Center" Margin="8,0,0,0">
           ...
       </StackPanel>
   </Grid>
   ```
   - 删除原来写死的 `Padding="0,0,96,0"` 和 `Margin="-4,0"`。
2. **列表与条目**：
   - `HistoryList` 已使用 `BasedOn="{StaticResource FluentListBoxItem}"`，T1 改好后自动生效。
   - **重要保护**：检查当前工作区 `MainWindow.xaml` 中是否已有 `Type="files"` 的 `DataTrigger` 与 `FilesPanel`；若有，**原样保留**，不得删除或改写绑定。
3. **底部栏**：
   - 保持现有按钮与版本号结构，仅确认 `VersionText` 颜色用 `{StaticResource TextMutedBrush}`、按钮间距一致（`8`）。

---

### T3：`OverlayWindow.xaml` 搜索栏、列表与快捷键提示条

**修改文件**：`ClipboardTool/OverlayWindow.xaml`

> **硬约束**：禁止修改 `Window` 的 `AllowsTransparency="True"`、`Background="Transparent"`、`SizeToContent="Height"`、`SnapsToDevicePixels="True"`，禁止添加 `DropShadowEffect`，禁止修改 `OverlayWindow.xaml.cs` 的 `ShowAt` 定位与 `AnimateIn`/`AnimateOut` 淡入淡出逻辑。

1. **搜索栏同步改造**（与 T2 结构完全一致）：
   - 用 `Grid` 三列（放大镜 `Auto` / 输入框 `*` / 筛选图标组 `Auto`）；
   - 去掉 `🔍` Emoji 和 `Padding="0,0,90,0"`；
   - 占位符文字 `"搜索历史"` 加 `IsHitTestVisible="False"`；
   - 顶部搜索栏底色使用 `{StaticResource SubtleBgBrush}`（`#F7F8FA`）；
   - 保留 `SearchBox` 的极简无边框 `Style`、`FilterAll/Text/Image/File`、`SourceFilterPanel`、`SourceFilterBtn` 全部 `x:Name` 与事件。
2. **复用全局 `FluentListBoxItem`**：
   - 删除 `OverlayWindow.xaml` 内联重复的 `ListBoxItem` `Style`（原 L160-L195），替换为：
     ```xml
     <ListBox.ItemContainerStyle>
         <Style TargetType="ListBoxItem" BasedOn="{StaticResource FluentListBoxItem}"/>
     </ListBox.ItemContainerStyle>
     ```
   - 保持 `VirtualizingPanel.IsVirtualizing="True"` 和 `VirtualizingPanel.VirtualizationMode="Recycling"` **绝不关闭**。
   - 同样完整保留可能已存在的 `Type="files"` `DataTrigger` 与模板。
3. **新增极淡底部快捷键提示条**：
   - 在 `DockPanel` 内、`HistoryList` **之前**加 `DockPanel.Dock="Bottom"` 的提示栏（保证 `HistoryList` 仍占满剩余空间）：
     ```xml
     <Border DockPanel.Dock="Bottom"
             Background="{StaticResource SubtleBgBrush}"
             BorderBrush="{StaticResource DividerBrush}"
             BorderThickness="0,1,0,0"
             CornerRadius="0,0,11,11"
             Padding="12,5">
         <TextBlock Text="Enter 粘贴  ·  Ctrl+Enter 纯文本  ·  双击预览  ·  Esc 关闭"
                    FontSize="11"
                    Foreground="{StaticResource TextMutedBrush}"
                    HorizontalAlignment="Center"/>
     </Border>
     ```
   - 注意圆角与外层白底 `Border`（`CornerRadius="11"`）匹配，避免底角溢出。
   - **高度收敛提醒**：底部条仅增加约 24px，不会影响 `OverlayWindow.xaml.cs` 的 `DispatcherTimer` 收敛定位；但若 `MaxHeight` 在代码里有硬算，验收时需检查多条记录状态下悬浮窗不超出屏幕工作区底部。

---

### T4：`SettingsWindow.xaml` 卡片化分组与尺寸调整

**修改文件**：`ClipboardTool/SettingsWindow.xaml`

1. **调整窗口尺寸**：
   - `Width="440" Height="540"`，`MinWidth="400" MinHeight="440"`。
2. **统一所有分区为「标题 + `CardBorder`」层级**：
   - 将上半截裸排的 3 个分区装进 `CardBorder`：
     - **全局热键**：`WinVCheck` + `WinVHintBox` + `自定义快捷键` 标签 + `HotkeyBox`；
     - **显示与历史**：可将「历史条数上限」与「悬浮列表高度」合并为一张卡片（减少碎片感），或各自成卡（推荐合并为一张卡片，中间留 `12px` 间距）；
   - 下半截「启动与粘贴选项 / 数据目录 / 关于 / 实验性功能」保持 `CardBorder`，统一标题 `Margin="0,12,0,6"`（首个标题 `Margin="0,0,0,6"`）；
   - 卡片内最后一项 `CheckBox` / `TextBox` 下边距设为 `0`，避免卡片底部留白过厚；
   - 保留 `SettingsWindow.xaml.cs` 引用的全部 `x:Name` 与事件（尤其是 `WinVCheck`、`HotkeyBox`、`MaxBox`、`OverlayHeightBox`、`AutoStartCheck`、`StartMenuCheck`、`PlainCheck`、`SyncCheck`、`SyncPanel`、`SyncUserBox`、`SyncPassBox`、`SyncDeviceBox`、`SyncLoginBtn`、`SyncRegisterBtn`、`SyncLogoutBtn`、`SyncNowBtn`、`SyncStatusText`、`DataDirText`、`SizeText`、`AboutVersionText`）。
   - **XAML 初始化顺序陷阱**：禁止在 XAML 中给任何带事件绑定的 `CheckBox`/`RadioButton` 新加 `IsChecked="True"`。

---

### T5（可选顺手核查）：对话框色板一致性

**检查文件**（仅核查，不强改）：
- `ClipboardTool/ConfirmDialog.xaml`
- `ClipboardTool/DeleteDialog.xaml`
- `ClipboardTool/ClearDialog.xaml`

仅确认是否都已使用 `{StaticResource CardBrush}`、`{StaticResource TextPrimaryBrush}`、`{StaticResource TextSecondaryBrush}`、`{StaticResource FluentButtonSecondary}`、`{StaticResource DangerButton}`。现状已基本一致，无需改动 `WindowChrome` 与 `DropShadowEffect`（对话框是低频瞬态窗口，不影响悬浮窗）。

---

## 4. 给 `dsh` 的多 Agent 协同建议

所有修改都在 `ClipboardTool/` 目录下，且文件边界清晰：

1. **串行前置（1 个 agent）**：先完成 **T1（`App.xaml`）**，确定所有新资源键名（`DividerBrush`、`SubtleBgBrush`、`IconSearchGeometry`、`ScrollBar` 样式、`FluentListBoxItem` 修复）。
2. **并行施工（3 个 agent，零文件冲突）**：
   - Agent A：**T2（`MainWindow.xaml`）**
   - Agent B：**T3（`OverlayWindow.xaml`）**
   - Agent C：**T4（`SettingsWindow.xaml`）**
3. **收口构建与视觉验收（1 个 agent 或主控）**：
   - 统一执行 `dotnet build`（检查完整输出）与启动实测。

> 注意：若仓库同时在进行「多文件组」施工，T2/T3 修改前必须先 `read_file` 最新版 `MainWindow.xaml` / `OverlayWindow.xaml`，保留多文件组新增的 XAML 节点。

---

## 5. 硬约束与构建注意事项（摘自 `AGENTS.md`）

1. **工作目录**：所有 `dotnet` 命令必须在 `e:\工具\剪切板工具开发\ClipboardTool` 下执行。
2. **杀进程再构建**：`Get-Process -Name ClipboardTool | Stop-Process -Force`（否则 MSB3021 exe 被锁）。
3. **完整检查构建输出**：禁止 `Select-Object -Last N` 截断；`pwsh` 沙箱下禁止对原生 `dotnet.exe` 使用 `2>&1` 或 `>` 重定向（会报 `StandardOutputEncoding` 假失败），裸跑 `dotnet build --no-restore` 即可。
4. **不要碰 `OverlayWindow` 的底层窗口机制**：保持 `AllowsTransparency="True"`、无 `DropShadowEffect`、纯 `Opacity` 动画、列表虚拟化开启。
5. **不要在 XAML 给带事件控件写初始 `IsChecked="True"`**：避免 `InitializeComponent()` 期间触发事件导致空引用闪退。

---

## 6. 验收清单

- [ ] `ClipboardTool` 编译 **0 错误**（且无新增 XAML 静态资源解析错误）。
- [ ] 主窗口 `MainWindow`：
  - [ ] 搜索框放大镜为单色矢量图标，点击占位符文字能正常聚焦输入；
  - [ ] 开启多端同步（`SourceFilterPanel` 可见）后输入超长搜索词，文字不与右侧筛选图标重叠；
  - [ ] 滚动条为细长圆角样式，悬停/拖拽变色自然；
  - [ ] 鼠标悬停在已选中条目上时，选中高亮不会异常变浅；
  - [ ] 文本/图片/文件/（若已合并）多文件组条目展示正常。
- [ ] 悬浮窗 `OverlayWindow`：
  - [ ] 配色与选中/悬停态与主窗口完全一致；
  - [ ] 底部显示极淡快捷键提示条，底角无直角溢出、无遮挡最后一条记录；
  - [ ] Win+V 呼出无闪黑、无明显卡顿、长列表滚动流畅；
  - [ ] 多屏混合 DPI 下弹出位置正常、不超出屏幕底边。
- [ ] 设置窗 `SettingsWindow`：
  - [ ] 所有设置分区均已统一为卡片分组，视觉层级一致；
  - [ ] 默认打开尺寸舒适，勾选「多端同步（实验性）」后布局无截断、无重叠；
  - [ ] 各项开关、热键录制、保存均正常。
- [ ] 若本轮需要发版再更新版本号；纯本地 UI 精修阶段**不要擅自修改 `csproj` `<Version>`**。
