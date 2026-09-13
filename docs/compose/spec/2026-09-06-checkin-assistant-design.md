# 打卡助手 App 设计规格（2026-09-06）

> 状态：需求对齐中（未动工）
> 定位：轻量 Android 小应用；将来可能作为「开发者功能」集成进工具集（如剪贴板工具生态）供用户选用，故代码需模块化、留集成接口。

## 一、需求

### 用户故事
用户（黄俊杰）在新点 OA 环境办公，需要手机端打卡。打卡页位于「新点工作平台 OA」（包名 `com.epoint.workplatform.epoint.oa`）的首页菜单「签到/打卡」。

### 应用行为
点击程序（手动）→ 获取**定位**与**当前时间** → 三重判断通过 → **拉起 OA 打卡页**；不通过则提示未满足的原因。

- 触发方式：手动点击为主 + **可选自动到点**（后续）
- 三重判断：
  1. **工作日**：周一至周五（可配置；节假日口径待定）
  2. **时间段**：多个时间窗口可配置（如上午/下午班）
  3. **地点**：GPS 定位，多地点可配置、选一个「生效地点」、在生效地点 **500m 半径**内
- 动作：三重满足 → 拉起 OA 打卡页（见技术情报 · 拉起方式）

### 配置项（规划）
- 多个地点：名称 + 经纬度（地图选点录入或手动填），可增删
- 生效地点：多选一
- 时间窗口：多条（开始-结束），可增删
- 工作日：周一~周日勾选；节假日排除（后续接日历/接口）
- 距离阈值：默认 500m，可调

## 二、技术情报（已确证，来自 OA APK 反编译 + 真机实验）

### 目标 App
- 包名：`com.epoint.workplatform.epoint.oa`
- 版本：Version 20260901（2026-09-01 版）
- 主 Activity：`com.epoint.workplatform.epoint.oa/com.epoint.workplatform.features.init.WplInitActivity`（exported，桌面 launcher）
- 桌面长按快捷方式含「签到」：intent `act=VIEW` + `cmp=WplInitActivity` + `PersistableBundle{title=签到}`
- 打卡为 H5 + 原生桥混合：进入 H5 打卡页 → JS 调原生桥 `oa_device.oneClickAttendance`（OA_DeviceApi.java）→ 提交考勤

### 开发者模式检测（核心结论）
- **检测对象**：`Settings.Secure.development_settings_enabled == 1`（开发者选项**总开关**）
- **代码位置**：`y.i.j.i.q.j()`（AttendanceUtil，q.java:304）
  ```java
  public static boolean j() {
      return !m() && (Settings.Secure.getInt(contentResolver, "development_settings_enabled", 0) == 1);
  }
  ```
- **触发点**：`OA_DeviceApi.oneClickAttendance` 提交打卡前 → `q.j()==true` → `callback.applyFail("请关闭开发者模式")`
- **真机实验结论**（2026-09-06）：
  - 开着开发者选项总开关 → 打卡页弹「请关闭开发者模式后使用签到功能」（含「查看关闭教程」按钮）→ 被拒
  - 关掉**无线调试**（总开关仍开）→ 仍弹 → 排除无线调试
  - **关闭开发者选项总开关** → 打卡页正常进入 ✓
  - 结论：OA 只检测开发者选项**总开关**，与无线/USB 调试、adb 无关
- **官方豁免通道**（OA 内置）：`m()` 检查本地配置 `developer_ou_list`/`developer_user_list`（按用户 ouguid/userguid 匹配）→ 命中则跳过检测。这是 OA 给内部开发者的白名单（配置由 OA 后台下发，普通用户无）。
- **无整包加固壳**：无 StubApp 类、无脱壳对抗；`libxgVipSecurity.so` 为信鸽推送安全 SDK（正常组件，非防篡改壳）。

### 对辅助 App 的设计含义
1. **真实使用**：手机需关闭开发者选项总开关才能打卡 → 辅助 App 只是「条件判断 + 拉起」，打卡动作本身由用户在 OA 内完成。
2. **开发调试期**：开着开发者选项（便于 adb 调试）时，拉起 OA 打卡页会弹「请关闭开发者模式」——**该弹窗恰好可作为「已到达打卡页」的验证信号**，不影响辅助 App 的拉起逻辑验证。
3. **不改 OA 包**（用户决定：只为调试方便，不动生产工作应用）；不 root（用户机器不可 root）。

## 三、拉起 OA 打卡页的方式

