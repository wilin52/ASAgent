package com.wilin.asagent

import android.content.Intent
import android.net.Uri
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.Assume.assumeTrue

class EmbeddingDeviceTest {
    @Test fun benchmark() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(app.packageName.endsWith(".bench"))
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        val frozen = app.assets.open("place_holdout.json").use { digest.digest(it.readBytes()) }
        check(frozen.joinToString("") { "%02x".format(it) } == "ac5aba5e3033d461e68ffe27eb30ea4149b3085565a2738a5c415f8ad8054997")
        val blind = app.assets.open("place_blind.json").use { digest.digest(it.readBytes()) }
        check(blind.joinToString("") { "%02x".format(it) } == "2e57e880e582a55d89915ce3a73430d52cc71ae609d83a3bcd303a64db58fc91")
        val probe = app.assets.open("place_probe.json").use { digest.digest(it.readBytes()) }
        check(probe.joinToString("") { "%02x".format(it) } == "2932a8c3a4871a6ec5a7badb95d08dc7467f36e51016383b2ed79ac913f295fa")
        val model = File(app.cacheDir, "bge.gguf")
        assumeTrue(model.isFile)
        val engine = EmbeddingEngine(app)
        engine.configure(Uri.fromFile(model))
        check(engine.state.value.startsWith("已安装")) { engine.state.value }
        val power = InstrumentationRegistry.getArguments().getString("power", "true").toBoolean()
        val output = File(app.filesDir, "bench.txt")
        output.writeText("准备评测")
        val rounds = InstrumentationRegistry.getArguments().getString("rounds", "1").toInt()
        val compare = InstrumentationRegistry.getArguments().getString("compare", "false").toBoolean()
        val size = if (compare) 3 else 2
        val mode = if (compare) "threads" else "load"
        val csv = File(app.filesDir, "samples.csv")
        if (power) csv.writeText("window,round,$mode,ms,plugged,discharging,temp,voltageMv,currentUa,chargeUah,energyNwh,batches,completed\n")
        val runner = InstrumentationRegistry.getInstrumentation()
        val screen = if (power && compare) runner.startActivitySync(
            Intent(app, ComponentActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ) else null
        var label: TextView? = null
        screen?.let { activity ->
            runner.runOnMainSync {
                activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                label = TextView(activity).apply {
                    gravity = Gravity.CENTER
                    textSize = 19f
                    setBackgroundColor(0xff111827.toInt())
                    setTextColor(0xffffffff.toInt())
                    text = "准备功耗测试"
                    activity.setContentView(this)
                }
            }
        }
        fun show(message: String) {
            screen?.runOnUiThread { label?.text = message }
        }
        var count = 0
        val report = try {
            if (power && InstrumentationRegistry.getArguments().getString("unplug") == "true") {
                output.writeText("等待断电")
                show("等待断电 · 请按提示拔线")
                PowerMeasurement(app).awaitDischarge()
            }
            EmbeddingBenchmark(app, engine) { samples, batches ->
                val i = count++
                val value = if (compare) ThreadComparison.order(i / 3)[i % 3].toString()
                    else ((i % 2 == 1) != (i / 2 % 2 == 1)).toString()
                csv.appendText(samples.joinToString("\n", postfix = "\n") {
                    listOf(i, i / size + 1, value, it.ms, it.plugged, it.discharging, it.temp, it.voltageMv,
                        it.currentUa, it.chargeUah, it.energyNwh, batches, it.completed).joinToString(",")
                })
                output.writeText("已记录 $count/${rounds * size} 窗口")
            }.run(power, calibrate = true, rounds = rounds, compareThreads = compare) { progress ->
                show("功耗采样 · 已完成 $count / ${rounds * size}\n$progress")
            }
        } catch (e: Exception) {
            output.writeText("失败 · 已记录 $count 窗口 · ${e.javaClass.simpleName}")
            throw e
        } finally {
            screen?.let { activity -> runner.runOnMainSync { activity.finish() } }
        }
        if (power) check(count == size * rounds)
        output.writeText(report)
        check("BGE-small" in report)
        val reloaded = EmbeddingEngine(app)
        reloaded.restoreCalibration()
        check(reloaded.threshold.value == engine.threshold.value)
        val context = TaskContext(Preferences(places = mapOf("公司" to "南山科技园")))
        check(MemoryRetriever(reloaded).search("办公室", context).first().alias == "公司")
        val library = TaskContext(Preferences(places = mapOf("图书馆" to "市立图书馆")))
        check(MemoryRetriever(reloaded).search("借书的地方", library).first().alias == "图书馆")
        reloaded.resetThreshold()
        check(MemoryRetriever(reloaded).search("借书的地方", library).isEmpty())
        check(reloaded.threshold.value == ThresholdCalibration.DEFAULT)
    }
}
