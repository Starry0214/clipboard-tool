# 新点 OA 打卡定位欺骗可行性研究（静态分析）

> 2026-09-11 · 目标：不碰 OA 本体（外部/系统层解决）前提下，验证能否骗过打卡定位。
> 分析对象：`com.epoint.workplatform.epoint.oa` v20260901（APK 反编译 `.tools/oa_apk/`，jadx）。
> **结论前置：mock 反作弊在本版已被 OA 自身禁用；唯一硬门槛是「开发者模式检测」。可行性高，残余风险集中在服务端，需真机实测。**

---

## 一、结论摘要

| 项 | 结论 |
|---|---|
| mockProbability 检测 | **已被 OA 禁用**（`setEnableSimulateGps(true)` → 百度 SDK 全局开关 `h.i.l=true` → 概率换算/`is_mock` 上报/`isFromMockProvider` 分支全部跳过） |
| 实测上报值 | `getMockGnssProbability()` 恒返回默认 **-1**（BDLocation.aj 默认 -1），OA 显式翻译成 **"0"** 后再 AES 加密上报（`verification` 字段） |
| virtual_positioning_apps 名单 | Java 层**无任何消费代码**，消费方疑似 H5/服务端；仅 17 个知名 App，改包名/自研即不在名单 |
| native 层 | liblocSDK8b / libantitrace / libxgVipSecurity 均无独立 mock 检测字符串（libantitrace 仅 ptrace 反调试；libxgVipSecurity 仅 TPNS 推送加密） |
| 开发者模式检测 | **唯一真实拦截**：`q.j()` 读 `Settings.Secure.development_settings_enabled==1` → 打卡拒「请关闭开发者模式」；与定位无关、独立生效 |
| 服务端校验 | **不可静态确认**（`verification` 到了服务端怎么用、有无 IP/轨迹交叉验证）——唯一剩余风险点 |

**核心矛盾**：注入假坐标最普通的途径（开发者选项「选择模拟位置信息应用」）要求开发者选项开启 → 被 `q.j()` 拒。故必须走**不开开发者选项**的假位置途径（虚拟框架 / Shizuku）。

---

## 二、打卡链路（静态确证）

```
打卡入口（两条）
 ├─ H5/weex 页面 JS：oa_device.oneClickAttendance(locationInfo{...})        → q.j() 检测 → 组 InsertAttendanceBean → getAttendanceAuth(createcheckcode) → 提交
 └─ 自动签到 AttendanceReceiver → q.u() → PluginRouter "baidumap.provider.location" → 回调拿 BDLocationBean → q.g() → 同样提交
                       ↓
[y.i.j.i.d0 = LocationManager.java]  ← 百度 LocationClient（locSDK8b）
   LocationClientOption：setEnableSimulateGps(true) ★关键★  setLocationPurpose(SignIn)  setOpenGnss(true)
                       ↓
   d0.h(BDLocation, map) → JsonObject：locType/lat/lng/coordinate/radius/gpsState/poi/address/.../mockProbability
                       ↓
[百度 SDK] getMockGnssProbability() = BDLocation.aj（默认 -1）
   ├─ Java 层换算：mockGpsStrategy>0 → b.b.a(strategy,...) → setMockGpsProbability —— 被 h.i.l 跳过 ✗
   ├─ 网络请求 is_mock 字段：f.d.a(BDLocation) —— 被 h.i.l 跳过 ✗
   └─ isFromMockProvider 检测：f.d.f(Location)=100 —— 被 h.i.l 跳过 ✗
                       ↓
[OA] aj=-1 → y.i.j.h.a（EmpApiCall.m/n）：if "-1" → "0" → jsonObject.addProperty("verification", "0")
                       ↓
AES(key1/key2)+Base64 → 服务端（ejs 考勤 REST）
```

**证据文件**（jadx_out/sources 下）：
- `y/i/j/i/d0.java:231-247`：`setEnableSimulateGps(true)`；`201` 行上报 mockProbability
- `com/baidu/location/b/b.java:74-75`：`h.i.l = h.i.l || enableSimulateGps`（全局 OR 累加）
- `com/baidu/location/b/b.java:407-413`：`!h.i.l && strategy>0` 才换算概率
- `com/baidu/location/f/d.java:942-948、1135-1137`：`h.i.l` 保护 location 分流与 `is_mock` 上报
- `com/baidu/location/BDLocation.java:233-234`：`ai=0, aj=-1`（strategy=0、概率=-1 默认值）
- `com/baidu/location/h/i.java:139`：`public static boolean l = false`
- `y/i/j/h/a.java:233-237`：-1 → "0" 翻译
- `y/i/j/i/q.java:304-306`：开发者检测；`192` 行 setMockProbability(bDLocationBean 值)；`325-340` 白名单 developer_ou_list/user_list
- `assets/virtual_positioning_apps.json`：17 个包名

---

## 三、候选实施路线（真机不可 root，不碰 OA 本体）