### 首选：模拟桌面快捷方式「签到」
OA 桌面长按「签到」shortcut 的真实链路（已反编译确认）：
1. `ShortcutManager` 的 shortcut intent → `WplInitActivity`（exported）+ `PersistableBundle{title=签到}`
2. `WplInitActivity`/内部逻辑把 title 写入 SharedPreferences（键 `w.t`，见 EpointShortCutActivity.java:21 `d.a.c(w.t, title)`）
3. `EpointMainActivity.onResume` 读到 `w.t` 非空且已登录 → `a0.d(...)` 跳转签到 H5

**问题**：直接 `am start -n WplInitActivity --es title 签到` 只是把 String extra 传给 Activity，**不等于**系统 shortcut 的 PersistableBundle 写入 prefs 的完整链路（真机测试：只到消息主界面，未达打卡页）。

**辅助 App 内可靠做法（待验证，二选一）**：
- **A. 直接发 shortcut intent**：与系统 shortcut 相同
  `Intent(ACTION_VIEW).setComponent(WplInitActivity).putExtra("title","签到")`
  观察 OA 是否走完整链路到打卡页（若 WplInitActivity 自己处理 bundle 写 prefs 则可行）
- **B. 发 broadcast 到 ShortcutActivity 前置**：不可行（not exported）
- **C. 拉主界面 + 无障碍点击首页菜单**：最稳但需无障碍权限，复杂

> 待办：真机验证 A 方案是否直达打卡页；不行则评估 C（无障碍）或「拉起 OA 主界面 + 提示用户手动点签到」的最简方案。

## 四、工程规划（草案）

- 语言/UI：Kotlin + Jetpack Compose（与剪贴板 Android 端一致，便于后续集成/复用）
- Gradle：AGP 8.2.2 + Kotlin 1.9.24（与剪贴板项目同版本）
- SDK：compileSdk/targetSdk 对齐剪贴板项目；minSdk 23（对齐 OA 的 minSdk 经验值，实际按需）
- 模块划分（为将来集成留接口）：
  - `CheckRuleEvaluator`：工作日/时段/地点判定，纯逻辑可单测
  - `LocationService`：定位封装（FusedLocation 或 LocationManager）
  - `OaLauncher`：拉起 OA 打卡页（封装上述 A/C 方案）
  - `ConfigRepository`：多地点/时段/工作日配置持久化（DataStore/SharedPreferences）
  - UI：主界面（触发按钮 + 结果提示）、配置界面（地点/时段/工作日管理）

## 五、权限

- 定位：`ACCESS_FINE_LOCATION` + `ACCESS_COARSE_LOCATION`（运行时申请）
- 启动 OA：普通 Intent 拉起（exported Activity 无需特殊权限）
- 自动触发（若做）：`POST_NOTIFICATIONS`（可选）、后台限制说明

## 六、待确认事项

- [x] ~~项目目录最终位置~~（先独立目录 CheckinLauncherTest 验证，将来可并入工具集）
- [ ] 定位实现：FusedLocationProvider(需GMS) vs LocationManager(原生)？小米无 GMS 则用原生 + 网络/GPS
- [ ] 地点录入方式：地图选点（需要地图SDK）vs 手动填经纬度 vs 从 OA 签到记录反推
- [x] ~~打卡页拉起方案~~（见下「七、深链/拉起调查结论」）
- [ ] 节假日/调休口径（是否接 OA 的工作日接口 `_isWorkingDay`）
- [ ] 自动触发是否需要（后台/WorkManager/AlarmManager）

## 七、深链/拉起调查结论（2026-09-06 实测 + 反编译，重要资产）

### 已测试/已排除的方案
| 方案 | 结果 | 原因 |
|---|---|---|
| 直接 `am start` OA 桌面 shortcut intent（VIEW + WplInitActivity + title=签到） | ❌ 只到消息主界面 | WplInitActivity 不读 title extra；真正写 prefs w.t 的是 EpointShortCutActivity（not exported） |
| `LauncherApps.startShortcut(OA, "签到")`（经无障碍服务） | ❌ `SecurityException: Caller can't access shortcut information` | Android 12+ 要求目标 app 显式授权 shortcut 权限；无障碍服务不再自动豁免（实测 19:04） |
| `getShortcuts()` 枚举 OA 快捷方式 | ❌ 同上，需要 OA 授权 | — |
| `epoint://com.epoint.workplatform.epoint.oa/client/open?router=...` 深链 | ❌ am 无法解析 | scheme 对 action/调用方有限制 |
| 无障碍模拟点击 OA 界面元素 | ✅ 技术上可行（未全量验证） | 需开无障碍服务，不触发 OA 的开发者检测 |
| 拉起 OA 主界面 + 用户手点签到 | ✅ 最简可靠 | 零权限 |

