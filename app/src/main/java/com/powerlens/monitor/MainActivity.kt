package com.powerlens.monitor

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.AppOpsManager
import android.app.Application
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.os.Process
import android.os.StatFs
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.HealthAndSafety
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.math.abs

private val BgDeep = Color(0xFF0B1220)
private val SurfaceCard = Color(0xFF131D31)
private val SurfaceCardAlt = Color(0xFF1A2640)
private val AccentCyan = Color(0xFF38BDF8)
private val AccentEmerald = Color(0xFF34D399)
private val AccentAmber = Color(0xFFFBBF24)
private val AccentRose = Color(0xFFFB7185)
private val TextPrimary = Color(0xFFF1F5F9)
private val TextSecondary = Color(0xFF94A3B8)

data class BatteryTelemetry(
    val level: Int = 0, val isCharging: Boolean = false, val statusText: String = "未知",
    val plugText: String = "电池供电", val currentMa: Float = 0f, val voltageMv: Int = 0,
    val powerWatts: Float = 0f, val tempC: Float = 0f, val healthText: String = "未知",
    val tech: String = "Li-ion", val cycles: Int? = null, val chargeCounterMah: Float? = null,
    val remainHours: Float? = null
)

data class CapacityReport(
    val designMah: Float = 4500f, val isCustom: Boolean = false,
    val hwFullMah: Float? = null, val calFullMah: Float? = null,
    val effectiveMah: Float? = null, val healthPct: Float? = null, val note: String = "采样中..."
)

data class CalState(
    val running: Boolean = false, val startLv: Int = 0, val curLv: Int = 0,
    val accMah: Float = 0f, val sec: Long = 0L, val charging: Boolean = true,
    val note: String = "建议充电或放电变化 >= 5% 以精准测算真实容量"
)

data class AppUsage(
    val pkg: String, val name: String, val mins: Float, val mah: Float, val pct: Float, val high: Boolean
)

data class CoreInfo(
    val idx: Int, val online: Boolean, val curMhz: Int?, val maxMhz: Int?, val gov: String
)

data class ChipInfo(
    val soc: String = "未知", val board: String = "", val abis: String = "",
    val coreCount: Int = 0, val cores: List<CoreInfo> = emptyList(), val freqOk: Boolean = true,
    val thermalLv: Int = 0, val thermalLabel: String = "正常",
    val zones: List<Pair<String, Float>> = emptyList(),
    val ramUsedMb: Long = 0, val ramTotalMb: Long = 0,
    val storageUsedGb: Float = 0f, val storageTotalGb: Float = 0f
)

data class DrainIssue(
    val title: String, val cause: String, val strategy: String, val level: Int,
    val action: String? = null, val pkg: String? = null, val btnText: String = "前往设置"
)

data class DiagReport(
    val score: Int = 100, val summary: String = "正在分析...", val issues: List<DrainIssue> = emptyList(),
    val brightPct: Int? = null, val timeoutSec: Int? = null, val powerSave: Boolean = false, val net: String = "未知"
)

class PowerViewModel(app: Application) : AndroidViewModel(app) {
    private val ctx = app.applicationContext
    private val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
    private val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
    private val prefs = ctx.getSharedPreferences("powerlens_prefs", Context.MODE_PRIVATE)

    private val _bat = MutableStateFlow(BatteryTelemetry())
    val bat = _bat.asStateFlow()
    private val _hist = MutableStateFlow<List<Float>>(emptyList())
    val hist = _hist.asStateFlow()
    private val _cap = MutableStateFlow(CapacityReport())
    val cap = _cap.asStateFlow()
    private val _cal = MutableStateFlow(CalState())
    val cal = _cal.asStateFlow()
    private val _apps = MutableStateFlow<List<AppUsage>>(emptyList())
    val apps = _apps.asStateFlow()
    private val _hasPerm = MutableStateFlow(false)
    val hasPerm = _hasPerm.asStateFlow()
    private val _chip = MutableStateFlow(ChipInfo())
    val chip = _chip.asStateFlow()
    private val _diag = MutableStateFlow(DiagReport())
    val diag = _diag.asStateFlow()

    private var lastCalMs = 0L

    init {
        viewModelScope.launch(Dispatchers.IO) {
            var tick = 0
            while (isActive) {
                val b = readBattery()
                val c = readCapacity(b)
                val ch = readChip()
                _bat.value = b
                _cap.value = c
                _chip.value = ch
                _hist.value = (_hist.value + b.powerWatts).takeLast(60)
                if (tick % 5 == 0) {
                    val perm = checkUsagePerm()
                    _hasPerm.value = perm
                    val baseMa = if (!b.isCharging && abs(b.currentMa) > 150f) abs(b.currentMa) else 380f
                    val list = if (perm) readApps(baseMa) else emptyList()
                    _apps.value = list
                    _diag.value = analyze(b, c, ch, list, perm)
                }
                tick++
                delay(1000L)
            }
        }
    }

