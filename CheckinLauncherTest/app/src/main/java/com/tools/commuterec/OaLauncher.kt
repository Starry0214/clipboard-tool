package com.tools.commuterec

import android.content.ComponentName
import android.content.Context
import android.content.Intent

/**
 * OA 拉起封装。
 * 半自动版：拉起 OA 主界面（exported launcher activity 可达）。
 * （无障碍全自动点击签到为后续增强，见 TriggerAccessibilityService）
 */
object OaLauncher {

    private const val OA_PACKAGE = "com.epoint.workplatform.epoint.oa"
    private const val OA_LAUNCHER = "com.epoint.workplatform.features.init.WplInitActivity"

    /** OA 是否已安装 */
    fun isOaInstalled(context: Context): Boolean {
        return try {
            context.packageManager.getPackageInfo(OA_PACKAGE, 0) != null
        } catch (e: Exception) { false }
    }

    /**
     * 拉起 OA（冷启动到主界面）。返回是否成功启动。
     * 成功后请求无障碍服务自动点进考勤打卡页（进入后停止，签到留给用户手点）。
     */
    fun launchOa(context: Context): Boolean {
        return try {
            val intent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
                component = ComponentName(OA_PACKAGE, OA_LAUNCHER)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            }
            context.startActivity(intent)
            // 无障碍服务若已开启，自动进入考勤打卡页
            TriggerAccessibilityService.requestAutoEnter()
            true
        } catch (e: Exception) { false }
    }
}