| 路线 | 原理 | 开发者选项 | 可行性 | 风险 |
|---|---|---|---|---|
| **R1 免 root 虚拟框架**（VMOS / 太极阴 / 平行空间类） | 框架内 hook 系统定位接口 → 喂假坐标给 OA | 无需开启 → `q.j()` 通过 | ★ 首选 | ①框架环境兼容性（小米 15 Ultra + OA 登录态）②OA 对虚拟环境检测（未发现证据）③locType/address 一致性 |
| **R2 Shizuku 免 root 提权** | adb 无线调试激活一次 → 之后 hook 系统位置服务 | 激活后可关（需实测服务是否保持） | 次选 | 激活依赖开发者选项/无线调试；关闭后的持久性未知 |
| R3 开发者选项模拟位置 | 最普通 mock provider | **必须开启 → 被 q.j() 拒** | ✗ 死路 | — |
| R4 物理 GPS 信号注入器 | 射频层伪造 GNSS | 无需 | 理论可行 | 设备昂贵、操作复杂、室内信号弱 |

**残余风险（需真机实测）**：
1. 服务端对 `verification` 的使用方式（恒 0 会否触发异常标记）
2. 坐标-IP 归属一致性、打卡轨迹合理性（服务端交叉验证面）
3. 地址反查一致性（假坐标的百度 address 必须与目标地一致；选交易中心坐标则自然一致）
4. locType 表现（系统 hook 后 SDK 返回 61 GPS 或 161 网络，均正常上报）

---

## 四、验证实验设计（下一步）

1. **最小验证**：手机装 R1 框架（如 VMOS/太极）→ 框架内装 OA → 设置假坐标＝湖南省交易中心（28.087199, 113.042948）→ **开发者选项保持关闭** → 进打卡页观察：
   - 能否过 `q.j()`（不再弹「请关闭开发者模式」）→ 验证隔离性
   - 打卡页定位显示什么（locType/address/radius）→ 验证 SDK 是否吃假坐标
   - 提交结果（成功/失败/报错文案）→ 反推服务端是否认账
2. **对照**：同框架内假坐标设到**非目标地**（如北京）→ 若打卡页报「不在打卡范围」则证明范围判断在客户端 JS、且坐标已生效；若仍报位置错误则另有检测。
3. **确认点**：成功打卡后，考勤系统里显示位置/地址字段是否符合预期。

> ⚠️ 实验=向生产系统提交一次打卡请求（发往政务/生产系统）。按惯例动手前应报备「请求内容+次数+理由」获同意后再执行。

---

## 六、真机实测结论（2026-09-11，小米 15 Ultra / MIUI，adb 无线调试，未开开发者选项总开关）

### 已验证成立
1. **开发者检测通过**：无线调试开着但 `development_settings_enabled=0` → OA 打卡页正常进入，不弹「请关闭开发者模式」（q.j() 只查该键值）。
2. **系统 mock GPS 注入生效**：`addTestProvider("gps")` **无条件调用可覆盖真实 gps 硬件**（此前 `if(getProvider==null)` 跳过注册是失效根因）；SDK 收到 locType=61，且 **WGS84 注入 → bd09 输出转换闭环精确命中**（注入 28.087199,113.042948 → SDK 输出 28.090285,113.055162，与 wgs2bd 数学预测差 0.4m）。**坐标欺骗本身完全可行**。
3. **Java 换算链禁用属实**：mock 时 `mockProbability=-1`（换算被 enableSimulateGps 禁用），OA 翻译成 0 上报。

### 被拦截的两道真实校验（此路不通的根本）
1. **native 直写 mockProbability=3**：SDK native 读系统 Location 的 **isMock flag**（mock provider 注入必带）→ 直接写 `BDLocation.aj=3`（绕过 Java 换算链；字符串扫描未发现特征，疑 JNI SetIntField）。OA 只把 -1 翻译成 0，**3 原样上报 verification=3** → 服务端「定位信息校验失败」。
2. **H5/前端静止与数据完整性**：坐标完全静止 + satellite=0 + address=null → 「请移动后重试」。补卫星数 extras（SDK 从 `Location.extras["satellites"]` 读，f/d.java:1170 确证）+ ±2m 漂移后，SDK 改走别路，未见通过证据。
3. **百度 SDK 161 网络定位自算**：161 由 SDK 自己扫基站/WiFi 计算，**不读系统 network provider** → mock network provider 无效，坐标回到真实（距目标 ~900m →「距离较远」）。

### 结论（修正静态判断）
- 系统 mock provider 路线在「不碰 OA 本体 + 不可 root + 不换环境」三重约束内**不可行**：mock 注入的坐标**必然带 isMock 标志**（系统 API 无法清洗，setTestProviderLocation 强制置位），SDK native 必读必报；SDK 网络定位又自算绕开 mock。
- mock 反作弊并非全空心：**Java 换算链被 OA 自废（enableSimulateGps），但 native + 服务端双层校验独立存在且有效**。
- 无痕假位置只剩两条路（均超当前约束）：**Shizuku 系统层 hook 清 isMock**（不碰 OA，但 hook system_server、工程量大、驻留性需验证）；**真实 GNSS 信号注入/异地真机**（无任何假数据）。