    private fun readIntFile(p: String): Int? = runCatching {
        File(p).takeIf { it.exists() && it.canRead() }?.readText()?.trim()?.toIntOrNull()
    }.getOrNull()

    private fun readTxtFile(p: String): String? = runCatching {
        File(p).takeIf { it.exists() && it.canRead() }?.readText()?.trim()?.takeIf { it.isNotEmpty() }
    }.getOrNull()

    private fun readBattery(): BatteryTelemetry {
        val it = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val lv = it?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val sc = it?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val pct = if (lv >= 0 && sc > 0) lv * 100 / sc else bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val st = it?.getIntExtra(BatteryManager.EXTRA_STATUS, 1) ?: 1
        val chg = st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL
        val stTxt = when (st) { 2 -> "充电中"; 3 -> "放电中"; 5 -> "已充满"; 4 -> "未充电"; else -> "未知" }
        val plug = when (it?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) {
            1 -> "交流快充"; 2 -> "USB供电"; 4 -> "无线充电"; else -> "电池供电"
        }
        val mv = it?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) ?: 0
        val temp = (it?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10f
        val hl = when (it?.getIntExtra(BatteryManager.EXTRA_HEALTH, 1) ?: 1) {
            2 -> "良好"; 3 -> "过热"; 4 -> "严重老化"; 5 -> "过压"; 7 -> "过冷"; else -> "未知"
        }
        val tech = it?.getStringExtra(BatteryManager.EXTRA_TECHNOLOGY) ?: "Li-ion"
        val cyc = if (Build.VERSION.SDK_INT >= 34) it?.getIntExtra(BatteryManager.EXTRA_CYCLE_COUNT, -1)?.takeIf { x -> x >= 0 } else null
        val cycFinal = cyc ?: readIntFile("/sys/class/power_supply/battery/cycle_count")
        val rawI = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
        val absI = if (rawI == Int.MIN_VALUE || rawI == 0) 0f else abs(rawI).toFloat().let { x -> if (x > 15000f) x / 1000f else x }
        val curMa = if (chg) absI else -absI
        val watts = if (mv > 0) absI * (mv / 1000f) / 1000f else 0f
        val rawCc = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)
        val ccMah = if (rawCc > 0 && rawCc != Int.MIN_VALUE) (if (rawCc > 100000) rawCc / 1000f else rawCc.toFloat()) else null
        val remH = if (!chg && absI > 30f && ccMah != null) (ccMah / absI).coerceIn(0.1f, 99f) else null

