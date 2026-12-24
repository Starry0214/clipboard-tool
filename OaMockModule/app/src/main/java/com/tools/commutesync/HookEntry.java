package com.tools.commutesync;

import android.content.ContentResolver;
import android.provider.Settings;

import java.lang.reflect.Method;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * OA 打卡定位模块（LSPatch 内嵌，作用于 com.epoint.workplatform.epoint.oa）。
 *
 * == 设计原则：最小干预 ==
 * 只改「必须改的」和「坐标派生的」，其余一律保持真机原值。
 * 凡是真机本来就正确的字段（locType / radius / speed / 海拔 / 卫星 / 运营商 / gpsAccuracyStatus）
 * 一律不动——它们天然自洽，任何交叉校验都能过；多改一处就多一个矛盾点。
 *
 * == 被伪造的面 ==
 *  坐标 getLatitude/getLongitude（有界随机游走，模拟 GPS 抖动）
 *  地址 getAddrStr（= 围栏地点名）
 *  行政区 getProvince/getCity/getDistrict（从地址解析；解析不出则保留真值）
 *  街道 getStreet/getStreetNumber（置空——真值会暴露真实位置）
 *  描述 getLocationDescribe、POI getPoiList（置空 / 用围栏名）
 *  反作弊值 getMockGnssProbability → 0（= 未检出，正是真机默认值）
 *
 * == 被解除的客户端门禁（全部只影响本机，服务端不可见）==
 *  1. y.o.a.c.a/b/c  —— EasyProtectorLib：root / 环境 / Xposed 栈
 *  2. *.chechApkHash  —— 签名 hash 白名单（InitPresenter / InitPresenterV8 / GuidePresenter）
 *  3. y.i.j.i.q.j()   —— 开发者模式门禁（开着开发者选项点签到会直接失败「请关闭开发者模式」）
 *  4. y.i.j.i.q.k()   —— GPS provider 开关前置检查（关了 GPS 也能走定位流程）
 *
 * == 静音 ==
 * VERBOSE=false 时本模块不向 logcat 写任何内容。
 * 原因：LSPatch 自身的日志（LSPatch / LSPatch-SigBypass / VectorLegacyBridge 等 tag）
 * 与本进程同 UID，应用自己跑 logcat 是能读到的（RongCloud DebugActivity 就有导日志入口）。
 * 少写一行就少一份自曝材料。
 */
public class HookEntry implements IXposedHookLoadPackage {

    private static final String PKG = "com.epoint.workplatform.epoint.oa";

    /**
     * 调试开关：默认关闭，模块不向 logcat 写任何内容。
     *
     * 需要排查时，在设备上创建一个空文件即可开启（模块每 3 秒检测一次，无需重打包）：
     *   adb shell touch /sdcard/Android/data/com.epoint.workplatform.epoint.oa/files/commute_debug
     * 关闭：
     *   adb shell rm /sdcard/Android/data/com.epoint.workplatform.epoint.oa/files/commute_debug
     *
     * 开启后除 logcat 外，还会把最近一次定位改写结果写入同目录 commute_state.txt（便于 adb 直接读）。
     */
    private static volatile boolean sDebug = false;
    private static volatile long debugCheckAt = 0L;

    /**
     * 真实定位直通（true = 完全不改写定位，OA 直接拿到手机自身定位）。
     *
     * 与「围栏」是两件事：围栏决定"伪造成哪里"，本开关决定"是否伪造"。
     * 取数优先级（每 3 秒刷新一次，**无需重启 OA**）：
     *   ① 文件 &lt;DEBUG_DIR&gt;/commute_real.txt 存在 → 直通（adb 兜底，优先级最高）
     *   ② 配套 App 的 Provider `real` 列 = 1 → 直通（设置页开关）
     *   ③ 两者都取不到（App 被 MIUI 冻结 / Provider 被拒）→ 保持上一次状态
     *
     * 只作用于定位类 hook；环境门禁、开发者模式门、deviceinfo.ip 冻结一律不放开
     * （那些与定位真假无关，放开反而可能让 OA 拒启动或判为新设备）。
     */
    private static volatile boolean sReal = false;
    /** 文件兜底是否已给出结论（存在时压过 Provider 的值）。 */
    private static volatile boolean sRealFileSet = false;

    /** 读直通文件兜底：文件存在即直通，删除后交回 Provider 决定。 */
    private static void refreshRealFlagFile() {
        try {
            boolean has = new java.io.File(DEBUG_DIR, "commute_real.txt").exists();
            sRealFileSet = has;
            if (has) {
                setReal(true);
            }
        } catch (Throwable ignored) {
        }
    }

    /** 切换直通状态（仅在变化时记日志/流水，便于 adb 核对）。 */
    private static void setReal(boolean v) {
        if (sReal != v) {
            sReal = v;
            log("location passthrough -> " + v);
            appendTrace("location passthrough -> " + v);
        }
    }

    private static void log(String s) {
        if (sDebug) {
            XposedBridge.log("[CommuteSync] " + s);
        }
    }