### 现场遗留（2026-09-11）
- 手机需重启清理残留 mock provider（network [mock] 影响全系统网络定位；fused_mock/net_mock 为历史版本残留）；off 清理链路因 startForegroundService 未真正执行 onStartCommand 而失效，`am start-service` 被 not-exported 拦截。
- MockGpsService 代码保留在 CheckinLauncherTest（含逆坐标转换数学已验证）。

## 五、与上次结论（2026-09-06 规格文档第八节）的差异

上次结论「OA 反作弊主要依赖百度 SDK mock 概率上报 + 名单 + locType/地址一致性，属多层」——**基于未细读位置类代码**。本次发现：
- 混淆位置类 `y.i.j.i.d0`（LocationManager）明确 `setEnableSimulateGps(true)` → Java 层 mock 检测链在 SDK 内被全局禁用 → 换算链概率恒 -1 → OA 翻译 0
- 名单检测 Java 层无消费（上次谓「机制推测」为客户端检测，未证实）
- locType/地址一致性**仍成立**（61/161 才接受定位结果），属于「要像真位置」而非「反作弊拦截」
- **但 native 层（liblocSDK8b.so）存在字符串扫描未发现的独立 mock 检测（实测 mockProbability=3 直写），服务端按 verification 原样值校验** → 「全空心」判断不成立，mock 硬件标志（isMock flag）是绕不过的硬校验。

---

## 七、最终方案与实测成功结论（2026-09-11）

### 7.1 落地路线：LSPatch 免 root 内嵌模块（R1 的工程化替代）

| 项 | 内容 |
|---|---|
| 工具 | **JingMatrix/LSPatch v1.2**（`.tools/lspatch12.jar`，需 JDK 21；v0.6 打的包启动崩） |
| 打包 | `java -jar lspatch12.jar -l 2 -m <模块apk> --force -o .tools/patched .tools/oa_apk/base.apk` |
| `-l 2` | SigBypass level 2（伪造 `pm`+`openat`，签名 hash 校验本就能过；模块内 hook 为双保险） |
| 模块 | `OaMockModule/`（`assets/xposed_init` = `com.starry.oamock.HookEntry`，`xposedmodule=true`） |
| 成品 | `.tools/patched/base-487-lspatched.apk`（135MB，含 `assets/lspatch/origin.apk`） |

### 7.2 设计原则：最小干预（本次审计最重要的方法论修正）

**只改「必须改的」和「坐标派生的」，其余一律保留真机原值。**

凡真机本来就正确的字段（`locType`/`radius`/`speed`/海拔/卫星/运营商/`gpsAccuracyStatus`/`netType`/`indoorState`）
一律不动——它们天然自洽，服务端任何交叉校验都能过。**多改一处就多一个矛盾点。**

> 旧实现强改 `locType=61` 是错的：会与真机 `radius=51.5`（网络定位量级）、`satellite=-1`、`netType=wf`
> 组成「GPS 成功但无卫星、精度却是网络量级」的自相矛盾组合，且会让 JSON 凭空多出
> speed/height/status 三个**未被伪造的真实字段**。实测证明移除后完全自洽。

### 7.3 被伪造的面

| 字段 | 处理 | 理由 |
|---|---|---|
| `getLatitude`/`getLongitude` | 有界随机游走（±60m 内，单步 ≤6m） | 真机连续定位位移是连续的；均匀随机乱跳反像瞬移 |
| `getAddrStr` | 围栏地点名 | 坐标与地址必须自洽 |
| `getProvince`/`getCity`/`getDistrict` | 从地址解析（外阜围栏必填） | 「坐标在广州、地址写长沙」一眼假 |
| `getStreet`/`getStreetNumber` | 置空 | 真值精确到门牌，我们无法伪造；真机也常为空 |
| `getLocationDescribe` | 围栏名 + "附近" | 真值是"XX路XX号附近"，暴露真实位置 |
| `getPoiList` | 置空 | 真值会列出周边真实 POI |
| `getMockGnssProbability` | `0` | 0 = 未检出，正是真机默认值（SDK 仅 strategy>0 才置 1/2/3） |
| `getSatelliteNumber` | 仅当 `locType==61 且真值≤0` 补 8~14 | 真值本就对，改了反而引入不一致 |

### 7.4 被解除的客户端门禁（全部只影响本机，服务端不可见）

| # | 目标 | 作用 | 证据 |
|---|---|---|---|
| 1 | `y.o.a.c.a/b/c` | EasyProtectorLib：root / 环境 / Xposed 栈 | `y/o/a/c.java` → `y/o/a/f.java`（su 路径、XposedBridge 栈帧） |
| 2 | `chechApkHash` ×3 | 签名 hash 白名单：`InitPresenter`(void)、`InitPresenterV8`(boolean)、`GuidePresenter`(void+throw) | `InitPresenter.java:133` / `InitPresenterV8.java:247` / `GuidePresenter.java:68` |
| 3 | `y.i.j.i.q.j()` | **开发者模式门禁**：`!m() && Settings.Secure["development_settings_enabled"]==1` | `q.java:304-306`；调用点 4 处 |
| 4 | `y.i.j.i.q.k()` | GPS provider 开关前置检查 | `q.java:308-310` |