        if (_cal.value.running) {
            val now = System.currentTimeMillis()
            val dt = ((now - lastCalMs).coerceIn(0L, 10000L)) / 1000f
            lastCalMs = now
            val ok = (_cal.value.charging && chg) || (!_cal.value.charging && !chg)
            val dMah = if (ok) absI * (dt / 3600f) else 0f
            _cal.value = _cal.value.copy(curLv = pct, accMah = _cal.value.accMah + dMah, sec = _cal.value.sec + dt.toLong())
        }
        return BatteryTelemetry(pct, chg, stTxt, plug, curMa, mv, watts, temp, hl, tech, cycFinal, ccMah, remH)
    }

    @SuppressLint("PrivateApi")
    private fun readDesignMah(): Pair<Float, Boolean> {
        val custom = prefs.getFloat("design_mah", -1f)
        if (custom > 500f) return custom to true
        runCatching {
            val cls = Class.forName("com.android.internal.os.PowerProfile")
            val obj = cls.getConstructor(Context::class.java).newInstance(ctx)
            val v = (cls.getMethod("getBatteryCapacity").invoke(obj) as? Double)?.toFloat() ?: 0f
            if (v in 1000f..15000f) return v to false
        }
        for (p in listOf("/sys/class/power_supply/battery/charge_full_design", "/sys/class/power_supply/bms/charge_full_design")) {
            val r = readIntFile(p)
            if (r != null && r > 0) {
                val m = if (r > 100000) r / 1000f else r.toFloat()
                if (m in 1000f..15000f) return m to false
            }
        }
        return 4500f to false
    }

    private fun readCapacity(b: BatteryTelemetry): CapacityReport {
        val (design, custom) = readDesignMah()
        var hw: Float? = null
        var note = "由实时电荷计数器推算"
        for (p in listOf("/sys/class/power_supply/battery/charge_full", "/sys/class/power_supply/bms/charge_full")) {
            val r = readIntFile(p)
            if (r != null && r > 0) {
                val m = if (r > 100000) r / 1000f else r.toFloat()
                if (m in 800f..15000f) { hw = m; note = "读取内核电池满充容量 (charge_full)"; break }
            }
        }
        if (hw == null && b.chargeCounterMah != null && b.level >= 5) {
            val e = b.chargeCounterMah / (b.level / 100f)
            if (e in 800f..15000f) { hw = e; note = "电荷计数器 (${b.chargeCounterMah.toInt()} mAh ÷ ${b.level}%) 估算" }
        }
        val cal = prefs.getFloat("cal_mah", -1f).takeIf { it > 500f }
        val eff = cal ?: hw
        if (cal != null) note = "已采用实测库仑积分校准值"
        val pct = eff?.let { (it / design * 100f).coerceIn(10f, 115f) }
        return CapacityReport(design, custom, hw, cal, eff, pct, note)
    }

    fun startCal() {
        val b = _bat.value
        lastCalMs = System.currentTimeMillis()
        _cal.value = CalState(true, b.level, b.level, 0f, 0L, b.isCharging,
            if (b.isCharging) "正在记录充电积分，请保持充电至电量变化 >= 5%" else "正在记录放电积分，请正常使用至电量下降 >= 5%")
    }

    fun stopCal() {
        val s = _cal.value
        if (!s.running) return
        val dl = abs(s.curLv - s.startLv)
        val res = if (dl >= 3 && s.accMah > 20f) (s.accMah / (dl / 100f)).takeIf { it in 800f..15000f } else null
        if (res != null) prefs.edit().putFloat("cal_mah", res).apply()
        val msg = when {
            res != null -> "校准完成！变化 ${dl}%，积分 ${s.accMah.toInt()} mAh，真实容量约 ${res.toInt()} mAh"
            dl < 3 -> "电量仅变化 ${dl}%（需 >= 3%），未更新记录"
            else -> "采样电流过小，未完成估算"
        }
        _cal.value = s.copy(running = false, note = msg)
        _cap.value = readCapacity(_bat.value)
    }

    fun saveDesignMah(v: Float?) {
        if (v == null || v < 500f) prefs.edit().remove("design_mah").apply()
        else prefs.edit().putFloat("design_mah", v).apply()
        _cap.value = readCapacity(_bat.value)
    }

    private fun checkUsagePerm(): Boolean {
        val ops = ctx.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val m = if (Build.VERSION.SDK_INT >= 29) ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.packageName)
        else @Suppress("DEPRECATION") ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.packageName)
        return m == AppOpsManager.MODE_ALLOWED
    }

    private fun readApps(baseMa: Float): List<AppUsage> {
        val usm = ctx.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
        val end = System.currentTimeMillis()
        val raw = usm.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, end - TimeUnit.HOURS.toMillis(24), end) ?: return emptyList()
        val agg = mutableMapOf<String, Long>()
        for (s in raw) if (s.totalTimeInForeground > 15000L && s.packageName != ctx.packageName) {
            agg[s.packageName] = (agg[s.packageName] ?: 0L) + s.totalTimeInForeground
        }
        if (agg.isEmpty()) return emptyList()
        val pkgMgr = ctx.packageManager
        val loadMa = baseMa.coerceIn(220f, 1200f)
        val rows = agg.map { (pkg, ms) ->
            val mins = ms / 60000f
            val name = runCatching { pkgMgr.getApplicationLabel(pkgMgr.getApplicationInfo(pkg, 0)).toString() }.getOrElse { pkg.substringAfterLast('.') }
            Triple(pkg, name, mins to (mins / 60f) * loadMa)
        }.sortedByDescending { it.third.second }.take(15)
        val total = rows.sumOf { it.third.second.toDouble() }.toFloat().coerceAtLeast(1f)
        return rows.map { (pkg, name, m) ->
            val p = (m.second / total) * 100f
            AppUsage(pkg, name, m.first, m.second, p, p >= 20f || m.first >= 90f)
        }
    }

    private fun readChip(): ChipInfo {
        val soc = if (Build.VERSION.SDK_INT >= 31) {
            listOfNotNull(Build.SOC_MANUFACTURER.takeIf { it != Build.UNKNOWN }, Build.SOC_MODEL.takeIf { it != Build.UNKNOWN }).joinToString(" ").ifBlank { Build.HARDWARE }
        } else Build.HARDWARE
        val cnt = Runtime.getRuntime().availableProcessors()
        var ok = false
        val cores = (0 until cnt).map { i ->
            val b = "/sys/devices/system/cpu/cpu$i"
            val on = readIntFile("$b/online")?.let { it == 1 } ?: true
            val cur = readIntFile("$b/cpufreq/scaling_cur_freq")?.div(1000)
            val max = readIntFile("$b/cpufreq/cpuinfo_max_freq")?.div(1000)
            val gov = readTxtFile("$b/cpufreq/scaling_governor") ?: "受限"
            if (cur != null) ok = true
            CoreInfo(i, on, cur, max, gov)
        }
        val tLv = if (Build.VERSION.SDK_INT >= 29) pm.currentThermalStatus else 0
        val tLbl = when (tLv) { 0 -> "正常（无降频）"; 1 -> "轻度温热"; 2 -> "中度发热"; 3 -> "严重发热（已降频）"; 4 -> "临界高温"; else -> "紧急过热" }
        val zones = File("/sys/class/thermal").listFiles { f -> f.name.startsWith("thermal_zone") }?.take(20)?.mapNotNull { z ->
            val name = readTxtFile("${z.absolutePath}/type") ?: return@mapNotNull null
            val raw = readIntFile("${z.absolutePath}/temp") ?: return@mapNotNull null
            val c = if (raw > 1000) raw / 1000f else raw.toFloat()
            val low = name.lowercase()
            if (c in 10f..115f && (low.contains("cpu") || low.contains("gpu") || low.contains("soc") || low.contains("batt") || low.contains("skin"))) name to c else null
        }?.sortedByDescending { it.second }?.take(6) ?: emptyList()

        val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val rTot = mi.totalMem / 1048576L
        val rUsed = (rTot - mi.availMem / 1048576L).coerceAtLeast(0L)
        val sf = StatFs(Environment.getDataDirectory().path)
        val sTot = sf.totalBytes / 1073741824f
        val sUsed = (sTot - sf.availableBytes / 1073741824f).coerceAtLeast(0f)
        return ChipInfo(soc, "${Build.BOARD}/${Build.HARDWARE}", Build.SUPPORTED_ABIS.joinToString(", "), cnt, cores, ok, tLv, tLbl, zones, rUsed, rTot, sUsed, sTot)
    }

    private fun analyze(b: BatteryTelemetry, c: CapacityReport, ch: ChipInfo, apps: List<AppUsage>, perm: Boolean): DiagReport {
        val list = mutableListOf<DrainIssue>()
        var score = 100
        if (!b.isCharging && b.powerWatts >= 5.5f) {
            score -= 22; list.add(DrainIssue("瞬时放电功率过高 (${"%.2f".format(b.powerWatts)} W)", "实时电流 ${abs(b.currentMa).toInt()} mA，可能存在高亮度、后台高频任务或弱信号搜网。", "降低亮度、清理高耗电后台或切至 Wi-Fi。", 2, Settings.ACTION_BATTERY_SAVER_SETTINGS, null, "省电设置"))
        } else if (!b.isCharging && b.powerWatts >= 3.2f) {
            score -= 10; list.add(DrainIssue("放电功率中等偏高 (${"%.2f".format(b.powerWatts)} W)", "放电电流 ${abs(b.currentMa).toInt()} mA，静置时偏高说明存在后台唤醒。", "将非核心应用设为后台受限。", 1, Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS, null, "电池优化"))
        }
        if (b.temperatureC >= 41f || ch.thermalLv >= 3) {
            score -= 20; list.add(DrainIssue("机身高温 (${"%.1f".format(b.tempC)}°C) 触发热降频", "高温会大幅增加芯片静态漏电并加速电池衰减。", "避免边充边玩，摘下厚重保护壳暂停高负载任务。", 2, Settings.ACTION_DISPLAY_SETTINGS, null, "显示设置"))
        }
        val hp = c.healthPct
        if (hp != null && hp < 80f) {
            score -= 20; list.add(DrainIssue("电池真实容量明显衰减 (${hp.toInt()}%)", "估算满充 ${c.effectiveMah?.toInt()} mAh，低于出厂 ${c.designMah.toInt()} mAh 的 80%。", "保持 20%~85% 浅充浅放，必要时更换原装电池。", 2))
        }
        val br = runCatching {
            val r = Settings.System.getInt(ctx.contentResolver, Settings.System.SCREEN_BRIGHTNESS)
            val m = when { r > 2047 -> 4095f; r > 255 -> 2047f; else -> 255f }
            (r / m * 100f).toInt().coerceIn(0, 100)
        }.getOrNull()
        val to = runCatching { Settings.System.getInt(ctx.contentResolver, Settings.System.SCREEN_OFF_TIMEOUT) / 1000 }.getOrNull()
        if (br != null && br >= 80) {
            score -= 10; list.add(DrainIssue("屏幕亮度偏高 ($br%)", "屏幕常为第一大耗电部件，高亮度下功耗非线性激增。", "开启自动亮度并启用深色模式。", 1, Settings.ACTION_DISPLAY_SETTINGS, null, "调整亮度"))
        }
        if (to != null && to >= 180) {
            score -= 6; list.add(DrainIssue("自动息屏时间过长 (${to / 60} 分钟)", "放置手机后无效亮屏时间过长。", "建议设为 30 秒或 1 分钟。", 1, Settings.ACTION_DISPLAY_SETTINGS, null, "息屏设置"))
        }
        if (!perm) {
            list.add(DrainIssue("未授予「应用使用情况」权限", "暂无法定位具体高耗电软件。", "点击去授权即可解锁 24 小时软件耗电排行。", 1, Settings.ACTION_USAGE_ACCESS_SETTINGS, null, "去授权"))
        } else apps.firstOrNull { it.high }?.let { top ->
            score -= 12; list.add(DrainIssue("高耗电软件：${top.name} (${top.pct.toInt()}%)", "近 24h 活跃 ${top.mins.toInt()} 分钟，估算耗电 ${top.mah.toInt()} mAh。", "进入应用详情将其电池策略改为「受限」。", 1, null, top.pkg, "管理应用"))
        }
        val net = runCatching {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val caps = cm.getNetworkCapabilities(cm.activeNetwork)
            when { caps == null -> "无网络"; caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"; caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "蜂窝移动数据"; else -> "其他" }
        }.getOrDefault("未知")
        if (list.isEmpty()) list.add(DrainIssue("整机功耗与硬件状态健康", "功率、温度与芯片温控均处于正常区间。", "可在电池页做一次完整充放电校准以追踪电池寿命。", 0))
        val sc = score.coerceIn(20, 100)
        val sum = when { sc >= 85 -> "续航状态优秀"; sc >= 65 -> "存在中度耗电诱因，建议优化"; else -> "检测到显著异常耗电或电池老化" }
        return DiagReport(sc, sum, list, br, to, pm.isPowerSaveMode, net)
    }

    fun exportReport(): String {
        val b = _bat.value; val c = _cap.value; val ch = _chip.value; val d = _diag.value
        return buildString {
            appendLine("# PowerLens 手机功耗诊断报告")
            appendLine("- 健康评分: ${d.score}/100 (${d.summary})")
            appendLine("- 实时功耗: ${"%.2f".format(b.powerWatts)} W | 电流 ${b.currentMa.toInt()} mA | 电压 ${b.voltageMv} mV | 温度 ${"%.1f".format(b.tempC)}°C")
            appendLine("- 电池容量: 估算 ${c.effectiveMah?.toInt() ?: "--"} mAh / 设计 ${c.designMah.toInt()} mAh (健康度 ${c.healthPct?.toInt() ?: "--"}%)")
            appendLine("- 芯片平台: ${ch.soc} (${ch.coreCount} 核) | 温控: ${ch.thermalLabel}")
            d.issues.forEachIndexed { i, x -> appendLine("${i + 1}. ${x.title} -> ${x.strategy}") }
        }
    }
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = AccentCyan, secondary = AccentEmerald, background = BgDeep, surface = SurfaceCard, onBackground = TextPrimary, onSurface = TextPrimary)) {
                PowerLensRoot()
            }
        }
    }
}