    /** 读取调试开关（设备上文件存在即开启）。 */
    private static void refreshDebugFlag() {
        try {
            sDebug = new java.io.File(DEBUG_DIR, "commute_debug").exists();
        } catch (Throwable ignored) {
        }
    }

    /** 调试状态文件（adb 可直接 cat 查看，验证 hook 结果）。 */
    private static void writeState(String s) {
        if (!sDebug) {
            return;
        }
        try {
            java.io.File dir = new java.io.File(DEBUG_DIR);
            if (!dir.exists()) {
                dir.mkdirs();
            }
            java.io.FileOutputStream fos = new java.io.FileOutputStream(
                    new java.io.File(DEBUG_DIR, "commute_state.txt"), false);
            fos.write(s.getBytes("UTF-8"));
            fos.close();
        } catch (Throwable ignored) {
        }
    }

    /** 关键事件追加流水（启动/门禁调用/围栏切换），便于事后核对 hook 是否真的生效。 */
    private static void appendTrace(String s) {
        if (!sDebug) {
            return;
        }
        try {
            java.io.File dir = new java.io.File(DEBUG_DIR);
            if (!dir.exists()) {
                dir.mkdirs();
            }
            java.io.FileOutputStream fos = new java.io.FileOutputStream(
                    new java.io.File(DEBUG_DIR, "commute_trace.txt"), true);
            fos.write((System.currentTimeMillis() + " " + s + "\n").getBytes("UTF-8"));
            fos.close();
        } catch (Throwable ignored) {
        }
    }

    private static final String DEBUG_DIR =
            "/sdcard/Android/data/com.epoint.workplatform.epoint.oa/files";

    // ------------------------------------------------------------------ 围栏配置

    /** 目标坐标（bd09ll，H5 打卡页按此坐标系判断范围）。 */
    private static final double DEFAULT_LAT = 28.087199;
    private static final double DEFAULT_LNG = 113.042948;
    private static final String DEFAULT_ADDR = "中国湖南省长沙市雨花区湖南省公共资源交易中心";

    private static volatile double sLat = DEFAULT_LAT;
    private static volatile double sLng = DEFAULT_LNG;
    private static volatile String sAddr = DEFAULT_ADDR;
    /** 行政区（显式给定优先；否则从地址解析；都为 null 则保留真机值）。 */
    private static volatile String sProvince = null;
    private static volatile String sCity = null;
    private static volatile String sDistrict = null;

    /** 坐标文件路径（首个存在者生效）。 */
    private static final String[] COORD_PATHS = {
            "/sdcard/Android/data/com.epoint.workplatform.epoint.oa/files/commute_coord.txt",
            "/storage/emulated/0/Android/data/com.epoint.workplatform.epoint.oa/files/commute_coord.txt"
    };

    /**
     * 「上次围栏」持久化文件（模块自动维护，与坐标文件同格式）。
     *
     * 取数优先级：① Provider → ② 坐标文件 → ③ 本文件 → ④ 内置默认。
     * 每次从 Provider / 坐标文件成功取到围栏时落盘一份；当通勤记录 App 被 MIUI
     * 冻结（Provider 查询被拒）且无坐标文件时，回退到这里而不是内置默认——
     * 否则用户不手动打开助手就会出现「定位掉回湖南省中心」的意外默认值。
     */
    private static final String LAST_FENCE_FILE = "commute_last_fence.txt";

    /** 打卡助手围栏 Provider（优先于坐标文件）。 */
    private static final String FENCE_URI = "content://com.tools.commuterec.sync/active";

    /**
     * 冻结进 deviceinfo.ip 的默认局域网 IP（无配置文件时生效）。
     *
     * 取"被服务端登记为可信设备时所用的那个值"，之后永不变动 → 重装/换网/换 WiFi
     * 都不会让 deviceinfo 变化，服务端不再判为新设备。
     *
     * **为何可配置而非硬编码**：每台设备网段不同。写死会让两台设备上报完全相同的 ip，
     * 而 deviceinfo 会随登录上行到服务端 —— 同 ip 反而成为跨账号关联特征。
     * 在设备上放一个 ip 文件即可覆盖，无需重编。
     */
    private static final String DEFAULT_FROZEN_IP = "192.168.1.7";

    /** ip 文件路径（首个存在者生效；单行，形如 192.168.1.7）。 */
    private static final String[] IP_PATHS = {
            "/sdcard/Android/data/com.epoint.workplatform.epoint.oa/files/commute_ip.txt",
            "/storage/emulated/0/Android/data/com.epoint.workplatform.epoint.oa/files/commute_ip.txt"
    };

    /** 当前生效的冻结 ip（文件缺省时用 DEFAULT_FROZEN_IP）。 */
    private static volatile String sFrozenIp = DEFAULT_FROZEN_IP;

    /** 读取 ip 文件（单行），用于在设备上覆盖冻结 ip。文件不存在则保持当前值。 */
    private static void refreshFrozenIp() {
        for (String p : IP_PATHS) {
            try {
                java.io.File f = new java.io.File(p);
                if (!f.exists()) {
                    continue;
                }
                java.io.BufferedReader br = new java.io.BufferedReader(
                        new java.io.InputStreamReader(new java.io.FileInputStream(f)));
                String line = br.readLine();
                br.close();
                if (line != null && line.trim().length() > 0) {
                    sFrozenIp = line.trim();
                }
                return;
            } catch (Throwable t) {
                log("ip file read fail (" + p + "): " + t);
            }
        }
    }