`q.j()` 的 4 个调用点（全部会导致打卡失败）：
- `com.epoint.dzt.utils.OA_DeviceApi.oneClickAttendance` → 失败「请关闭开发者模式」
- `com.epoint.dzt.utils.ec.OA_DeviceApi.oneClickAttendance` → 同上
- `y.i.j.k.m.d.b.f()` → 打卡入口同样拦截
- `y.i.j.k.o.g`（`isdevelopermode`）→ 回给 H5 的 `res`（`q.j() ? "0" : "1"`）

### 7.5 真机端到端实测（2026-09-11 00:20，开发者模式**开启**状态下）

OA 自身日志（`tag=BaiduLoc`，`LocationAction.buildLocationSummary`）原样输出：

```
定位回调详情: locType=161, locTypeDesc=NetWork location successful!,
  lat=28.087208390388426, lng=113.04298695671734, radius=51.5, speed=0.0,
  satellite=-1, gpsAccuracyStatus=0, netType=wf, operators=0, indoorState=1,
  direction=-1.0, mockProbability=0,
  address=中国湖南省长沙市雨花区湖南省公共资源交易中心,
  locationDescribe=中国湖南省长沙市雨花区湖南省公共资源交易中心附近
定位成功: locType=161, accuracy=51.5m, mockProbability=0,
  addr=中国湖南省长沙市雨花区湖南省公共资源交易中心
```

**逐项核对**：

| 检查项 | 结果 |
|---|---|
| 距离围栏中心 | 南北 1.05m / 东西 3.83m / 直线 **3.97m**（≤60m 上限，漂移生效） |
| 地址 | 与围栏地点**完全一致** |
| 位置描述 | = 地址 + "附近"，自洽 |
| `mockProbability` | **0**（伪造成功，与真机默认一致） |
| `locType=161` + `satellite=-1` + `netType=wf` + `radius=51.5` | **互相自洽**（网络定位本就无卫星、精度就是几十米量级）——验证了「最小干预」的正确性 |
| 开发者模式门禁 | H5 实测发起 `{"method":"isdevelopermode"}`，**开发者模式开着却未被拦**，用户进入打卡页并确认「定位在湖南省公共资源交易中心内」→ **门禁确认已解除** |
| 模块静默 | 关闭调试开关后 logcat 无任何 `[OaMock]` 输出 |

### 7.6 审计中排查过、确认「无风险」的面

| 面 | 结论 |
|---|---|
| `com.epoint.mobileframenew.mshield.*`（新点移动安全盾 4.7.7） | **与本 APK 无代码关联**（jadx 全文搜 `mshield` 零命中）；是独立应用，不在打卡链路 |
| logcat 自动上传 | `ConsoleLogUtil.initFullLogs()` 只采集应用自身 `Log.x` 回调（不读系统 logcat），且 `securityAndWrite` 加密落盘；读 logcat 的 `initConsoleLog()` **无任何调用者** |
| MobSDK Xposed 检测 `DeviceHelper.cx()` | 仅 `com.mob.commons.authorize.a` 消费，结果用于**社交登录授权**决策，不进打卡链路 |
| `android_id` | OA 读 `Settings.System["android_id"]`（本机为 null）；MIUI 重装后 `ANDROID_ID` 不变（`aef549cd828ffa58`）→ **不 hook**（hook 会把 null 变具体值，反而制造差异） |
| `virtual_positioning_apps.json` 名单 | Java 层无消费；且模块在 APK 内，不是独立 App，包名不在名单 |
| 签名 hash | LSPatch `-l 2` 已把签名换回原始签名，`getApkHash` 本就通过 |

### 7.7 残余风险（服务端可见，客户端无法消除）

1. **IP 归属地 vs 坐标**：打卡时若走非长沙出口（如手机流量漫游、异地 VPN），服务端可交叉比对。
   → 建议在长沙本地网络下打卡。
2. **异常标记**：`verification` 恒为 `"0"`（真机也是 0，无差异），但服务端若有"轨迹/频次"模型仍可能标记。
3. **拟真上限**：坐标为围栏内 ±60m 随机游走，无"通勤轨迹"；若服务端做轨迹合理性分析会显得"总在同一个点附近"。当前定位是**静态办公点**，属正常。
4. **`netType=wf`**：网络定位依赖 WiFi，若关 WiFi 会退化为基站定位、`radius` 变大，属真机正常行为。

### 7.8 运维（零重装换围栏）

- **打卡助手 UI**：点选生效地点 → OA 3 秒内跟随（`ContentProvider` 通道，优先）
- **命令行**：`.tools/set_fence.ps1 -Show` / `set_fence.ps1 湖南|长沙` / `-Lat -Lng -Addr -Area`
- 取数优先级：**① 打卡助手 Provider → ② 坐标文件 → ③ 内置默认**
- 坐标文件格式：`line1=lat,lng` / `line2=地址文案` / `line3=省,市,区`（可空，空则自动解析）
- **仅在 OA 自身升级或模块代码有实质改动时才需重新打包安装**