@Composable
private fun PowerLensRoot(vm: PowerViewModel = viewModel()) {
    var tab by remember { mutableIntStateOf(0) }
    val bat by vm.bat.collectAsState()
    val hist by vm.hist.collectAsState()
    val cap by vm.cap.collectAsState()
    val cal by vm.cal.collectAsState()
    val apps by vm.apps.collectAsState()
    val hasPerm by vm.hasPerm.collectAsState()
    val chip by vm.chip.collectAsState()
    val diag by vm.diag.collectAsState()
    val ctx = LocalContext.current

    Scaffold(
        containerColor = BgDeep,
        bottomBar = {
            NavigationBar(containerColor = SurfaceCard) {
                listOf("功耗" to Icons.Rounded.Bolt, "电池" to Icons.Rounded.BatteryChargingFull, "芯片" to Icons.Rounded.Memory, "诊断" to Icons.Rounded.HealthAndSafety)
                    .forEachIndexed { idx, (label, icon) ->
                        NavigationBarItem(selected = tab == idx, onClick = { tab = idx }, icon = { Icon(icon, label) }, label = { Text(label) })
                    }
            }
        }
    ) { pad ->
        Box(Modifier.fillMaxSize().padding(pad)) {
            when (tab) {
                0 -> PowerTab(bat, hist, apps, hasPerm, ctx)
                1 -> BatteryTab(bat, cap, cal, vm::startCal, vm::stopCal, vm::saveDesignMah)
                2 -> ChipTab(chip)
                3 -> DiagnoseTab(diag, vm::exportReport, ctx)
            }
        }
    }
}