    // ------------------------------------------------------------------ 漂移

    private static final java.util.Random RND = new java.util.Random();
    private static volatile double curLat = DEFAULT_LAT;
    private static volatile double curLng = DEFAULT_LNG;
    private static volatile long driftAt = 0L;
    private static volatile long coordCheckAt = 0L;
    private static volatile long lastMtime = -1L;
    private static volatile long lastFenceMtime = -1L;
    private static volatile boolean fenceErrLogged = false;

    /** 单次刷新最大位移：0.000054 度 ≈ 6m（5 秒一步 ≈ 1.2m/s，符合静止/慢走时的 GPS 抖动）。 */
    private static final double STEP = 0.000054;
    /** 相对围栏中心的最大偏移：0.00054 度 ≈ 60m。 */
    private static final double MAX_OFFSET = 0.00054;

    private static void refreshDrift() {
        long now = System.currentTimeMillis();
        if (now - debugCheckAt > 3000L) {
            debugCheckAt = now;
            refreshDebugFlag();
            refreshRealFlagFile();
        }
        if (now - coordCheckAt > 3000L) {
            coordCheckAt = now;
            if (!syncFenceFromApp() && !watchCoordFile()) {
                watchLastFence();
            }
        }
        if (driftAt != 0L && now - driftAt < 5000L) {
            return;
        }
        driftAt = now;
        // 有界随机游走：在上一位置附近小步移动，而不是每次在整个圆内乱跳。
        // 真机连续两次定位的位移是连续的；均匀随机（旧实现 ±44m 乱跳）反而像瞬移。
        double nLat = curLat + (RND.nextDouble() - 0.5) * 2 * STEP;
        double nLng = curLng + (RND.nextDouble() - 0.5) * 2 * STEP;
        nLat = clamp(nLat, sLat);
        nLng = clamp(nLng, sLng);
        curLat = nLat;
        curLng = nLng;
    }

    /** 两点距离（米，小范围近似足够）。仅用于调试输出。 */
    private static double distMeters(double lat1, double lng1, double lat2, double lng2) {
        double dy = (lat1 - lat2) * 111320.0;
        double dx = (lng1 - lng2) * 111320.0 * Math.cos(Math.toRadians(lat2));
        return Math.sqrt(dx * dx + dy * dy);
    }

    private static double clamp(double v, double center) {        double d = v - center;
        if (d > MAX_OFFSET) {
            return center + MAX_OFFSET;
        }
        if (d < -MAX_OFFSET) {
            return center - MAX_OFFSET;
        }
        return v;
    }

    /** 换围栏：坐标立刻归位到新中心（旧漂移值必须丢弃，否则会飘到围栏外）。 */
    private static void applyFence(double lat, double lng, String addr,
                                   String prov, String city, String dist) {
        sLat = lat;
        sLng = lng;
        if (addr != null && addr.length() > 0) {
            sAddr = addr;
        }
        if (prov != null && city != null && dist != null) {
            sProvince = prov;
            sCity = city;
            sDistrict = dist;
        } else {
            parseAddrParts(sAddr);
        }
        curLat = sLat;
        curLng = sLng;
        driftAt = 0L;
    }

    // ------------------------------------------------------------------ 围栏取数

    /**
     * 从配套 App（com.tools.commuterec）的 Provider 读取「当前生效地点」。
     * 可选列 province/city/district：Provider 未提供时返回 -1，自动退回地址解析。
     * 返回 true 表示取到数据（此时不再看坐标文件）。
     */
    private static boolean syncFenceFromApp() {
        android.content.Context ctx = sAppContext;
        if (ctx == null) {
            return false;
        }
        try {
            android.database.Cursor c = ctx.getContentResolver().query(
                    android.net.Uri.parse(FENCE_URI), null, null, null, null);
            if (c == null) {
                return false;
            }
            try {
                if (!c.moveToFirst()) {
                    return false;
                }
                // 「真实定位直通」标志：Provider 能应答就以它为准（含"关闭"）；
                // 查不到该列（旧版助手）或被冻结 → 保持上一次状态。文件兜底优先。
                int iReal = c.getColumnIndex("real");
                if (iReal >= 0 && !sRealFileSet) {
                    setReal(c.getInt(iReal) == 1);
                }
                int iLat = c.getColumnIndex("lat");
                int iLng = c.getColumnIndex("lng");
                int iName = c.getColumnIndex("name");
                if (iLat < 0 || iLng < 0) {
                    return false;
                }
                double lat = c.getDouble(iLat);
                double lng = c.getDouble(iLng);
                if (lat == 0.0 && lng == 0.0) {
                    return false;
                }
                String name = str(c, iName);
                String prov = str(c, c.getColumnIndex("province"));
                String city = str(c, c.getColumnIndex("city"));
                String dist = str(c, c.getColumnIndex("district"));
                // 地址文案：优先用 Provider 的 address 列（只当地址文案真含行政层级时才用），
                // 否则退回「地点名拼省市区」。此前只看 name → 用户在助手填的地址文案被完全忽略。
                String addrCol = str(c, c.getColumnIndex("address"));
                String addrText;
                if (addrCol != null && looksLikeAddress(addrCol)) {
                    addrText = addrCol;
                } else if (name != null && name.length() > 0) {
                    addrText = buildAddr(name);
                } else {
                    addrText = addrCol;
                }
                boolean changed = Math.abs(lat - sLat) > 1e-7 || Math.abs(lng - sLng) > 1e-7;
                applyFence(lat, lng, addrText, prov, city, dist);
                if (changed) {
                    log("fence from app -> " + lat + "," + lng + " | " + sAddr);
                }
                saveLastFence();
                return true;
            } finally {
                c.close();
            }
        } catch (Throwable t) {
            if (!fenceErrLogged) {
                fenceErrLogged = true;
                log("fence query fail: " + t);
            }
            return false;
        }
    }