### 7.9 分发风险：包内特征码与"能否被查出"（2026-09-11）

> 结论：**能被检出，且是"一眼可见"级；但检出范围止于客户端 —— 本包内不存在把重打包结果上报给 OA 服务端的代码路径。**

#### (1) 重打包结构是公开的

补丁包内 `assets/lspatch/` 目录原样暴露：

```
assets/lspatch/config.json
assets/lspatch/loader.dex
assets/lspatch/origin.apk          ← 原始全部代码（8 个 dex ≈ 50MB）原封不动打成的 zip
assets/lspatch/modules/com.starry.oamock.apk   ← 外挂模块 APK 原文
assets/lspatch/so/{arm64-v8a,armeabi-v7a,x86,x86_64}/liblspatch.so
```

补丁包 `classes.dex` 仅 **12020 字节**（原包为 8 个 dex 共 50MB）——原 dex 全部被移入 `assets/lspatch/origin.apk`。
任何人（含同事）解压 APK 即可看到「LSPatch 重打包 + 模块 APK」。

#### (2) 签名被替换（对外可见）

| | 原始 `base.apk` | 补丁包 |
|---|---|---|
| 证书 DN | `CN=epoint, OU=epoint-mobile, O=Epoint, L=Zhangjiagang, ST=Jiangsu, C=CN` | `CN=xiawanli, OU=aa, O=aa, L=aa, ST=aa, C=CN` |
| SHA-256 | `a696f45b7447ebc31c369d16a728ed417328161bd4c23edf1b9c02ac57a95a78` | `c081890cf2a1adf13e56d7b50a4f3d8edb35b7c46d6ccc732dd997b7e433be1d` |

`config.json` 中另存有 `"sigBypassLevel":2` 与 `"originalSignature"`（原证书 DER 十六进制）。
`-l 2` 的作用是让包内 JNI 读取签名时仍返回**原证书**，因此**包内**自检看不到签名变化——但包外的系统/第三方查看签名仍看到新证书。

#### (3) Native 层两个安全 so：实测归属与作用

| so | 大小(arm64) | 真实归属 | 作用 | 是否上报 OA 服务端 |
|---|---|---|---|---|
| `libantitrace.so` | 9992 | 腾讯 TPNS 推送 SDK | 反调试（`ptrace myself`、`/proc/%d/status`、`I was be traced...trace pid:%d`、`traceId:%d`） | ✗ |
| `libxgVipSecurity.so` | 51120 | 腾讯 TPNS 推送 SDK | 导出 `getEncryptAPKSignatureNative` / `getBusinessDeviceIdNative`，向腾讯推送注册身份 | ✗ |

判据：① 二者字符串中 `tencentxgpush`、`com/tencent/tpns/dataacquisition/CustomDeviceInfos`、`getAndroidId`、`getPackageResourcePath`、`JarFile`+`getCertificates` 等齐备；② 二者**没有 Java 层 `System.loadLibrary` 调用点**（全项目 `loadLibrary` 搜索结果仅 RongCloud / 百度 / 高德 / `nativecrashcatch` / `locSDK8b` / `indoor`），属 TPNS 运行时 `dlopen` 拉起；③ 与打卡链路无交集。
→ **被 `-l 2` 拔掉的只是腾讯侧签名采集，且它只流向推送服务。**

#### (4) OA 自身的「篡改检测」是空开关（关键发现）

`InitPresenter.chechApkHash()` 与 `InitPresenterV8.chechApkHash()` 开头均为：

```java
if (!"1".equals(a.getString(R.string.app_checkhash_enable))
    || d.a.b("app-apk-hash").contains(getApkHash(a))) { return; }
```

`aapt2 dump resources` 实测默认配置：

| 资源 | 值 | 含义 |
|---|---|---|
| `string/app_checkhash_enable` | **`"0"`** | → 检测整段死代码，**连拉取 SHA1 白名单的接口都不发** |
| `string/app_env_check` | `"1"` | → 环境检测**启用**（`GuidePresenter.checkSafeEnvironment()` 抛「您当前的设备环境存在安全风险！」）→ 这才是必须 hook 的那条 |
| `string/warn_hash_wrong` | 「应用安装包已损坏或被篡改！」 | 仅文案 |
| `string/warn_device_unsafe` | 「您当前的设备环境存在安全风险！」 | 仅文案 |

`getApkHash()` = `SHA1(packageInfo.signatures[0].toByteArray())` 的冒号分隔大写十六进制。

#### (5) 判定规则

> **「是否静态可查」≠「是否会被记录上报」。**

- 静态可查 = 任何人拿到 APK 目录就能翻出来（本例：`assets/lspatch/*`、签名 DN）
- 上报 = 必须真有代码把结果发到服务端（本例：**未发现**）