@Composable
private fun WaveChart(samples: List<Float>, color: Color) {
    Canvas(Modifier.fillMaxWidth().height(120.dp)) {
        val w = size.width; val h = size.height
        for (i in 0..3) drawLine(Color.White.copy(0.08f), Offset(0f, h * i / 3f), Offset(w, h * i / 3f), 1.5f)
        if (samples.size < 2) return@Canvas
        val maxV = (samples.maxOrNull() ?: 5f).coerceAtLeast(2f) * 1.15f
        val step = w / (samples.size - 1)
        val lp = Path(); val fp = Path()
        samples.forEachIndexed { i, v ->
            val x = i * step; val y = h * (1f - (v / maxV).coerceIn(0f, 1f))
            if (i == 0) { lp.moveTo(x, y); fp.moveTo(x, h); fp.lineTo(x, y) } else { lp.lineTo(x, y); fp.lineTo(x, y) }
        }
        fp.lineTo(w, h); fp.close()
        drawPath(fp, Brush.verticalGradient(listOf(color.copy(0.35f), Color.Transparent)))
        drawPath(lp, color, style = Stroke(4f, cap = StrokeCap.Round))
    }
}

@Composable
private fun Gauge(progress: Float, title: String, sub: String, color: Color) {
    Box(contentAlignment = Alignment.Center, modifier = Modifier.size(124.dp)) {
        Canvas(Modifier.fillMaxSize()) {
            val s = 12.dp.toPx(); val sz = Size(size.width - s, size.height - s)
            drawArc(SurfaceCardAlt, 135f, 270f, false, Offset(s / 2, s / 2), sz, style = Stroke(s, cap = StrokeCap.Round))
            drawArc(color, 135f, 270f * progress.coerceIn(0f, 1f), false, Offset(s / 2, s / 2), sz, style = Stroke(s, cap = StrokeCap.Round))
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, color = color)
            Text(sub, style = MaterialTheme.typography.labelSmall, color = TextSecondary)
        }
    }
}