### OA 关键机制（反编译确证）
- **桌面长按签到链路**：ShortcutManager dynamic shortcut「签到」→ EpointShortCutActivity(not exported，写 prefs w.t) → EpointMainActivity.onResume 读 w.t → 内部导航 a0.d() → 打卡 H5 页（ECWebActivity）
- **打卡是 H5**：ECWebActivity 加载服务器下发的 h5:// URL；页面 JS 调原生桥 `oa_device.oneClickAttendance`（OA_DeviceApi）提交考勤
- **开发者检测**：H5 提交前 → OA_DeviceApi.oneClickAttendance → y.i.j.i.q.j() 查 Settings.Secure.development_settings_enabled==1（q.java:304-306）；白名单 m()（developer_ou_list/developer_user_list）可豁免
- **PageRouter**：OA 内部路由框架 com.epoint.pagerouter（/activity/xxx 格式），对外不可直接调用
- **WplProtocolAnalysisActivity**（epoint:// 深链入口，exported）支持 /action/authlogin、/action/autologin、/client/open?router=&entrancetype=、/action/dealjumpresult，router 映射在 IWplSchemeActionServiceProvider 实现（未找到具体实现类，疑似服务器下发配置）

### 结论
**零权限直达打卡页基本不可行**（H5 URL 服务端动态、shortcut 需写 OA 私有数据/需授权、深链受限）。
可选方案收敛为二：
- **A. 无障碍模拟点击**（全自动；正式使用需保持无障碍服务开启；开无障碍 ≠ 开发者模式，不影响 OA 打卡检测）
- **B. 拉起 OA 主界面 + 用户手点签到**（零权限半自动）

### 已完成的验证工程
`CheckinLauncherTest/`（工作区独立目录，Kotlin + AGP 8.2.2，包 com.starry.checkinlauncher）：
- MainActivity + TriggerAccessibilityService（无障碍）
- 已验证：安装成功（需 MIUI 开「USB安装」+ 解锁屏）、无障碍服务可连接、startShortcut 被权限拦截（结论见上）
- 构建命令：`C:\gradle\gradle-8.6\bin\gradle.bat -p <proj> :app:assembleDebug --no-daemon`（在线模式；gradle.properties 需 `android.overridePathCheck=true` 因中文路径）


## 八、OA 定位机制与反作弊（2026-09-06 反编译确证，供反作弊测试/分析）

### 定位来源
- 百度定位 SDK（LocationClient），非系统 LocationManager
- 打卡定位场景 purpose=signin（LocationClientOption.BDLocationPurpose.SignIn）
- 位置服务封装：com.epoint.baidumap.plugin.LocationAction + LocationService

### locType 含义（决定数据来源与可信度）
- 61 = GPS 定位成功（带 speed/satellite/height/status）
- 161 = 网络定位成功（带 operators，基站/WiFi）
- 66 = 离线定位成功
- 失败则 onFailure 不产生位置

### coordinate 坐标系
- "0" → bd09ll（百度墨卡托），"1" → bd09，"其他/空" → gcj02（火星坐标，默认）

### 上报 H5 的字段（jsonObject，LocationAction 第 250-306 行）
time, locType, locType_description, latitude, longitude, coordinate,
radius(精度m), gpsState, countryCode, country, province, cityCode, city,
district, street, streetNumber, address, adCode, userIndoorState, direction,
location_describe, poi(POI名;分隔串), speed, satellite, height, status,
operators, describe, **mockProbability**

### 反作弊字段与判定
- **mockProbability** = BDLocation.getMockGnssProbability()（百度 SDK 模拟GNSS概率 0~100），每次定位都上报
- **gpsState** 由 radius 推导：≤100m→2；100~500→1；>500→0
- **locType** 区分 GPS/网络/离线，网络定位（161）本身可信度低于 GPS
- 服务器综合 mockProbability + gpsState + locType + province/city/district/address 判断是否真实

### 附加反作弊：虚拟定位 App 名单
- assets/virtual_positioning_apps.json 内置 17 个常见模拟定位应用包名：
  com.templa.mockloc(虚拟定位助手)、com.txy.anywhere(天下游)、io.xudwoftencentmm(虚拟定位精灵)、
  com.wifi99.android.locationcheater(位置修改器)、net.anylocation.ultra(快定)、
  com.hz.yumu.gpsman(定位王)、com.fakegps.mock(GPS位置伪造) 等