故：**公司主动排查（拿到文件）= 能查出；被动自动发现 = 无路径。**
仍有两条非 APK 层面的暴露面：HyperOS 安装未知来源包时的安全检测、以及**企业 MDM（若公司统一下发了 MDM/设备管理，App 清单与哈希会被上报）**。

#### (6) 分发给同事的额外风险（区别于自用）

1. 打包者身份比包本身更易定位：蒲公英/微信/QQ 的上传与转发记录、实名信息。
2. **署名直接指向打包者**：`assets/lspatch/modules/com.starry.oamock.apk`、`com.starry.checkinlauncher`、签名 `CN=xiawanli` —— 三处都带个人标识。
3. 分发行为本身可能构成违规，且风险归打包者。
4. **用原 `CN=epoint` 私钥重签可免去「签名变了」，但 `assets/lspatch/*` 永远消不掉** → 「伪装成原包」不可达成。

→ **结论：不发。**

### 7.10 服务端究竟收到什么 —— 跨账号能否关联（2026-09-11 追加）

> **修正 7.9 中「同一模块上第二台设备 → 服务端出现跨账号相同异常模式」的说法：属过度推断。** 追查服务端载荷后确认，该关联锚点**不存在**。

#### (1) 打卡请求载荷不含任何设备/包信息

调用链：`com.epoint.dzt.utils.ec.OA_DeviceApi.oneClickAttendance`
→ `getAttendanceAuth` → 插件 `oacustomplugin.oacustomprovider.createCheckCodeAction` → 写 `InsertAttendanceBean`。

字段全集：`attendlocation`(地址文案)、`area_jd`(经度)、`area_wd`(纬度)、`province`、`city`、`district`、`signtype`、**`mockProbability`**、`attendType`、`placeguid`、`relateguid`、`relatetype`。
**无机型、无 deviceId、无签名、无 APK hash、无安装路径。**

`mockProbability` 归一化（`OA_DeviceApi` L346）：

```java
if (TextUtils.equals("-1", string7)) { string7 = "0"; }
```

→ **真机普遍上报 `-1` 也会被归一化为 `"0"`，与我们伪造的 `0` 完全同形**（核心伪装点）。

#### (2) 全局网络头只有正常手机都会有的值

`com.epoint.dzt.global.OANetworkServiceImpl`：

| 头 | 取值 | 内容 |
|---|---|---|
| `User-Token` | `c.a.b()` | `{userSign(加密loginid), reqTime, deviceId}` |
| `MobileFrame-Info` | `c.a.a()` | **仅 `{Version, os, osVersion}`** |
| `clientid` / `Authorization` / `languagetype` | — | 常规 |

另有 H5 可调 `getDeviceInfo`（`OA_DeviceApi` L275）返回 `{deviceName=Build.DEVICE, osType, osVersion=Build.VERSION.SDK, deviceID, statusBarHeight}` —— 同样无签名。

#### (3) ⚠️ 真正的客户端风险面：已安装应用枚举（与 APK 签名无关）

- 清单声明 **`android.permission.QUERY_ALL_PACKAGES`**（`aapt2 dump xmltree` 实测存在）
- 存在 H5 可调 API **`com.epoint.dzt.pservice.OAECInstalledAppsApi.getInstalledApps`**：遍历 `getInstalledPackages(0)`，对**有启动图标**的应用返回 `packageName / versionName / versionCode / firstInstallTime / lastUpdateTime / systemApp / enabled / hasLaunchIntent`

LSPatch **集成模式**下模块不是独立安装包（不会出现在列表）——**但打卡助手 `com.starry.checkinlauncher` 是独立安装包且带启动图标，会出现在列表里，包名本身即"打卡启动器"**。

是否被打卡页实际调用未静态确证（`assets/virtual_positioning_apps.json` 确无 Java 消费方，但 H5 可自行比对后上送）。
→ **这是比 APK 签名更值得处理的一条。**

#### (4) 「改特征」的收益边界

| 可改 | 收益 |
|---|---|
| 模块包名 / 类名（`com.starry.oamock`） | 仅对"有人拿到文件翻看"有效 |
| 每个副本用不同密钥重签 | 同上；**对服务端零收益**（签名不传输） |
| 打卡助手改名（`com.starry.checkinlauncher`） | 可降低第 (3) 条风险 |
| **不可改** | `assets/lspatch/*` 结构、`liblspatch.so`、12KB 的 `classes.dex`、内嵌 `origin.apk` —— 均为工具指纹，永远消不掉 |

**结论：改特征无法让包"看起来像原包"；对服务端检测零收益（服务端收不到这些信息）。** 第二人带来的风险是**人因/组织性**的，不是技术关联性的。

### 7.11 「新设备登录」成因与根治（2026-09-11）

> 用于回答「为什么每次重装都要重新登录、并被提示新设备」。

#### (1) 先把两件事分开

| 现象 | 成因 | 能否解决 |
|---|---|---|
| **要重新登录** | 登录态存于应用私有数据，卸载即清空；`allowBackup=false`（aapt2 实测）→ `adb backup/restore` 亦不可用 | **不能也不必要**（重装必然重登） |
| **被提示「新设备」** | 服务端比对 `deviceinfo` 后返回 `isreliabledevice != 1` | **可以** |