@Composable
private fun PowerTab(b: BatteryTelemetry, hist: List<Float>, apps: List<AppUsage>, perm: Boolean, ctx: Context) {
    val accent = when { b.isCharging -> AccentEmerald; b.powerWatts >= 5f -> AccentRose; b.powerWatts >= 3f -> AccentAmber; else -> AccentCyan }
    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { Spacer(Modifier.height(6.dp)); Text("实时功耗探针", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold) }
        item {
            Card(colors = CardDefaults.cardColors(SurfaceCard), shape = RoundedCornerShape(16.dp)) {
                Column(Modifier.padding(16.dp)) {
                    Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.Bottom) {
                        Column {
                            Text(if (b.isCharging) "实时充电功率" else "实时放电功率", style = MaterialTheme.typography.labelMedium, color = TextSecondary)
                            Text("${"%.2f".format(b.powerWatts)} W", style = MaterialTheme.typography.displaySmall, fontWeight = FontWeight.Bold, color = accent)
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            Text("${b.level}% · ${b.statusText}", fontWeight = FontWeight.SemiBold)
                            Text(b.plugText, style = MaterialTheme.typography.labelSmall, color = TextSecondary)
                        }
                    }
                    Spacer(Modifier.height(10.dp)); WaveChart(hist, accent); Spacer(Modifier.height(10.dp))
                    Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) { Text("电流", style = MaterialTheme.typography.labelSmall, color = TextSecondary); Text("${b.currentMa.toInt()} mA", fontWeight = FontWeight.SemiBold) }
                        Column(horizontalAlignment = Alignment.CenterHorizontally) { Text("电压", style = MaterialTheme.typography.labelSmall, color = TextSecondary); Text("${b.voltageMv} mV", fontWeight = FontWeight.SemiBold) }
                        Column(horizontalAlignment = Alignment.CenterHorizontally) { Text("温度", style = MaterialTheme.typography.labelSmall, color = TextSecondary); Text("${"%.1f".format(b.tempC)}°C", fontWeight = FontWeight.SemiBold) }
                        Column(horizontalAlignment = Alignment.CenterHorizontally) { Text("预估续航", style = MaterialTheme.typography.labelSmall, color = TextSecondary); Text(b.remainHours?.let { "${"%.1f".format(it)}h" } ?: "--", fontWeight = FontWeight.SemiBold) }
                    }
                }
            }
        }
        item { Text("近 24 小时软件功耗排行", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold) }
        if (!perm) {
            item {
                Card(colors = CardDefaults.cardColors(SurfaceCardAlt), shape = RoundedCornerShape(14.dp)) {
                    Column(Modifier.padding(16.dp)) {
                        Text("需开启「使用情况访问权限」以探知单软件耗电", color = AccentAmber, fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.height(8.dp))
                        Button(onClick = { ctx.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)) }) { Text("前往授权") }
                    }
                }
            }
        } else {
            items(apps, key = { it.pkg }) { app ->
                val c = if (app.high) AccentRose else AccentCyan
                Card(colors = CardDefaults.cardColors(SurfaceCard), shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth().clickable {
                    ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", app.pkg, null)))
                }) {
                    Column(Modifier.padding(14.dp)) {
                        Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
                            Column(Modifier.weight(1f)) {
                                Text(app.name, fontWeight = FontWeight.SemiBold)
                                Text("活跃 ${app.mins.toInt()} 分钟 · 点击管理电池策略", style = MaterialTheme.typography.labelSmall, color = TextSecondary)
                            }
                            Column(horizontalAlignment = Alignment.End) {
                                Text("${"%.1f".format(app.pct)}%", fontWeight = FontWeight.Bold, color = c)
                                Text("约 ${app.mah.toInt()} mAh", style = MaterialTheme.typography.labelSmall, color = TextSecondary)
                            }
                        }
                        Spacer(Modifier.height(6.dp))
                        LinearProgressIndicator(progress = { (app.pct / 100f).coerceIn(0.02f, 1f) }, modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)), color = c, trackColor = SurfaceCardAlt)
                    }
                }
            }
        }
        item { Spacer(Modifier.height(14.dp)) }
    }
}