    private static String str(android.database.Cursor c, int idx) {
        if (idx < 0 || c.isNull(idx)) {
            return null;
        }
        String v = c.getString(idx);
        return (v != null && v.trim().length() > 0) ? v.trim() : null;
    }

    /** 地点名 → 地址文案（避免"中国湖南省长沙市湖南省…"重复拼接）。 */
    private static String buildAddr(String name) {
        if (name.startsWith("中国")) {
            return name;
        }
        if (name.startsWith("湖南省") || name.startsWith("长沙市")) {
            return "中国" + name;
        }
        return "中国湖南省长沙市" + name;
    }

    /** 该字符串是否像"地址"（含行政层级）而非纯地点名。 */
    private static boolean looksLikeAddress(String s) {
        return s.contains("省") || s.contains("市") || s.contains("区")
                || s.contains("县") || s.contains("自治") || s.contains("路") || s.contains("街道");
    }

    /** 文件 mtime 变化即重载（换围栏不用重启 OA）。返回 true 表示有生效的坐标文件。 */
    private static boolean watchCoordFile() {
        for (String p : COORD_PATHS) {
            try {
                java.io.File f = new java.io.File(p);
                if (!f.exists()) {
                    continue;
                }
                long mt = f.lastModified();
                if (mt == lastMtime) {
                    return true;
                }
                if (applyCoordFile(f, p)) {
                    lastMtime = mt;
                }
                return true;
            } catch (Throwable t) {
                log("coord watch fail (" + p + "): " + t);
            }
        }
        return false;
    }

    // ------------------------------------------------------- 上次围栏持久化（兜底）

    /** 把当前围栏写入 LAST_FENCE_FILE（Provider/坐标文件成功取数后各存一份）。 */
    private static void saveLastFence() {
        try {
            java.io.File dir = new java.io.File(DEBUG_DIR);
            if (!dir.exists()) {
                dir.mkdirs();
            }
            StringBuilder sb = new StringBuilder();
            sb.append(sLat).append(',').append(sLng).append('\n');
            sb.append(sAddr == null ? "" : sAddr).append('\n');
            sb.append(sProvince == null ? "" : sProvince).append(',')
              .append(sCity == null ? "" : sCity).append(',')
              .append(sDistrict == null ? "" : sDistrict).append('\n');
            java.io.FileOutputStream fos = new java.io.FileOutputStream(
                    new java.io.File(dir, LAST_FENCE_FILE), false);
            fos.write(sb.toString().getBytes("UTF-8"));
            fos.close();
        } catch (Throwable t) {
            log("last fence save fail: " + t);
        }
    }

    /** Provider 与坐标文件都不可用时，回退到上次围栏（mtime 变化才重载）。 */
    private static void watchLastFence() {
        try {
            java.io.File f = new java.io.File(DEBUG_DIR, LAST_FENCE_FILE);
            if (!f.exists()) {
                return;
            }
            long mt = f.lastModified();
            if (mt == lastFenceMtime) {
                return;
            }
            if (applyCoordFile(f, f.getAbsolutePath())) {
                lastFenceMtime = mt;
            }
        } catch (Throwable t) {
            log("last fence watch fail: " + t);
        }
    }

    /**
     * 解析坐标文件：
     *   line1 = "lat,lng"（必填，bd09ll 坐标）
     *   line2 = 地址文案（可选）
     *   line3 = "省,市,区"（可选；不填则从地址文案解析）
     */
    private static boolean applyCoordFile(java.io.File f, String path) {
        try {
            java.io.BufferedReader br = new java.io.BufferedReader(
                    new java.io.InputStreamReader(new java.io.FileInputStream(f)));
            String line1 = br.readLine();
            String line2 = br.readLine();
            String line3 = br.readLine();
            br.close();
            if (line1 == null) {
                return false;
            }
            String[] parts = line1.trim().split("[,，\\s]+");
            if (parts.length < 2) {
                return false;
            }
            double lat = Double.parseDouble(parts[0].trim());
            double lng = Double.parseDouble(parts[1].trim());
            String addr = (line2 != null && line2.trim().length() > 0) ? line2.trim() : DEFAULT_ADDR;
            String prov = null, city = null, dist = null;
            if (line3 != null && line3.trim().length() > 0) {
                String[] a = line3.trim().split("[,，\\s]+");
                if (a.length >= 3) {
                    prov = a[0].trim();
                    city = a[1].trim();
                    dist = a[2].trim();
                }
            }
            applyFence(lat, lng, addr, prov, city, dist);
            log("fence switched -> " + lat + "," + lng + " | " + addr);
            // 坐标文件是用户显式放置的，视为权威来源，同步存一份"上次围栏"。
            saveLastFence();
            return true;
        } catch (Throwable t) {
            log("coord parse fail (" + path + "): " + t);
            return false;
        }
    }