- 机制推测：检测这些包是否安装（消费代码混淆/H5 层），装了可能拦截或标记

### 对"位置模拟不被发现"的技术含义（反作弊测试视角）
想测试 OA 反作弊是否有效，必须同时解决：
1. 百度 SDK 的 getMockGnssProbability() —— 模拟器/开发者选项模拟位置时该值会升高（SDK 检测 mock location provider）
2. 系统"允许模拟位置"开发者选项本身（若开着，Android 的 isFromMockProvider 相关特征）
3. 虚拟定位 App 名单（不能装知名模拟定位 app）
4. 网络定位特征（若用 WiFi 定位伪造地点，locType=161 且 address 不符易暴露）
结论：OA 反作弊主要依赖百度 SDK 的 mock 概率上报 + 名单 + locType/地址一致性，属多层，非单点。
（说明：此情报仅用于技术理解与反作弊有效性验证）

## 九、开发进度（2026-09-06 晚，半自动版已完成并真机验证）

### 已完成
- CheckinLauncherTest/ 工程（Kotlin + AGP 8.2.2，包 com.starry.checkinlauncher，应用名"打卡助手"）
- 核心：CheckRuleEvaluator（工作日/时段/500m Haversine 判定）、ConfigRepository（地点/时段/工作日/自动配置持久化）、LocationHelper（LocationManager 定位）、OaLauncher（拉起 OA 主界面）、AutoScheduler+AutoCheckWorker（WorkManager 周期自动触发）
- UI：MainActivity（检查按钮/自动开关/存当前位置）、SettingsActivity（地点管理/时段编辑/工作日勾选）
- 真机验证（Xiaomi 15 Ultra）：
  - 定位存地点 ✓（28.076, 113.026）
  - 工作日拦截 ✓（周日被拒，改配置后放行）
  - 三重通过 → 拉起 OA ✓（前台切到 com.epoint.workplatform.epoint.oa）
- 正式默认参数（用户定）：时段 07:00-09:00 + 18:00-20:00；工作日 周一~五；自动触发限频 1 小时一次（仅自动，手动不限）

### 待办/后续
- [ ] 自动触发开关的真机验证（WorkManager 周期是否正常触发）
- [ ] 无障碍全自动点击签到（增强，TriggerAccessibilityService 已留骨架）
- [ ] 节假日/调休口径（接 OA 工作日接口 _isWorkingDay）
- [ ] 发布：应用名/图标/签名正式化
- [ ] 集成决策（并入工具集 as 开发者功能？）

## 十、界面美化 + 地点管理增强（2026-09-06 晚续）

### 已完成
- UI 全面现代化：Material 3 主题（主色 #2563EB）、卡片式分区、圆角按钮、ExtendedFAB、MaterialTimePicker、OutlinedBox 表单
  - MainActivity：结果状态卡 + 配置摘要卡 + 检查按钮 + 自动触发开关卡 + 设置入口
  - SettingsActivity：地点列表（点击设生效/删除确认框）+ 时段 TimePicker + 工作日胶囊多选
  - AddPlaceActivity（新增独立页）：「获取当前位置」自动填 GPS 坐标 + 手动填写表单（名称/纬经/半径）
- 修复：工作日 Chip 文字截断 → 改用自绘 TextView 胶囊（bg_workday_selected/unselected）
- 真机验证全通过：主界面/设置页/新增页视觉正常；获取当前位置→保存→列表更新→删除 全流程 OK

### 已配置的打卡地点（用户真实工作地）
- 长沙市公共资源交易中心：纬度 28.234948，经度 112.952045，半径 500m
- 湖南省公共资源交易中心：纬度 28.087199，经度 113.042948，半径 500m
  （当前生效：湖南省公共资源交易中心）

### 技术备注
- adb 限制：input text 不支持中文（HyperOS NPE）、小数点被 numberDecimal 键盘吞、--repeat keyevent 会误跳拨号器
- 解决方案：给 AddPlaceActivity 加 Intent extras 预填（name/lat/lng/radius/auto_save），
  am start --es name "中文" 可正常传中文 → 用于脚本化精确录入
- ⚠ AddPlaceActivity 临时 exported=true（便于调试），正式发布需改回 false

### 待办
- [ ] AddPlaceActivity 恢复 not exported（发布前）
- [ ] 应用图标/正式应用名/签名
- [ ] 无障碍全自动点签到（可选增强）