@Composable
private fun BatteryTab(b: BatteryTelemetry, c: CapacityReport, cal: CalState, onStart: () -> Unit, onStop: () -> Unit, onSaveDesign: (Float?) -> Unit) {
    var dlg by remember { mutableStateOf(false) }
    var txt by remember(c.designMah) { mutableStateOf(c.designMah.toInt().toString()) }
    val hp = c.healthPct ?: 0f
    val col = when { hp >= 88f -> AccentEmerald; hp >= 80f -> AccentAmber; hp > 0f -> AccentRose; else -> AccentCyan }
    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { Spacer(Modifier.height(6.dp)); Text("电池真实容量与健康度", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold) }
        item {
            Card(colors = CardDefaults.cardColors(SurfaceCard), shape = RoundedCornerShape(16.dp)) {
                Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Gauge(hp / 100f, if (c.healthPct != null) "${hp.toInt()}%" else "--", "真实健康度", col)
                    Spacer(Modifier.width(14.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Text("估算满充: ${c.effectiveMah?.toInt() ?: "--"} mAh", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Text("出厂设计: ${c.designMah.toInt()} mAh${if (c.isCustom) " (手动)" else ""}", color = TextSecondary)
                        Text(c.note, style = MaterialTheme.typography.labelSmall, color = AccentCyan)
                        OutlinedButton(onClick = { dlg = true }) { Text("校准出厂容量") }
                    }
                }
            }
        }
        item {
            Card(colors = CardDefaults.cardColors(SurfaceCard), shape = RoundedCornerShape(16.dp)) {
                Column(Modifier.padding(16.dp)) {
                    Text("库仑积分充放电校准", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(6.dp)); Text(cal.note, style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                    if (cal.running) {
                        Spacer(Modifier.height(8.dp))
                        Text("电量: ${cal.startLv}% → ${cal.curLv}% | 积分: ${"%.1f".format(cal.accMah)} mAh | ${cal.sec}s", color = AccentEmerald)
                    }
                    Spacer(Modifier.height(10.dp))
                    Button(onClick = if (cal.running) onStop else onStart, colors = ButtonDefaults.buttonColors(if (cal.running) AccentRose else AccentCyan), modifier = Modifier.fillMaxWidth()) {
                        Text(if (cal.running) "结束并计算真实容量" else if (b.isCharging) "开始充电真实容量测试" else "开始放电真实容量测试")
                    }
                }
            }
        }
        item {
            Card(colors = CardDefaults.cardColors(SurfaceCard), shape = RoundedCornerShape(16.dp)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("底层硬件参数", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    listOf("系统健康" to b.healthText, "化学材质" to b.tech, "循环次数" to (b.cycles?.let { "$it 次" } ?: "系统未开放"), "实时电荷计数" to (b.chargeCounterMah?.let { "${it.toInt()} mAh" } ?: "不支持"), "电压 / 温度" to "${b.voltageMv} mV / ${"%.1f".format(b.tempC)}°C").forEach { (k, v) ->
                        Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) { Text(k, color = TextSecondary); Text(v, fontWeight = FontWeight.Medium) }
                    }
                }
            }
        }
    }
    if (dlg) AlertDialog(
        onDismissRequest = { dlg = false }, title = { Text("设置出厂设计容量 (mAh)") },
        text = { OutlinedTextField(txt, { txt = it.filter(Char::isDigit) }, label = { Text("例如 5000") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true) },
        confirmButton = { TextButton(onClick = { onSaveDesign(txt.toFloatOrNull()); dlg = false }) { Text("保存") } },
        dismissButton = { TextButton(onClick = { dlg = false }) { Text("取消") } }
    )
}

@Composable
private fun ChipTab(ch: ChipInfo) {
    val tc = when { ch.thermalLv >= 3 -> AccentRose; ch.thermalLv >= 2 -> AccentAmber; else -> AccentEmerald }
    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { Spacer(Modifier.height(6.dp)); Text("芯片运转与温控监控", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold) }
        item {
            Card(colors = CardDefaults.cardColors(SurfaceCard), shape = RoundedCornerShape(16.dp)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(ch.soc, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = AccentCyan)
                    Text("硬件: ${ch.board} · ${ch.coreCount} 核 | ABI: ${ch.abis}", style = MaterialTheme.typography.labelSmall, color = TextSecondary)
                    Text("系统温控: ${ch.thermalLabel}", color = tc, fontWeight = FontWeight.SemiBold)
                }
            }
        }
        item {
            Card(colors = CardDefaults.cardColors(SurfaceCard), shape = RoundedCornerShape(16.dp)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("CPU 各核心实时频率", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    if (!ch.freqOk) Text("当前系统 SELinux 限制非 Root 读取频点节点，温控与内存仍正常监控。", style = MaterialTheme.typography.bodySmall, color = AccentAmber)
                    ch.cores.forEach { core ->
                        val r = if (core.curMhz != null && core.maxMhz != null && core.maxMhz > 0) (core.curMhz.toFloat() / core.maxMhz).coerceIn(0.05f, 1f) else 0f
                        val c = when { r >= 0.85f -> AccentRose; r >= 0.55f -> AccentAmber; else -> AccentCyan }
                        Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
                            Text("CPU ${core.idx} (${core.gov})", style = MaterialTheme.typography.bodySmall)
                            Text(if (!core.online) "休眠" else if (core.curMhz != null) "${core.curMhz}/${core.maxMhz ?: "--"} MHz" else "受限", style = MaterialTheme.typography.bodySmall, color = c)
                        }
                        LinearProgressIndicator(progress = { r }, modifier = Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(3.dp)), color = c, trackColor = SurfaceCardAlt)
                    }
                }
            }
        }
        if (ch.zones.isNotEmpty()) item {
            Card(colors = CardDefaults.cardColors(SurfaceCard), shape = RoundedCornerShape(16.dp)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("热区传感器温度", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    ch.zones.forEach { (n, t) -> Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) { Text(n, style = MaterialTheme.typography.bodySmall, color = TextSecondary); Text("${"%.1f".format(t)}°C", color = if (t >= 50f) AccentRose else AccentEmerald) } }
                }
            }
        }
        item {
            Card(colors = CardDefaults.cardColors(SurfaceCard), shape = RoundedCornerShape(16.dp)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("内存与存储负载", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    val rr = if (ch.ramTotalMb > 0) ch.ramUsedMb.toFloat() / ch.ramTotalMb else 0f
                    Text("RAM: ${ch.ramUsedMb} / ${ch.ramTotalMb} MB (${(rr * 100).toInt()}%)", style = MaterialTheme.typography.bodySmall)
                    LinearProgressIndicator(progress = { rr }, modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)), color = AccentCyan, trackColor = SurfaceCardAlt)
                    val sr = if (ch.storageTotalGb > 0) ch.storageUsedGb / ch.storageTotalGb else 0f
                    Text("存储: ${"%.1f".format(ch.storageUsedGb)} / ${"%.1f".format(ch.storageTotalGb)} GB", style = MaterialTheme.typography.bodySmall)
                    LinearProgressIndicator(progress = { sr }, modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)), color = AccentEmerald, trackColor = SurfaceCardAlt)
                }
            }
        }
        item { Spacer(Modifier.height(14.dp)) }
    }
}