    private static void loadOverrideCoord() {
        if (!watchCoordFile()) {
            watchLastFence();
        }
    }

    // ------------------------------------------------------------------ 地址 → 行政区

    private static final Pattern P_PROV =
            Pattern.compile("([\\u4e00-\\u9fa5]{2,6}?(?:省|自治区|特别行政区))");
    private static final Pattern P_CITY =
            Pattern.compile("([\\u4e00-\\u9fa5]{2,6}?(?:市|自治州|地区|盟))");
    private static final Pattern P_DIST =
            Pattern.compile("([\\u4e00-\\u9fa5]{2,6}?(?:区|县|旗))");

    /**
     * 从地址文案解析省/市/区。解析不出的层级保持 null（= 用真机值，绝不瞎猜）。
     * 逐级向后推进，避免"湖南省长沙市"被当成市、"长沙市"被当成区。
     */
    /** 地址里的"中国"前缀会把 P_PROV 拉成"中国湖南省"，先剥掉再解析。 */
    private static String stripCountryPrefix(String addr) {
        return addr.startsWith("中国") ? addr.substring(2) : addr;
    }

    /**
     * 从地址文案解析省/市/区。
     *
     * 失败安全（fail-closed）：解析不出的层级置 **空串**（hook 会把空串写进去），
     * 绝不保留真机行政区。原因：这两个层级一旦留真值，就会出现
     * 「坐标在雨花区、province/city/district 却是真机所在的岳麓区」这种自相矛盾，
     * 而这几个字段会经 locationInfo 原样进入打卡请求（InsertAttendanceBean）上报服务端。
     */
    private static void parseAddrParts(String addr) {
        sProvince = "";
        sCity = "";
        sDistrict = "";
        if (addr == null || addr.length() == 0) {
            return;
        }
        String s = stripCountryPrefix(addr.trim());
        int from = 0;
        Matcher mp = P_PROV.matcher(s);
        if (mp.find()) {
            sProvince = mp.group(1);
            from = mp.end();
        }
        Matcher mc = P_CITY.matcher(s);
        if (mc.find(from)) {
            sCity = mc.group(1);
            from = mc.end();
        }
        Matcher md = P_DIST.matcher(s);
        if (md.find(from)) {
            sDistrict = md.group(1);
        }
    }

    /**
     * 必须在 P_PROV/P_CITY/P_DIST 初始化之后执行（静态块按文本顺序执行）。
     *
     * 修复要点：此前 sProvince/sCity/sDistrict 初值恒为 null，只有走到
     * applyFence() 才会解析；而当「打卡助手 Provider 不可用 且 无坐标文件」时直接
     * 用内置默认值，解析从未发生 → hook 因 null 不覆盖 → 真机真实行政区漏出。
     */
    static {
        parseAddrParts(DEFAULT_ADDR);
    }