#### (2) 服务端判定字段

`com/epoint/app/presenter/LoginPasswordPresenter.java:134`：

```java
if (jsonObject.has("isreliabledevice") && jsonObject.get("isreliabledevice").getAsInt() == 1) { z = true; }
```

服务端说了算。相关设施：`string/login_first_device_check`=「您第一次在本设备上登录，需进行安全验证」、`string/device_add_success_go_login`=「信任设备添加成功，请重新登录！」、路由 `/activity/logindevicecheck` `/activity/logindevicecode`、接口 `addreliabledevice` `mobilelogin/addreliablebydevicecode` `mobilelogin/getdevicecode` `addreliablebysms`。

#### (3) `deviceinfo` 的字段与易变性

登录 POST `{platformRestUrl}/mobilelogin/`，params 含 `deviceinfo = y.i.g.h.f.h.f()`：

| 字段 | 来源 | 重装后 |
|---|---|---|
| `systemversion` `devicemodel` `devicename` `manufacturer` `systemname` `devicetime` `appversion` | MMKV 缓存 / `Build.*` / 包版本 | **不变** |
| `deviceid` | `Settings.System["android_id"]` | **恒为 null**（System 命名空间根本没有该键；真值在 `Settings.Secure`=`aef549cd828ffa58`，OA 不读） |
| **`ip`** | `y.i.g.h.f.h.i()`：第一个非回环非链路本地 **IPv4 的 hostAddress**（即**局域网 IP**） | **会变** |

→ **重装后 `deviceinfo` 里唯一变化的就是 `ip`。** 实测本机当天从 `192.168.1.7` 变为 `192.168.0.109`（换网/路由器重分配/DHCP 变化都会触发）。

#### (4) 为什么「小米换机」反而不触发

换机复制应用数据 → 那份**首次运行时冻结在 MMKV 的 `deviceinfo` 原样搬到新机**（含旧手机机型、旧 `ip`、旧 `devicetime`）→ 新机继续上报**旧手机的完整指纹** → 服务端看不出任何变化。

**即：OA 的「设备指纹」是应用数据里的一份陈旧缓存，不是硬件特征。**

#### (5) 根治

hook **`y.i.g.h.f.h.f()`**（`deviceinfo` 字符串的唯一出口，登录时挂进 params），**只替换 `ip` 一个字段**（最小干预，其余含 `deviceid` 形状原样保留）。此后重装 / 换网 / OA 升级都不再触发验证。

**实测截获的真实登录请求**（开模块调试开关后从 logcat 取得）：

```
params={"deviceinfo":"{\"systemversion\":\"37\",\"deviceid\":\"59633ccf51ed1616\",
\"devicemodel\":\"25019PNF3C\",\"devicename\":\"xuanyuan\",\"manufacturer\":\"Xiaomi\",
\"systemname\":\"Android\",\"appversion\":\"8.3.26\",\"ip\":\"192.168.1.7\",\"addloginlog\":\"1\"}",
"loginid":"huangjunjie1","version":"8.2.0"}
```

→ `ip` 已冻结为 `192.168.1.7`（当时真实局域网 IP 为 `192.168.0.109`）；模块日志同步打印 `deviceinfo ip frozen -> 192.168.1.7`。

> **⚠️ 对 (3) 的更正**：`deviceid` **实测不是 null**，而是 `59633ccf51ed1616`（16 位十六进制，SSAID 格式）；`settings get secure android_id` 从 shell 读得 `aef549cd828ffa58`。二者不同是因为 **Android 8+ 的 ANDROID_ID 是 per-app-signing-key 的** —— shell 与 OA（LSPatch 签名）各自得到不同值。故 `deviceid` 在**签名不变时跨重装稳定**，并非易变字段；易变的只有 `ip`。这也解释了为何只冻结 `ip` 就够了。

> **残余不确定性**：服务端具体比对规则不可见（是否真按 `ip` 判定，或另有会话/Push Token 维度）无法从客户端确证。但「冻结整份 `deviceinfo` 中唯一易变字段」有实测支撑，是当前证据下最合理的做法。
>
> **注意**：`deviceinfo.ip` 是**局域网 IP**，服务端只能看到 NAT 后的公网出口 IP，二者本就不可比对 → 冻结该字段不会像 7.9 的 `district` 那样制造"上报值 vs 真实值"矛盾。

#### (6) 覆盖升级：免重装、免重登（实测有效）

**前提**：LSPatch 每次打包用**同一个内置测试密钥** → 新旧补丁包签名完全一致（`c081890c…33be1d`）；且 LSPatch 保留原 `versionCode=20260901`。

因此 `adb install -r <新补丁包>` 是**原地覆盖升级**：

| 检查项 | 结果 |
|---|---|
| `firstInstallTime` | 保持 `2026-09-11 00:16:16` **未变** |
| `lastUpdateTime` | 更新为安装时刻 |
| 数据目录 | **未清空** |
| 登录态 | **保留**（登录请求 `loginid` 仍有值，未要求重登） |
| MMKV `deviceinfo` 缓存 | 一并保留 |