@Composable
private fun DiagnoseTab(d: DiagReport, onExport: () -> String, ctx: Context) {
    val sc = when { d.score >= 85 -> AccentEmerald; d.score >= 65 -> AccentAmber; else -> AccentRose }
    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Spacer(Modifier.height(6.dp))
            Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                Text("耗电原因分析与优化", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                OutlinedButton(onClick = {
                    val i = Intent(Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(Intent.EXTRA_TEXT, onExport()) }
                    ctx.startActivity(Intent.createChooser(i, "导出诊断报告"))
                }) { Text("导出报告") }
            }
        }
        item {
            Card(colors = CardDefaults.cardColors(SurfaceCard), shape = RoundedCornerShape(16.dp)) {
                Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Gauge(d.score / 100f, "${d.score}", "续航健康分", sc)
                    Spacer(Modifier.width(14.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Text(d.summary, fontWeight = FontWeight.Bold)
                        Text("网络: ${d.net} · 省电: ${if (d.powerSave) "开" else "关"}", style = MaterialTheme.typography.labelSmall, color = TextSecondary)
                        Text("亮度: ${d.brightPct?.let { "$it%" } ?: "--"} · 息屏: ${d.timeoutSec?.let { "${it}s" } ?: "--"}", style = MaterialTheme.typography.labelSmall, color = TextSecondary)
                    }
                }
            }
        }
        items(d.issues) { iss ->
            val bc = when (iss.level) { 2 -> AccentRose; 1 -> AccentAmber; else -> AccentEmerald }
            Card(colors = CardDefaults.cardColors(SurfaceCard), shape = RoundedCornerShape(14.dp)) {
                Column(Modifier.padding(14.dp)) {
                    Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
                        Text(iss.title, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                        Text(when (iss.level) { 2 -> "重点排查"; 1 -> "建议优化"; else -> "良好" }, style = MaterialTheme.typography.labelSmall, color = bc, fontWeight = FontWeight.Bold)
                    }
                    Spacer(Modifier.height(4.dp)); Text("原因：${iss.cause}", style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                    Spacer(Modifier.height(4.dp)); Text("策略：${iss.strategy}", style = MaterialTheme.typography.bodySmall, color = AccentCyan)
                    if (iss.action != null || iss.pkg != null) {
                        Spacer(Modifier.height(8.dp))
                        Button(onClick = {
                            val i = if (iss.pkg != null) Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", iss.pkg, null)) else Intent(iss.action)
                            runCatching { ctx.startActivity(i) }
                        }) { Text(iss.btnText) }
                    }
                }
            }
        }
        item { Spacer(Modifier.height(14.dp)) }
    }
}