    // ------------------------------------------------------------------ 入口

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpp) throws Throwable {
        if (!PKG.equals(lpp.packageName)) {
            return;
        }
        // 尽早读取调试开关，否则启动阶段的日志会被全部吞掉
        try {
            sAppContext = null;
        } catch (Throwable ignored) {
        }
        refreshDebugFlag();
        refreshFrozenIp();
        if (!syncFenceFromApp()) {
            loadOverrideCoord();
        }
        hookFenceOnAppCreate();
        hookEasyProtector(lpp.classLoader);
        hookApkHashCheck(lpp.classLoader);
        hookDeveloperModeGate(lpp.classLoader);
        hookBdLocation(lpp.classLoader);
        hookLocationJson(lpp.classLoader);
        hookDeviceInfo(lpp.classLoader);
        appendTrace("hooks installed (pkg=" + lpp.packageName + ", debug=" + sDebug
                + ", real=" + sReal + ")");
        log("hooks installed");
    }

    /** 应用 Context（onCreate 时捕获）。LSPatch 运行时不提供 AndroidAppHelper，故自行持有。 */
    private static volatile android.content.Context sAppContext;

    /** Application 创建完成后再同步一次围栏（此处 thisObject 即 Application，直接当 Context 用）。 */
    private void hookFenceOnAppCreate() {
        try {
            XposedHelpers.findAndHookMethod(android.app.Application.class, "onCreate", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    sAppContext = (android.content.Context) param.thisObject;
                    if (!syncFenceFromApp()) {
                        loadOverrideCoord();
                    }
                }
            });
            log("fence sync on app create ok");
        } catch (Throwable t) {
            log("fence sync hook fail: " + t);
        }
    }

    // ------------------------------------------------------------------ 反作弊门禁

    /**
     * 冻结「设备指纹」中唯一易变的那一项，避免重装/换网被服务端当成新设备。
     *
     * 背景（2026-09-11 反编译确证）：
     *   登录 POST {platformRestUrl}/mobilelogin/ 的 params.deviceinfo = y.i.g.h.f.h.f()，
     *   其字段为 {systemversion, deviceid, devicemodel, devicename, manufacturer,
     *            systemname, devicetime, appversion, ip}。
     *   其中 **只有 ip 会变**——h.i() 取第一个非回环非链路本地 IPv4 的 hostAddress，
     *   也就是**局域网 IP**，换 WiFi / 路由器重分配 / DHCP 变化都会变。
     *   deviceid 取 Settings.System["android_id"]，而 HyperOS 的 System 命名空间根本没有这个键
     *   （真值在 Settings.Secure，OA 不读）→ 恒为 null，重装前后一致。
     *   其余字段来自 Build.* 与包版本，同机不变。
     *
     * 「小米换机」之所以不被判新设备，正是因为换机复制应用数据，把首次运行冻结在 MMKV 里的
     * deviceinfo（含旧手机的机型与旧 ip）整份搬了过去。此 hook 即复刻该效果。
     *
     * 最小干预：**只改 ip 一个字段**，其余（含 deviceid:null 的形状）原样保留。
     * 服务端只能看到 NAT 后的公网出口 IP，看不局域网 IP，故该字段本就不可能与真实出口做交叉比对，
     * 冻结它不会制造「上报值 vs 真实值」矛盾。
     */
    private void hookDeviceInfo(ClassLoader cl) {
        try {
            Class<?> h = XposedHelpers.findClass("y.i.g.h.f.h", cl);
            XposedHelpers.findAndHookMethod(h, "f", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    Object r = param.getResult();
                    if (!(r instanceof String)) {
                        return;
                    }
                    // 取用时刻刷新一次，确保登录请求发出前拿到设备上的 ip 文件值
                    refreshFrozenIp();
                    String s = (String) r;
                    String out = s.replaceAll("\"ip\"\\s*:\\s*(\"[^\"]*\"|null)",
                            "\"ip\":\"" + sFrozenIp + "\"");
                    param.setResult(out);
                    log("deviceinfo ip frozen -> " + sFrozenIp);
                }
            });
            log("deviceinfo hook ok");
        } catch (Throwable t) {
            log("deviceinfo hook fail: " + t);
        }
    }

    /** 关闭 EasyProtectorLib 三个入口（root 检测 / 全套环境检测 / Xposed 栈检测）。 */
    private void hookEasyProtector(ClassLoader cl) {
        try {
            Class<?> c = XposedHelpers.findClass("y.o.a.c", cl);
            hookAllReturnsFalse(c, "a");
            hookAllReturnsFalse(c, "b");
            hookAllReturnsFalse(c, "c");
            log("EasyProtector hooks ok");
        } catch (Throwable t) {
            log("EasyProtector hook fail: " + t);
        }
    }

    private void hookAllReturnsFalse(Class<?> clazz, String name) {
        XposedBridge.hookAllMethods(clazz, name, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                param.setResult(Boolean.FALSE);
            }
        });
    }

    /**
     * 跳过签名 hash 白名单校验。
     * 三处语义不同：
     *   InitPresenter.chechApkHash()      void    → 置 null 跳过方法体
     *   InitPresenterV8.chechApkHash()    boolean → true=校验失败阻断 → 必须置 false
     *   GuidePresenter.chechApkHash()     void（会 throw）→ 置 null 跳过，否则新装首启走引导页会弹「设备不安全」
     * 注：LSPatch 的 SigBypass(level 2) 已把签名换回原始签名，hash 本就能过；此处是双保险。
     */
    private void hookApkHashCheck(ClassLoader cl) {
        String[] classes = {
                "com.epoint.app.presenter.InitPresenter",
                "com.epoint.app.v820.init.InitPresenterV8",
                "com.epoint.app.v820.openbox.guide.GuidePresenter"
        };
        for (String name : classes) {
            try {
                Class<?> c = XposedHelpers.findClass(name, cl);
                XposedBridge.hookAllMethods(c, "chechApkHash", new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        Class<?> rt = ((java.lang.reflect.Method) param.method).getReturnType();
                        param.setResult(rt == boolean.class ? Boolean.FALSE : null);
                    }
                });
                log("chechApkHash bypass ok: " + name);
            } catch (Throwable t) {
                log("chechApkHash hook fail (" + name + "): " + t);
            }
        }
    }

    /**
     * 开发者模式门禁。
     *
     * y.i.j.i.q.j() 源码：
     *   return !m() && Settings.Secure.getInt(cr, "development_settings_enabled", 0) == 1;
     * m() = 当前用户是否在服务端下发的 developer_ou_list / developer_user_list 白名单里。
     *
     * 三个调用点：
     *   com.epoint.dzt.utils.OA_DeviceApi.oneClickAttendance    → 失败「请关闭开发者模式」
     *   com.epoint.dzt.utils.ec.OA_DeviceApi.oneClickAttendance → 同上
     *   y.i.j.k.m.d.b.f()                                       → 打卡入口同样拦截
     *   y.i.j.k.o.g (isdevelopermode)                           → 回给 H5 的 res
     *
     * 实测本机 development_settings_enabled 为 null（开发者选项未开），故当前不触发；
     * 但无线调试一旦打开开发者选项就会出现，属于随时会踩的坑，故直接解除。
     * 该判断纯客户端，服务端收不到，解除后没有任何服务端可见差异。
     */
    private void hookDeveloperModeGate(ClassLoader cl) {
        try {
            Class<?> q = XposedHelpers.findClass("y.i.j.i.q", cl);
            XposedHelpers.findAndHookMethod(q, "j", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    // 记录调用痕迹：能证明门禁确实被触达并被解除（管理员核对用）
                    appendTrace("q.j() called -> forced false (开发者模式门禁已解除)");
                    param.setResult(Boolean.FALSE);
                }
            });
            // GPS provider 开关前置检查：关闭时也能正常走定位（坐标本就由我们提供，自洽）
            try {
                XposedHelpers.findAndHookMethod(q, "k", android.content.Context.class, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        param.setResult(Boolean.TRUE);
                    }
                });
            } catch (Throwable t) {
                log("q.k hook fail: " + t);
            }
            log("developer-mode gate + gps gate bypass ok");
        } catch (Throwable t) {
            log("developer-mode gate hook fail: " + t);
        }
    }

    // ------------------------------------------------------------------ 定位

    /**
     * BDLocation getter 层拦截（覆盖所有位置组装路径：weex 插件 LocationAction、
     * LocationManager(d0.h)、以及任何未来的读取方）。
     *
     * 最小干预：只改坐标与其派生的文字，locType/radius/speed/海拔/精度状态/运营商保持真值。
     * 之前版本强改 locType=61 会引入「GPS 成功但 radius 是网络定位的几百米」这类新矛盾，
     * 且会让 JSON 多出 speed/height/status 三个未伪造的真实字段，故已移除。
     */
    private void hookBdLocation(ClassLoader cl) {
        try {
            Class<?> bd = XposedHelpers.findClass("com.baidu.location.BDLocation", cl);

            XposedHelpers.findAndHookMethod(bd, "getLatitude", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    refreshDrift();
                    if (sReal) {
                        return;   // 直通：放行真机值
                    }
                    param.setResult(curLat);
                }
            });
            XposedHelpers.findAndHookMethod(bd, "getLongitude", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    refreshDrift();
                    if (sReal) {
                        return;   // 直通：放行真机值
                    }
                    param.setResult(curLng);
                }
            });

            // 地址 + 行政区：与坐标必须自洽，否则「坐标在 A 地、地址写 B 地」一眼假
            hookStringIfSet(bd, "getAddrStr", new StringProvider() {
                @Override
                public String get() {
                    return sAddr;
                }
            });
            hookStringIfSet(bd, "getProvince", new StringProvider() {
                @Override
                public String get() {
                    return sProvince;
                }
            });
            hookStringIfSet(bd, "getCity", new StringProvider() {
                @Override
                public String get() {
                    return sCity;
                }
            });
            hookStringIfSet(bd, "getDistrict", new StringProvider() {
                @Override
                public String get() {
                    return sDistrict;
                }
            });
            // 街道/门牌：真值会精确定位到真实门牌，且我们无法伪造，直接置空（真机也常为空）
            hookStringForceNull(bd, "getStreet");
            hookStringForceNull(bd, "getStreetNumber");
            // adCode / cityCode：真值直接暴露真实行政区（实测漏出 adCode=430104 即真机所在的岳麓区，
            // 而坐标为雨花区）。二者无法离线由坐标推导 → fail-closed 置空，宁可缺字段也不给矛盾证据。
            hookStringForceEmpty(bd, "getAdCode");
            hookStringForceEmpty(bd, "getCityCode");
            // 位置描述：真值是"XX路XX号附近"，暴露真实位置 → 用围栏名替代
            hookStringIfSet(bd, "getLocationDescribe", new StringProvider() {
                @Override
                public String get() {
                    return sAddr + "附近";
                }
            });
            // POI 列表：真值会列出周边真实 POI → 置空
            try {
                XposedHelpers.findAndHookMethod(bd, "getPoiList", new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        refreshDrift();
                        if (sReal) {
                            return;   // 直通：保留周边真实 POI
                        }
                        param.setResult(null);
                    }
                });
            } catch (Throwable t) {
                log("getPoiList hook fail: " + t);
            }

            // mockProbability：0 = 未检出伪造，正是真机默认值（SDK 仅在 strategy>0 时才计算并置为 1/2/3）
            XposedHelpers.findAndHookMethod(bd, "getMockGnssProbability", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    refreshDrift();
                    if (sReal) {
                        return;   // 直通：保留真机的 mockProbability（OA 会把 -1 归一成 0）
                    }
                    param.setResult(0);
                }
            });

            // 卫星数：真机 GPS 成功(61)时不会是 0。仅当真实值 <= 0 且 locType==61 才补 8~14，
            // 其余情况保留真实值（真值本就是对的，改了反而引入不一致）。
            // 必须用 afterHookedMethod 拿原始返回值——beforeHookedMethod 里再反射调 getSatelliteNumber
            // 会重新进入本 hook，造成无限递归（StackOverflowError）。
            XposedHelpers.findAndHookMethod(bd, "getSatelliteNumber", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    refreshDrift();
                    if (sReal) {
                        return;   // 直通：保留真机卫星数
                    }
                    Object res = param.getResult();
                    if (res instanceof Integer && ((Integer) res) > 0) {
                        return;
                    }
                    try {
                        Object lt = XposedHelpers.callMethod(param.thisObject, "getLocType");
                        if (lt instanceof Integer && ((Integer) lt) == 61) {
                            param.setResult(8 + RND.nextInt(7));
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });

            log("BDLocation getters hook ok (coord/addr/admin/describe/poi/mock/satellite)");
        } catch (Throwable t) {
            log("BDLocation hook fail: " + t);
        }
    }

    private interface StringProvider {
        String get();
    }

    /** 值非 null 才替换（null = 不干预，保留真机值）。 */
    private void hookStringIfSet(Class<?> clazz, String method, final StringProvider p) {
        try {
            XposedHelpers.findAndHookMethod(clazz, method, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (sReal) {
                        return;   // 直通：地址/行政区等一律保留真机值
                    }
                    String v = p.get();
                    if (v != null) {
                        param.setResult(v);
                    }
                }
            });
        } catch (Throwable t) {
            log(method + " hook fail: " + t);
        }
    }

    private void hookStringForceNull(Class<?> clazz, String method) {
        try {
            XposedHelpers.findAndHookMethod(clazz, method, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (sReal) {
                        return;   // 直通：保留真机值
                    }
                    param.setResult(null);
                }
            });
        } catch (Throwable t) {
            log(method + " hook fail: " + t);
        }
    }

    /** 强制置空串（与 null 区分：空串会真的写进 JSON，null 会被 Gson 忽略）。 */
    private void hookStringForceEmpty(Class<?> clazz, String method) {
        try {
            XposedHelpers.findAndHookMethod(clazz, method, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (sReal) {
                        return;   // 直通：保留真机值
                    }
                    param.setResult("");
                }
            });
        } catch (Throwable t) {
            log(method + " hook fail: " + t);
        }
    }

    /**
     * y.i.j.i.d0.h(BDLocation, Map) → JsonObject。
     * BDLocation 的 getter 已全部接管，这里只是第二道保险（防止某条路径绕过 getter）。
     * 同样不碰 locType。
     */
    private void hookLocationJson(ClassLoader cl) {
        try {
            Class<?> d0 = XposedHelpers.findClass("y.i.j.i.d0", cl);
            XposedBridge.hookAllMethods(d0, "h", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                    Object jo = param.getResult();
                    if (jo == null) {
                        return;
                    }
                    Class<?> cls = jo.getClass();
                    Method numProp = cls.getMethod("addProperty", String.class, Number.class);
                    Method strProp = cls.getMethod("addProperty", String.class, String.class);
                    refreshDrift();
                    if (sReal) {
                        return;   // 直通：JSON 也用真机值，不做任何改写
                    }
                    numProp.invoke(jo, "latitude", curLat);
                    numProp.invoke(jo, "longitude", curLng);
                    strProp.invoke(jo, "mockProbability", "0");
                    strProp.invoke(jo, "address", sAddr);
                    strProp.invoke(jo, "location_describe", sAddr + "附近");
                    strProp.invoke(jo, "street", "");
                    strProp.invoke(jo, "streetNumber", "");
                    strProp.invoke(jo, "poi", "");
                    if (sProvince != null) {
                        strProp.invoke(jo, "province", sProvince);
                    }
                    if (sCity != null) {
                        strProp.invoke(jo, "city", sCity);
                    }
                    if (sDistrict != null) {
                        strProp.invoke(jo, "district", sDistrict);
                    }
                    // 把最终发给 H5 的关键字段落盘，便于 adb 直接核对
                    writeState("time=" + System.currentTimeMillis()
                            + "\nreal=" + sReal
                            + "\nlat=" + curLat
                            + "\nlng=" + curLng
                            + "\naddress=" + sAddr
                            + "\nprovince=" + sProvince
                            + "\ncity=" + sCity
                            + "\ndistrict=" + sDistrict
                            + "\nfence_center=" + sLat + "," + sLng
                            + "\noffset_m=" + String.format(java.util.Locale.US, "%.1f",
                                    distMeters(curLat, curLng, sLat, sLng))
                            + "\njson=" + jo.toString()
                            + "\n");
                    log("d0.h rewritten -> " + curLat + "," + curLng);
                }
            });
            log("location d0.h hook ok");
        } catch (Throwable t) {
            log("location hook fail: " + t);
        }
    }
}
