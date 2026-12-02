package com.example.shizukukeypad

import rikka.shizuku.Shizuku

/**
 * 旁听所有「有按键能力」的输入设备：物理键盘、手柄（含十字键/肩键/摇杆按钮）。
 *
 * 和 [EvdevTouch] 一样走 `getevent`，同样**只读不消费**：系统照常把事件送给游戏，
 * 我们只是同时看见。所以它不会抢输入，也不会和系统输入法/游戏内绑定冲突
 * ——反过来说，如果游戏自己也绑了这个键，会出现「一次按键、两处响应」，
 * 这是旁听方案的固有限制，不是 bug。
 *
 * 事件用的名字直接取 getevent 打印的符号名（KEY_A / BTN_SOUTH / KEY_ESC），
 * 不自己维护键值表：内核和 getevent 改了名，我们跟着变，不用改代码。
 */
object EvdevInput {

    fun interface Listener {
        fun onKey(path: String, device: String, key: String, down: Boolean)
    }

    /** 正常分派：命中的映射点/按键 */
    @Volatile
    var listener: Listener? = null

    /** 摇杆/十字键的模拟轴：code 是 ABS_X / ABS_RY / ABS_HAT0X 这类，value 已归一化到 -1..1 */
    fun interface AxisListener {
        fun onAxis(path: String, device: String, code: String, value: Float)
    }

    @Volatile
    var axisListener: AxisListener? = null

    /** 学习态：用户在对话框里点「按一下要绑的键」，这里收到第一个按下的键 */
    @Volatile
    var capture: Listener? = null

    @Volatile
    var status: ((String) -> Unit)? = null

    @Volatile
    var lastError: String = ""
        private set

    /** 发现的设备清单，形如 `键盘 /dev/input/event3`，给设置页显示用 */
    @Volatile
    var devices: List<String> = emptyList()
        private set

    @Volatile
    var running = false
        private set

    private var proc: Process? = null
    private var thread: Thread? = null

    @Volatile
    private var generation = 0

    fun isRunning(): Boolean = running

    @Synchronized
    fun start() {
        if (running && thread?.isAlive == true) return
        running = true
        lastError = ""
        val myGen = ++generation
        val t = Thread({ runLoop(myGen) }, "evdev-input")
        t.isDaemon = true
        thread = t
        t.start()
    }

    @Synchronized
    fun stop() {
        generation++
        running = false
        runCatching { proc?.destroy() }
        proc = null
        thread = null
        devices = emptyList()
    }

    private const val KIND_KEYBOARD = 1
    private const val KIND_GAMEPAD = 2

    private class Dev(
        val path: String,
        val name: String,
        val kind: Int,
        val axes: Map<String, Pair<Float, Float>> = emptyMap()
    )

    /** 以 shell 身份启动进程。Shizuku.newProcess 是私有方法，只能反射调用。 */
    private fun shellProcess(cmd: String): Process {
        val args = arrayOf("sh", "-c", cmd)
        val cls = Shizuku::class.java
        val m = cls.getDeclaredMethod(
            "newProcess",
            Array<String>::class.java,
            Array<String>::class.java,
            String::class.java
        )
        m.isAccessible = true
        val result = try {
            m.invoke(null, args, null, null)
        } catch (t: Throwable) {
            val f = cls.getDeclaredField("INSTANCE").apply { isAccessible = true }
            m.invoke(f.get(null), args, null, null)
        }
        return result as Process
    }

    private val lineRe =
        Regex("""^(/dev/input/event\d+):\s+(EV_\w+)\s+(\S+)\s+(\S+)\s+([0-9a-fA-F]+)""")

