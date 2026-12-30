package com.wilin.asagent

import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.Assume.assumeTrue

class EmbeddingDeviceTest {
    @Test fun benchmark() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(app.packageName.endsWith(".bench"))
        val model = File(app.cacheDir, "bge.gguf")
        assumeTrue(model.isFile)
        val engine = EmbeddingEngine(app)
        engine.configure(Uri.fromFile(model))
        check(engine.state.value.startsWith("已安装")) { engine.state.value }
        val power = InstrumentationRegistry.getArguments().getString("power", "true").toBoolean()
        val output = File(app.filesDir, "bench.txt")
        output.writeText("准备评测")
        if (power && InstrumentationRegistry.getArguments().getString("unplug") == "true") {
            output.writeText("等待断电")
            PowerMeasurement(app).awaitDischarge()
        }
        val rounds = InstrumentationRegistry.getArguments().getString("rounds", "1").toInt()
        val compare = InstrumentationRegistry.getArguments().getString("compare", "false").toBoolean()
        val samples = mutableListOf<List<BatteryPoint>>()
        val report = EmbeddingBenchmark(app, engine) { samples.add(it) }.run(power, calibrate = true, rounds = rounds, compareThreads = compare) {}
        if (power) {
            check(samples.size == (if (compare) 3 else 2) * rounds)
            File(app.filesDir, "samples.csv").printWriter().use { writer ->
                val size = if (compare) 3 else 2
                val mode = if (compare) "threads" else "load"
                writer.println("window,round,$mode,ms,plugged,discharging,temp,voltageMv,currentUa,chargeUah,energyNwh")
                samples.forEachIndexed { i, points -> points.forEach {
                    val value = if (compare) ThreadComparison.order(i / 3)[i % 3].toString()
                        else ((i % 2 == 1) != (i / 2 % 2 == 1)).toString()
                    writer.println(listOf(i, i / size + 1, value, it.ms, it.plugged, it.discharging, it.temp, it.voltageMv,
                        it.currentUa, it.chargeUah, it.energyNwh).joinToString(","))
                } }
            }
        }
        File(app.filesDir, "bench.txt").writeText(report)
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