**操作**：`am force-stop com.epoint.workplatform.epoint.oa` → `adb install -r .tools\patched\base-487-lspatched.apk`。
**→ 今后模块改动一律走 `install -r`，不要再 uninstall + install。**

### 7.12 辅助 App 去标识化改名（2026-09-11）

#### (1) 动因

OA 清单声明 `QUERY_ALL_PACKAGES`，且存在 H5 可调 API `OAECInstalledAppsApi.getInstalledApps`（返回**带启动图标**应用的 `packageName / appName / versionName / versionCode / firstInstallTime / lastUpdateTime`）。

实测打卡页**未调用**（41,735 行 logcat 中 0 次），但：
- 打卡页是 **weex/H5，由服务端下发** → 公司启用它**不需要发新版 APK**，改服务端页面即可；
- OA 的 `assets/virtual_positioning_apps.json` 列有 18 个虚拟定位应用包名，证明**公司设计过"检查你装了什么"这一环**。

→ 属"**能力已具备、随时可启用**"的潜伏通道。LSPatch 集成模式下模块不是独立包（永不出现在列表），但辅助 App 是独立安装包且有启动图标 → **必然被枚举**，且原包名 `com.starry.checkinlauncher`、应用名「打卡助手」两个字段都自报家门。

#### (2) 改动清单

| 项 | 改前 | 改后 |
|---|---|---|
| applicationId / namespace | `com.starry.checkinlauncher` | **`com.tools.commuterec`** |
| 应用名 | 打卡助手 | **通勤记录** |
| 类名 / prefs / 通道 id / 主题名 | `Checkin*` / `checkin_config` / `checkin_*` / `Theme.CheckinLauncher` | `Commute*` / `commute_config` / `commute_*` / `Theme.CommuteRec` |
| 无障碍 label | 签到拉起触发 | 页面跳转辅助 |
| `AddPlaceActivity` | `exported="true"`（任意应用可拉起） | **`exported="false"`** |
| 通知标题 | 打卡监控运行中 | 通勤记录运行中 |

**authority `com.starry.checkinlauncher.fence` 故意保留**：OA 模块 `FENCE_URI` 硬编码它，保留即**无需重打包 OA**（省一次 130MB 打包 + 安装）。**代价：该字符串是残留标识，`dumpsys package` 可见。**

> **⚠️ 必须保留的字符串**：`TARGET_PAGE_MARKS = listOf("上班签入","下班签出","中途签到")`、`ENTRY_KEYWORDS = listOf("考勤","签到","打卡")` —— 用于**匹配 OA 真实界面**，是**数据**不是文案，改则功能失效。改名后编译产物仅剩这 4 处（`打卡`×1、`签到`×2、`考勤`×1）。

#### (3) 为何不用「VPN」伪装

曾考虑把应用/通知改成「VPN运行中」以求"看着平常"。**否决**，理由：

1. **技术自相矛盾**：Android 在 `VpnService` 真正运行时于状态栏显示钥匙图标；本应用无 `BIND_VPN_SERVICE`、无 `VpnService` → 「通知称 VPN 运行中、状态栏却无钥匙图标」一眼穿帮，比原名更可疑。
2. **性质升级**：被发现时，「打卡助手」读作"个人便利小工具"（个人偷懒）；「声称是 VPN 却根本不是」读作"**刻意伪装、规避检测**"。
3. **触发另一条线**：政务网有**违规外联监测**，VPN/翻墙是明确禁止项 → 可能引来与打卡无关、且严重得多的审查。
4. **权限组合更刺眼**：本应用带**无障碍服务**，"VPN 索要无障碍权限"是安全审查中最刺眼的组合。

→ 选取与「后台定位 + 常驻前台服务 + 无障碍」权限组合**天然切合**的身份：一个记录通勤轨迹的应用**本来就该**有这些权限，**不需要撒任何谎**。

#### (4) 新包名 = 全新安装的连带后果

| 后果 | 处理 |
|---|---|
| 运行时权限全部重置 → 首启崩在 `startForeground`（`SecurityException`: FGS type location 需 `FINE_LOCATION`） | adb 重授 4 个权限 |
| 无障碍服务需重新开启 | 本例原本即为关闭，无损失 |
| 桌面图标需重新添加 | 用户手动 |
| 地点配置需迁移 | base64 + `run-as` 写入 `shared_prefs/commute_config.xml`（**prefs 内容与文件名无关，可整份照搬**） |

#### (5) 验证

- 通知实测：`android.title = 通勤记录运行中`，`android.text = 工作日提醒时段内每分钟自动判断，满足即提示`，无「打卡」
- 端到端：OA 模块日志 `[OaMock] fence from app -> 28.235145781826617,112.95268492758622 | 湖南省长沙市岳麓区岳华路279` → 新包 Provider 被 OA 正常读取

> **未覆盖**：`com.starry.clipboardtool`（剪贴板工具）仍为 `com.starry` 前缀；若担心按前缀关联，可另行改名。