    private val nameRe = Regex("""name:\s*"(.*)"""")

    private val listMarker = "---LIVE---"

    /** 手柄特征键：有这个就不是键盘 */
    private val padKeys = setOf(
        "BTN_GAMEPAD", "BTN_SOUTH", "BTN_A", "BTN_TRIGGER", "BTN_TRIGGER_HAPPY1", "BTN_THUMBL"
    )

    /** `ABS_X : value 0, min -32768, max 32767, ...` → 名字与取值范围 */
    private val absRe =
        Regex("""(ABS_[A-Z0-9_]+)\s*:\s*value\s+-?\d+,\s*min\s+(-?\d+),\s*max\s+(-?\d+)""")

    private fun parseAxes(raw: String): Map<String, Pair<Float, Float>> {
        val out = HashMap<String, Pair<Float, Float>>()
        absRe.findAll(raw).forEach { m ->
            out[m.groupValues[1]] = m.groupValues[2].toFloat() to m.groupValues[3].toFloat()
        }
        return out
    }

    private fun parseDevices(text: String): List<Dev> {
        val out = ArrayList<Dev>()
        val blocks = text.split("add device")
        for (raw in blocks.drop(1)) {
            val path = raw.substringBefore('\n').substringAfterLast(':').trim()
            if (!path.startsWith("/dev/input/event")) continue
            val name = nameRe.find(raw)?.groupValues?.get(1) ?: path
            // 能力表里 KEY 那一行（可能换行续写）：取到下一个「XXX (000x):」为止
            val keysStart = raw.indexOf("KEY (0001):")
            if (keysStart < 0) continue
            val after = raw.substring(keysStart + "KEY (0001):".length)
            val tokens = ArrayList<String>()
            var running = true
            for (line in after.lineSequence()) {
                val t = line.trim()
                if (t.isEmpty()) continue
                if (Regex("""^[A-Z_]+ \([0-9a-f]{4}\):""").containsMatchIn(t)) {
                    // 下一类能力（ABS/REL/SW…）开始，KEY 列结束
                    if (!t.startsWith("KEY")) running = false
                    if (!running) break
                    continue
                }
                if (t.startsWith("add device")) break
                tokens.addAll(t.split(Regex("\\s+")))
            }
            val keySet = tokens.toSet()
            if (keySet.isEmpty()) continue
            val isPad = keySet.any { it in padKeys }
            val axes = parseAxes(raw)
            val hasStick = axes.containsKey("ABS_X") || axes.containsKey("ABS_RX") ||
                axes.containsKey("ABS_HAT0X")
            when {
                isPad -> out.add(Dev(path, name, KIND_GAMEPAD, axes))
                // 有摇杆轴的也当手柄收（有些国产手柄不报 BTN_GAMEPAD）
                hasStick && !keySet.contains("BTN_TOUCH") ->
                    out.add(Dev(path, name, KIND_GAMEPAD, axes))
                // 只有 BTN_TOUCH 的是触摸屏，跳过
                keySet.any { it.startsWith("KEY_") } && keySet.size >= 4 ->
                    out.add(Dev(path, name, KIND_KEYBOARD, axes))
                else -> Unit
            }
        }
        return out
    }

    private fun runLoop(myGen: Int) {
        var p: Process? = null
        try {
            p = shellProcess("getevent -lp 2>&1; echo $listMarker; getevent -lt 2>&1")
            proc = p
            var devs: List<Dev> = emptyList()
            var live = false
            val info = StringBuilder()
            val reader = p.inputStream.bufferedReader()
            while (true) {
                val line = reader.readLine() ?: break
                if (myGen != generation) break
                if (!live) {
                    if (line.contains(listMarker)) {
                        devs = parseDevices(info.toString())
                        devices = devs.map {
                            (if (it.kind == KIND_GAMEPAD) "手柄 " else "键盘 ") + it.path + " · " + it.name
                        }
                        status?.invoke("devices=${devs.size} ${devices.joinToString(" | ")}")
                        live = true
                    } else {
                        info.append(line).append('\n')
                    }
                    continue
                }
                val m = lineRe.find(line) ?: continue
                val path = m.groupValues[1]
                val dev = devs.firstOrNull { it.path == path } ?: continue
                if (m.groupValues[2] == "EV_ABS") {
                    val code = m.groupValues[3]
                    if (!code.startsWith("ABS_")) continue
                    val rawV = m.groupValues[5].toLong(16).toInt()
                    val range = dev.axes[code]
                    val norm = if (range != null && range.second > range.first) {
                        ((rawV - range.first) / (range.second - range.first)) * 2f - 1f
                    } else {
                        rawV.toFloat().coerceIn(-1f, 1f)
                    }
                    runCatching { axisListener?.onAxis(path, dev.name, code, norm.coerceIn(-1f, 1f)) }
                    continue
                }
                if (m.groupValues[2] != "EV_KEY") continue
                val key = m.groupValues[3]
                val token = m.groupValues[4]
                val down = when (token) {
                    "DOWN" -> true
                    "UP" -> false
                    "REPEAT" -> continue
                    else -> (m.groupValues[5].toLong(16) and 0xff) == 1L
                }
                // 触摸屏那些 BTN_TOUCH / BTN_TOOL_* 不属于「按键输入」，直接忽略
                if (key.startsWith("BTN_TOOL") || key == "BTN_TOUCH") continue
                runCatching { capture?.onKey(path, dev.name, key, down) }
                runCatching { listener?.onKey(path, dev.name, key, down) }
            }
            if (myGen == generation) status?.invoke("stream ended")
        } catch (t: Throwable) {
            lastError = "${t.javaClass.simpleName}: ${t.message}"
            status?.invoke("ERR $lastError")
        } finally {
            runCatching { p?.destroy() }
            if (myGen == generation) {
                running = false
                proc = null
            }
        }
    }

    /** key 符号名 → 给人看的名字（只做常见的美化，认不出来就原样显示） */
    fun prettyName(key: String): String = when {
        key.startsWith("KEY_") -> key.removePrefix("KEY_")
        key == "BTN_SOUTH" || key == "BTN_A" -> "手柄 A"
        key == "BTN_EAST" || key == "BTN_B" -> "手柄 B"
        key == "BTN_NORTH" || key == "BTN_X" -> "手柄 X"
        key == "BTN_WEST" || key == "BTN_Y" -> "手柄 Y"
        key == "BTN_TL" -> "手柄 L1"
        key == "BTN_TR" -> "手柄 R1"
        key == "BTN_TL2" -> "手柄 L2"
        key == "BTN_TR2" -> "手柄 R2"
        key == "BTN_START" -> "手柄 Start"
        key == "BTN_SELECT" -> "手柄 Select"
        key == "BTN_THUMBL" -> "手柄 L3"
        key == "BTN_THUMBR" -> "手柄 R3"
        key == "BTN_DPAD_UP" -> "手柄 十字上"
        key == "BTN_DPAD_DOWN" -> "手柄 十字下"
        key == "BTN_DPAD_LEFT" -> "手柄 十字左"
        key == "BTN_DPAD_RIGHT" -> "手柄 十字右"
        else -> key
    }
}