## 十一、后台自动触发：ProximityAlert 方案（2026-09-06 晚终版）

### 需求演进（用户澄清）
1. 早先想做 Google Geofence 后台自动（开车路过打卡点自动拉 OA）
2. 实测 Google Geofence 在设备上不可用：ApiException 1000 (GEOFENCE_NOT_AVAILABLE)
   —— 根因：无 Google 账号 + 政务网连不上 Google（ping www.google.com 100% 丢包）
3. 用户揭示：小米手机管家「自动任务」已能实现"到达地点→开应用"（其「上班打卡」任务：
   到达湖南省公共资源交易中心 + 07:30-09:00 + 法定工作日 → 打开新点移动办公），运行正常
4. 用户自研理由：手机管家自定义功能不够丰富（多地点/限频/精细距离/后续增强）
5. 最终选型：**LocationManager.addProximityAlert()**（系统级接近提醒，无 Google 依赖）

### ProximityAlert 实现（已真机验证注册成功）
- ProximityAlertManager：为所有配置地点注册 addProximityAlert（半径=配置radiusMeters，expiration=-1 永不过期）
- PendingIntent 必须 FLAG_MUTABLE（addProximityAlert 要求，系统要填充 KEY_PROXIMITY_ENTERING）
- ProximityReceiver：收 KEY_PROXIMITY_ENTERING=true → 查自动开关/限频1h/工作日/时段 → 满足拉 OA
- 触发语义：ENTER 进入即触发（无停留延迟，抓开车路过）；限频 1h 防同一圈反复
- 后台定位权限：ACCESS_BACKGROUND_LOCATION（Android 10+，manifest + 运行时"始终允许"）
- 小米自动任务同源原理：系统 MetokNLP + 高通位置服务，非 Google 云

### 验证状态
- ✅ ProximityAlert 注册成功（长沙/湖南省交易中心各 500m）
- ⏳ 真实"进圈→拉起OA"链路待工作日实测（周日非工作日拦截属正常）
  实测方法：工作日 07:00-09:00 或 18:00-20:00 开车/到达交易中心附近，观察 OA 是否自动拉起
- 注意：ProximityAlert 触发依赖系统定位更新事件（静止不更新则不评估）——真实移动场景可靠

### 已废弃方案
- Google Geofence（GEOFENCE_NOT_AVAILABLE 1000）→ 删除 GeofenceManager/GeofenceReceiver
- WorkManager 周期轮询（后台受限+耗电）→ 删除 AutoScheduler/AutoCheckWorker
- Fused Location 保留用于前台取位（LocationHelper.getLastLocation，主动触发一次）

### 当前文件结构（app/src/main/java/com/starry/checkinlauncher/）
MainActivity / SettingsActivity / AddPlaceActivity（收尾已关 exported）
CheckRuleEvaluator（三重判断）/ ConfigRepository / LocationHelper（Fused）
OaLauncher / ProximityAlertManager / ProximityReceiver / TriggerAccessibilityService（无障碍预留）

## 十二、定位卡死修复与前台机制澄清（2026-09-06 深夜）

### 定位 bug 修复（详见 tools/打卡助手.md）
1. 主线程 runBlocking 等 Fused 回调 = 死锁 → 改 lifecycleScope.launch + withContext(Dispatchers.IO)
2. Fused getCurrentLocation 室内可能长期不返回 → withTimeoutOrNull(10s) 超时
3. 语义区分：点击检查=主动定位 getFreshLocation(HIGH_ACCURACY,10s超时)；后台 ProximityReceiver=缓存优先 getLastLocation
4. 点击反馈：定位中状态卡+Toast"定位成功:坐标"+失败明确提示

### 前台定位机制（用户确认当前设计已够）
- app 前台不点按钮不会主动查（无前台轮询）
- 但 ProximityAlert 系统级监测覆盖前后台：进圈自动拉OA，与app是否打开无关
- 人静止在圈内时系统位置不更新→ProximityAlert不评估→手动点按钮兜底（用户已接受）
- 用户明确不再加前台定时自查（省电优先）

### 后台可靠性结论（用户"先这样"收尾）
- 机制：ProximityAlert 被动监测，依赖系统位置更新事件；移动进圈可靠，静止不更新不触发
- 手机管家自动任务（同原理）用户也未实测，本设备无实测数据
- 待用户工作日实测：07:00-09:00/18:00-20:00 到达交易中心附近看 OA 是否自动拉起
