package com.example.shizukukeypad

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.util.Log
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuBinderWrapper
import rikka.shizuku.SystemServiceHelper
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method

/**
 * 通过 Shizuku（shell 身份）调用隐藏服务 IInputManager.injectInputEvent 注入事件。
 *
 * 关键点：
 * 1. 同步模式 INJECT_INPUT_EVENT_MODE_WAIT_FOR_FINISH(1)：能拿到系统真实返回值。
 * 2. 键盘事件与系统 input keyevent 完全一致：SOURCE_KEYBOARD + flags 0。
 * 3. 修饰键（Shift/Ctrl/Alt）按住时，后续按键事件会带上对应 metaState。
 * 4. 触摸事件坐标就是屏幕真实坐标；多点触控共用一条指针流，每次按下分配独立 pointerId。
 */
object ShizukuInjector {

    /**
     * IInputManager.injectInputEvent 的三个模式：
     *   ASYNC(0)              —— 入队就返回，不等待系统分发，鼠标悬停这类高频事件用它，
     *                            低版本单次注入十几毫秒也不会把节拍线程堵住。
     *   WAIT_FOR_FINISH(1)    —— 等到目标应用处理完，能拿到真实结果（按键/按下抬起用）。
     *   WAIT_FOR_RESULT(2)    —— 等到事件分发出去，不等到消费（"先悬停再按键"的定序用）。
     */
    private const val MODE_ASYNC = 0
    private const val MODE_WAIT_FOR_FINISH = 1
    private const val MODE_WAIT_FOR_RESULT = 2
    private const val TAG = "ShizukuInjector"

    private var inputManager: Any? = null
    private var injectMethod: Method? = null
    private val heldKeys = linkedSetOf<Int>()
    private val downTimes = HashMap<Int, Long>()

    @Volatile
    private var lastErrorRes: Int = 0

    @Volatile
    private var lastErrorArgs: List<String> = emptyList()

    fun lastErrorText(ctx: Context): String =
        if (lastErrorRes == 0) "" else ctx.getString(lastErrorRes, *lastErrorArgs.toTypedArray())

    private fun setError(res: Int, vararg args: String) {
        lastErrorRes = res
        lastErrorArgs = args.toList()
    }

    @Volatile
    var ready: Boolean = false
        private set

    @Synchronized
    fun reset() {
        inputManager = null
        injectMethod = null
        heldKeys.clear()
        downTimes.clear()
        activePointers.clear()
        gestureDownTime = 0L
        nextPointerId = 0
        fingerId = -1
        fingerWatchdog.removeCallbacks(fingerIdleTick)
        hoverActive = false
        lastMouseDiag = ""
        ready = false
        lastErrorRes = 0
        lastErrorArgs = emptyList()
    }

    /** 建立到 IInputManager 的远程代理 */
    @Synchronized
    private fun ensureReady(): Boolean {
        if (injectMethod != null) return true
        lastErrorRes = 0
        try {
            if (!Shizuku.pingBinder()) {
                setError(R.string.injector_shizuku_not_connected)
                return false
            }
            val binder: IBinder = SystemServiceHelper.getSystemService("input")
                ?: run {
                    setError(R.string.injector_no_input_service)
                    return false
                }
            val stub = Class.forName("android.hardware.input.IInputManager\$Stub")
            val asInterface = stub.getMethod("asInterface", IBinder::class.java)
            val manager = asInterface.invoke(null, ShizukuBinderWrapper(binder))
                ?: run {
                    setError(R.string.injector_as_interface_null)
                    return false
                }
            val method = try {
                Class.forName("android.hardware.input.IInputManager")
                    .getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType)
            } catch (t: Throwable) {
                // 部分 ROM 的接口类不可见，退回代理实例自己的方法
                manager.javaClass.getMethod(
                    "injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType
                )
            }
            inputManager = manager
            injectMethod = method
            ready = true
            return true
        } catch (t: Throwable) {
            setError(R.string.injector_init_failed, t.javaClass.simpleName, t.message ?: "")
            ready = false
            return false
        }
    }

    private fun inject(event: InputEvent): Boolean = injectMode(event, MODE_WAIT_FOR_FINISH)

    /** 异步注入：只保证事件进了系统队列，返回 false 表示连队列都没进去 */
    private fun injectAsync(event: InputEvent): Boolean = injectMode(event, MODE_ASYNC)

    /** 只等「已分发」：不等应用消费完，既有系统回执又不会被忙的应用拖成假失败 */
    private fun injectResult(event: InputEvent): Boolean = injectMode(event, MODE_WAIT_FOR_RESULT)

    private fun injectMode(event: InputEvent, mode: Int): Boolean {
        if (!ensureReady()) return false
        return try {
            val accepted = injectMethod!!.invoke(inputManager, event, mode) as? Boolean ?: false
            if (!accepted && mode != MODE_ASYNC) setError(R.string.injector_rejected)
            accepted
        } catch (t: Throwable) {
            val cause = (t as? InvocationTargetException)?.targetException ?: t
            setError(R.string.injector_exception, cause.javaClass.simpleName, cause.message ?: "")
            false
        } finally {
            if (event is MotionEvent) event.recycle()
        }
    }

    // ==================== 键盘 ====================

    private fun metaFor(keyCode: Int): Int = when (keyCode) {
        KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_SHIFT_RIGHT -> KeyEvent.META_SHIFT_ON
        KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_CTRL_RIGHT -> KeyEvent.META_CTRL_ON
        KeyEvent.KEYCODE_ALT_LEFT, KeyEvent.KEYCODE_ALT_RIGHT -> KeyEvent.META_ALT_ON
        KeyEvent.KEYCODE_META_LEFT, KeyEvent.KEYCODE_META_RIGHT -> KeyEvent.META_META_ON
        else -> 0
    }

    private fun currentMeta(): Int {
        var meta = 0
        heldKeys.forEach { meta = meta or metaFor(it) }
        return meta
    }

    private fun keyEvent(
        keyCode: Int,
        action: Int,
        repeat: Int,
        metaState: Int,
        downTime: Long
    ): KeyEvent {
        val now = SystemClock.uptimeMillis()
        // 与系统 /system/bin/input keyevent 生成的完全一致：
        // source 固定 SOURCE_KEYBOARD，flags 为 0，deviceId 为 VIRTUAL_KEYBOARD。
        // 之前把方向键标成 SOURCE_DPAD 会让不少应用把它当手柄事件直接过滤掉。
        return KeyEvent(
            downTime, now, action, keyCode, repeat,
            metaState, KeyCharacterMap.VIRTUAL_KEYBOARD, 0,
            0, InputDevice.SOURCE_KEYBOARD
        )
    }

    /** 按下。重复按下同一键会带 repeat 计数。extraMeta 用于注入上档符号（Shift+数字） */
    @Synchronized
    fun keyDown(keyCode: Int, extraMeta: Int = 0): Boolean {
        val first = heldKeys.add(keyCode)
        val now = SystemClock.uptimeMillis()
        val downTime = if (first) now else (downTimes[keyCode] ?: now)
        downTimes[keyCode] = downTime
        val meta = currentMeta() or extraMeta
        return inject(keyEvent(keyCode, KeyEvent.ACTION_DOWN, if (first) 0 else 1, meta, downTime))
    }

    /** 抬起。metaState 用抬起前的状态（修饰键抬起时自身也算在内） */
    @Synchronized
    fun keyUp(keyCode: Int, extraMeta: Int = 0): Boolean {
        val meta = currentMeta() or extraMeta
        heldKeys.remove(keyCode)
        val now = SystemClock.uptimeMillis()
        val downTime = downTimes.remove(keyCode) ?: now
        return inject(keyEvent(keyCode, KeyEvent.ACTION_UP, 0, meta, downTime))
    }

    /**
     * 逐字打字：把一段文本变成真实的按键事件打进去。
     *
     * 为什么要有这个：很多游戏不认粘贴（甚至不认输入法提交），但认键盘按键。
     * 所以这里不写剪贴板、不提交文本，而是把每个字符翻成 KeyCode 一按一抬，
     * 打得跟人手敲键盘一模一样，目标那边看到的就是「有人在打字」。
     *
     * 只覆盖英文键盘能打出来的东西：字母、数字、空格、回车和英文标点。
     * 中文没法用按键表示，直接跳过并计数返回。
     */
    fun typeText(text: String, gapMs: Long = 45L): Pair<Int, Int> {
        var sent = 0
        var skipped = 0
        for (c in text) {
            val k = charToKey(c)
            if (k == null) {
                skipped++
                continue
            }
            val (code, shift) = k
            val meta = if (shift) android.view.KeyEvent.META_SHIFT_ON else 0
            keyDown(code, meta)
            SystemClock.sleep(12L)
            keyUp(code, meta)
            sent++
            SystemClock.sleep(gapMs)
        }
        releaseAll()
        return sent to skipped
    }

    /** 字符 → (KeyCode, 是否要按住 Shift) */
    private fun charToKey(c: Char): Pair<Int, Boolean>? {
        fun kc(v: Int): Int = v
        return when {
            c in 'a'..'z' -> android.view.KeyEvent.KEYCODE_A + (c - 'a') to false
            c in 'A'..'Z' -> android.view.KeyEvent.KEYCODE_A + (c - 'A') to true
            c in '0'..'9' -> android.view.KeyEvent.KEYCODE_0 + (c - '0') to false
            c == ' ' -> android.view.KeyEvent.KEYCODE_SPACE to false
            c == '\n' -> android.view.KeyEvent.KEYCODE_ENTER to false
            c == '\t' -> android.view.KeyEvent.KEYCODE_TAB to false
            else -> when (c) {
                '`' -> android.view.KeyEvent.KEYCODE_GRAVE to false
                '~' -> android.view.KeyEvent.KEYCODE_GRAVE to true
                '-' -> android.view.KeyEvent.KEYCODE_MINUS to false
                '_' -> android.view.KeyEvent.KEYCODE_MINUS to true
                '=' -> android.view.KeyEvent.KEYCODE_EQUALS to false
                '+' -> android.view.KeyEvent.KEYCODE_EQUALS to true
                '[' -> android.view.KeyEvent.KEYCODE_LEFT_BRACKET to false
                '{' -> android.view.KeyEvent.KEYCODE_LEFT_BRACKET to true
                ']' -> android.view.KeyEvent.KEYCODE_RIGHT_BRACKET to false
                '}' -> android.view.KeyEvent.KEYCODE_RIGHT_BRACKET to true
                '\\' -> android.view.KeyEvent.KEYCODE_BACKSLASH to false
                '|' -> android.view.KeyEvent.KEYCODE_BACKSLASH to true
                ';' -> android.view.KeyEvent.KEYCODE_SEMICOLON to false
                ':' -> android.view.KeyEvent.KEYCODE_SEMICOLON to true
                '\'' -> android.view.KeyEvent.KEYCODE_APOSTROPHE to false
                '"' -> android.view.KeyEvent.KEYCODE_APOSTROPHE to true
                ',' -> android.view.KeyEvent.KEYCODE_COMMA to false
                '<' -> android.view.KeyEvent.KEYCODE_COMMA to true
                '.' -> android.view.KeyEvent.KEYCODE_PERIOD to false
                '>' -> android.view.KeyEvent.KEYCODE_PERIOD to true
                '/' -> android.view.KeyEvent.KEYCODE_SLASH to false
                '?' -> android.view.KeyEvent.KEYCODE_SLASH to true
                '\u001b' -> android.view.KeyEvent.KEYCODE_ESCAPE to false
                else -> null
            }
        }
    }

    /** 松手/退出时兜底，避免修饰键卡住 */
    @Synchronized
    fun releaseAll() {
        heldKeys.toList().forEach { keyUp(it) }
    }

    // ==================== 触摸（多点触控） ====================

    /** 当前按下的所有触点：pointerId -> [x, y] */
    private val activePointers = LinkedHashMap<Int, FloatArray>()
    private var gestureDownTime = 0L
    private var nextPointerId = 0

    private fun multiTouchEvent(action: Int, eventTime: Long): MotionEvent? {
        if (activePointers.isEmpty()) return null
        val ids = activePointers.keys.toList()
        val props = Array(ids.size) { i ->
            MotionEvent.PointerProperties().apply {
                id = ids[i]
                toolType = MotionEvent.TOOL_TYPE_FINGER
            }
        }
        val coords = Array(ids.size) { i ->
            val p = activePointers[ids[i]]!!
            MotionEvent.PointerCoords().apply {
                x = p[0]
                y = p[1]
                pressure = if (action == MotionEvent.ACTION_UP) 0f else 1f
                size = 1f
            }
        }
        return MotionEvent.obtain(
            gestureDownTime, eventTime, action, ids.size,
            props, coords, 0, 0, 1f, 1f, 0, 0,
            InputDevice.SOURCE_TOUCHSCREEN, 0
        )
    }

    /**
     * 按下屏幕坐标，返回本次触点的 pointerId。
     * 多点同时按下时，后按的手指用 ACTION_POINTER_DOWN，游戏能识别为真正的多指操作。
     */
    @Synchronized
    fun touchDown(x: Float, y: Float): Int {
        if (activePointers.isEmpty()) {
            gestureDownTime = SystemClock.uptimeMillis()
            nextPointerId = 0
        }
        val id = nextPointerId++
        activePointers[id] = floatArrayOf(x, y)
        val index = activePointers.size - 1
        val action = if (index == 0) {
            MotionEvent.ACTION_DOWN
        } else {
            MotionEvent.ACTION_POINTER_DOWN or (index shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
        }
        multiTouchEvent(action, SystemClock.uptimeMillis())?.let { inject(it) }
        return id
    }

    @Synchronized
    fun touchMove(id: Int, x: Float, y: Float): Boolean {
        val p = activePointers[id] ?: return false
        p[0] = x
        p[1] = y
        val event = multiTouchEvent(MotionEvent.ACTION_MOVE, SystemClock.uptimeMillis())
        return event != null && inject(event)
    }

    @Synchronized
    fun touchUp(id: Int): Boolean {
        if (!activePointers.containsKey(id)) return false
        val index = activePointers.keys.indexOf(id)
        val action = if (activePointers.size == 1) {
            MotionEvent.ACTION_UP
        } else {
            MotionEvent.ACTION_POINTER_UP or (index shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
        }
        val event = multiTouchEvent(action, SystemClock.uptimeMillis())
        activePointers.remove(id)
        val ok = if (event != null) inject(event) else false
        if (activePointers.isEmpty()) gestureDownTime = 0L
        return ok
    }

    @Synchronized
    fun releaseAllTouches() {
        if (activePointers.isEmpty()) return
        val event = multiTouchEvent(MotionEvent.ACTION_CANCEL, SystemClock.uptimeMillis())
        activePointers.clear()
        gestureDownTime = 0L
        event?.let { inject(it) }
    }

    // ==================== 单点触摸 ====================

    /** 在屏幕坐标 (x, y) 点按一次（原生手游兼容性最好），holdMs > 40 即为长按 */
    fun tap(x: Float, y: Float, holdMs: Long = 40L): Boolean {
        val id = touchDown(x, y)
        if (holdMs > 0) SystemClock.sleep(holdMs)
        return touchUp(id)
    }

    /** 从 (x, y) 滑动到 (x + dx, y + dy)，用于滚轮/翻页 */
    fun swipe(x: Float, y: Float, dx: Float, dy: Float, durationMs: Int = 240): Boolean {
        val id = touchDown(x, y)
        var ok = true
        val steps = 12
        for (i in 1..steps) {
            SystemClock.sleep((durationMs / steps).toLong())
            ok = touchMove(id, x + dx * i / steps, y + dy * i / steps) && ok
        }
        ok = touchUp(id) && ok
        return ok
    }

    // ==================== 鼠标 ====================

    private var mouseDownTime = 0L


    /** 指针是否已经在系统里"悬停"过（低版本没有这层状态时按键事件会被直接丢掉） */
    private var hoverActive = false

    /** 最近一次鼠标注入的过程记录：失败时拼进提示，方便在低版本机型上一眼定位 */
    @Volatile
    var lastMouseDiag: String = ""
        private set

    private fun diag(text: String) {
        lastMouseDiag = text
        Log.i(TAG, "mouse: $text")
    }

    /**
     * 悬停事件用 downTime = 0、pressure = 0 —— 这是真实鼠标悬停事件的样子。
     * 早先按"按下"的写法造悬停事件，Android 12/13 的 InputDispatcher 会认为
     * 事件状态自相矛盾，直接丢弃，表现就是光标不动或移动一顿一顿。
     */
    private fun mouseEvent(
        action: Int,
        x: Float,
        y: Float,
        buttonState: Int,
        downTime: Long,
        eventTime: Long,
        vScroll: Float = 0f,
        hover: Boolean = false,
        actionButton: Int = 0,
        relX: Float = 0f,
        relY: Float = 0f
    ): MotionEvent {
        val props = MotionEvent.PointerProperties().apply {
            id = 0
            toolType = MotionEvent.TOOL_TYPE_MOUSE
        }
        val coords = MotionEvent.PointerCoords().apply {
            this.x = x
            this.y = y
            pressure = if (hover) 0f else 1f
            size = if (hover) 0f else 1f
            if (vScroll != 0f) setAxisValue(MotionEvent.AXIS_VSCROLL, vScroll)
            // 真鼠标在系统里是「相对输入 + 系统自己维护绝对光标」：
            // 只有带上 AXIS_RELATIVE，pointer capture 的应用（Winlator/盖世游戏这类
            // Wine 模拟器、Moonlight 这类串流客户端）才认得出这是一次移动。
            // 不带的话它们读到的 relX/relY 恒为 0 —— 表现就是「光标不跟 / 顿跳」。
            // 相对轴是 API 28 才有的；26/27 上这两个 axis 不存在，写了也只是被忽略，
            // 但为了不留隐患，老系统直接跳过（那时靠绝对坐标就够）。
            if (Build.VERSION.SDK_INT >= 28) {
                if (relX != 0f) setAxisValue(MotionEvent.AXIS_RELATIVE_X, relX)
                if (relY != 0f) setAxisValue(MotionEvent.AXIS_RELATIVE_Y, relY)
            }
        }
        val ev = MotionEvent.obtain(
            if (hover) 0L else downTime, eventTime, action, 1,
            arrayOf(props), arrayOf(coords),
            0, buttonState, 1f, 1f, 0, 0,
            InputDevice.SOURCE_MOUSE, 0
        )
        // 只有 buttonState 不够：串流/游戏/桌面类应用多数用 getActionButton()
        // 判断"哪个键按下去 / 哪个键松开"。这个字段只能反射补（注入在 shell 进程里跑，
        // 不受应用层隐藏 API 限制）；补不上就算了，不影响本来能用的场景。
        if (!hover && actionButton != 0) {
            runCatching {
                val f = MotionEvent::class.java.getDeclaredField("mActionButton")
                f.isAccessible = true
                f.setInt(ev, actionButton)
            }
        }
        return ev
    }

    /** 上一次「已发出」的指针绝对位置，用来算这一发要带的相对位移 */
    private var relAnchorX = Float.NaN
    private var relAnchorY = Float.NaN

    /**
     * 真鼠标语义：算出这一发要带的相对位移，同时把锚点推到新位置。
     * 第一发没有参照（NaN）时给 0，避免把「光标刚出现」当成一次巨大位移发出去。
     */
    private fun relStep(x: Float, y: Float): Pair<Float, Float> {
        val ax = relAnchorX
        val ay = relAnchorY
        relAnchorX = x
        relAnchorY = y
        if (ax.isNaN() || ay.isNaN()) return 0f to 0f
        return (x - ax) to (y - ay)
    }

    /** 光标重新定位（开关鼠标、换模式、从编辑态回来）时清掉锚点，防止补发一段假位移 */
    fun resetRelativeAnchor() {
        relAnchorX = Float.NaN
        relAnchorY = Float.NaN
    }

    /**
     * 按下/滚动鼠标键之前，先把指针"摆"到目标位置。
     *
     * 真鼠标的按键事件前面必然跟着一串悬停事件；而 12/13 的 InputDispatcher
     * 在缺少"指针已在该窗口悬停"这层状态时，按键事件会因为找不到落点窗口
     * 被判定为注入失败（injectInputEvent 返回 false）—— 这正是"左右键注入失败"。
     * 用 WAIT_FOR_RESULT 是为了拿到"已分发"的回执，保证按键事件排它后面。
     */
    @Synchronized
    private fun hoverFirst(x: Float, y: Float) {
        val now = SystemClock.uptimeMillis()
        if (!hoverActive) {
            // 第一次：ENTER 与 MOVE 都等「已分发」。低版本上 ENTER 还在队列里就发按键，
            // InputDispatcher 那边「指针已悬停」的状态是空的，按键会被判失败
            injectMode(
                mouseEvent(MotionEvent.ACTION_HOVER_ENTER, x, y, 0, 0L, now, hover = true),
                MODE_WAIT_FOR_RESULT
            )
            hoverActive = true
            injectMode(
                mouseEvent(MotionEvent.ACTION_HOVER_MOVE, x, y, 0, 0L, now, hover = true),
                MODE_WAIT_FOR_RESULT
            )
        } else {
            // 指针已经在悬停状态里了，这一发只为把落点对齐，不必再等回执（省 10ms 的点击延迟）
            injectAsync(
                mouseEvent(MotionEvent.ACTION_HOVER_MOVE, x, y, 0, 0L, now, hover = true)
            )
            SystemClock.sleep(3)
        }
        // 对齐用的一发不算「移动」：把锚点就地推平，后面第一发真实移动才从 0 开始算
        relAnchorX = x
        relAnchorY = y
    }

    // ==================== 位移事件的发送方式（诊断档） ====================
    // 0 = 悬停 + 相对轴（1.8.1 默认）  1 = 按下态 MOVE + 相对轴（指针被捕获时的正解）
    // 2 = 悬停 + 绝对坐标（1.8.0 行为） 3 = 按下态 MOVE + 绝对坐标
    // 为什么要有这一档：模拟器里按钮能用、位移不动，说明事件进得去、只有移动这一发不被接受。
    // 「被系统拒收」和「送进去了但目标不认」要靠发送/被拒计数区分，不能靠猜。
    const val MOVE_HOVER_REL = 0
    const val MOVE_MOVE_REL = 1
    const val MOVE_HOVER_ABS = 2
    const val MOVE_MOVE_ABS = 3
    // 伪拖动：发「按住左键的 MOVE」但不先发 DOWN。有些目标只在「有按键按着」时才搬光标，
    // 纯悬停它当噪声丢掉；真有应用把光标只在按键态下更新的，这一档就是给它的。
    const val MOVE_DRAG_FAKE = 4
    // 触摸拖动：把位移做成「一根手指在屏幕上滑」，冒充目标自带的触摸板。
    // 盖世游戏这类 Wine 模拟器自己维护光标，鼠标事件它只收按键、不收位移，
    // 但它的「屏幕触摸方式=触摸板」会把手指位移当鼠标位移（实测：手指直接滑，它的箭头会动）。
    const val MOVE_TOUCH_DRAG = 5

    @Volatile
    var moveMode: Int = MOVE_HOVER_REL

    @Volatile
    var moveSends: Int = 0

    @Volatile
    var moveRejects: Int = 0

    @Volatile
    var moveLastCostMs: Long = 0L

    fun resetMoveStats() {
        moveSends = 0
        moveRejects = 0
        moveLastCostMs = 0L
    }

    fun moveModeName(): String = when (moveMode) {
        MOVE_MOVE_REL -> "MOVE+rel"
        MOVE_HOVER_ABS -> "HOVER"
        MOVE_MOVE_ABS -> "MOVE"
        MOVE_DRAG_FAKE -> "MOVE+btn"
        MOVE_TOUCH_DRAG -> "TOUCH"
        else -> "HOVER+rel"
    }

    /** HUD 点一下切一档，共 6 档 */
    fun nextMoveMode(): Int {
        moveMode = (moveMode + 1) % 6
        // 离开触摸档时必须把虚拟手指抬起来，否则它会一直按在屏幕上
        if (moveMode != MOVE_TOUCH_DRAG) endTouchDrag()
        return moveMode
    }

    private fun buildMove(x: Float, y: Float, buttonState: Int, downTime: Long): MotionEvent {
        val now = SystemClock.uptimeMillis()
        val useRel = moveMode == MOVE_HOVER_REL || moveMode == MOVE_MOVE_REL
        val rx: Float
        val ry: Float
        if (useRel) {
            val d = relStep(x, y)
            rx = d.first
            ry = d.second
        } else {
            // 绝对档也要把锚点推平，否则切回相对档会补发一段巨大位移
            relAnchorX = x
            relAnchorY = y
            rx = 0f
            ry = 0f
        }
        val down = if (downTime == 0L) now else downTime
        // 按住左键期间的位移必须长得像一次真拖拽：ACTION_MOVE + 按钮状态 + 同一个 downTime。
        // 以前这里固定发 hover 事件、按钮状态恒为 0，目标收到第一帧位移就认为左键已经松了 ——
        // 表现就是「长按锁上了，一动就松开」。真鼠标拖着东西走发的也是 ACTION_MOVE。
        val dragBtn = if (buttonState != 0) buttonState else heldButton
        if (dragBtn != 0) {
            val dragDown = if (mouseDownTime != 0L) mouseDownTime else down
            return mouseEvent(
                MotionEvent.ACTION_MOVE, x, y, dragBtn, dragDown, now, relX = rx, relY = ry
            )
        }
        return when (moveMode) {
            MOVE_HOVER_REL -> mouseEvent(
                MotionEvent.ACTION_HOVER_MOVE, x, y, 0, 0L, now, hover = true, relX = rx, relY = ry
            )
            MOVE_HOVER_ABS -> mouseEvent(
                MotionEvent.ACTION_HOVER_MOVE, x, y, 0, 0L, now, hover = true
            )
            MOVE_MOVE_ABS -> mouseEvent(MotionEvent.ACTION_MOVE, x, y, buttonState, down, now)
            MOVE_DRAG_FAKE -> mouseEvent(
                MotionEvent.ACTION_MOVE, x, y, MotionEvent.BUTTON_PRIMARY, down, now,
                relX = rx, relY = ry
            )
            else -> mouseEvent(
                MotionEvent.ACTION_MOVE, x, y, buttonState, down, now, relX = rx, relY = ry
            )
        }
    }

    private fun countMove(ok: Boolean, costMs: Long) {
        moveSends++
        if (!ok) moveRejects++
        moveLastCostMs = costMs
    }

    // ==================== 触摸拖动（冒充目标自带的触摸板） ====================
    // 目标只把「手指在屏幕上滑」当鼠标位移，注入的鼠标事件它只认按键不认位移。
    // 做法：按下一根虚拟手指 → 每来一次位移就把手指挪同样的量 → 停 130ms 用 CANCEL 收尾。
    // 为什么用 CANCEL 而不是 UP：触摸板模式下抬手常被当成「点一下 = 左键」，
    // 每次移动末尾会白多一个点击；CANCEL 表示手势被打断，一般不会合成为点击。
    @Volatile
    var screenW: Int = 1080
        private set

    @Volatile
    var screenH: Int = 1920
        private set

    fun setScreenSize(w: Int, h: Int) {
        if (w > 0 && h > 0) {
            screenW = w
            screenH = h
        }
    }

    private var fingerId = -1
    private var fingerX = 0f
    private var fingerY = 0f

    /** 触摸位移的倍率：目标自己还会乘一道灵敏度（盖世游戏默认 65%），这里再压一道找回 1:1 */
    private var touchGain = 0.4f

    /** 触摸档自己的灵敏度倍率（100% = 基准手感），跟鼠标灵敏度分开，单独调 */
    @Volatile
    private var touchScale = 1f

    fun setTouchScalePercent(percent: Int) {
        touchScale = percent.coerceIn(25, 250) / 100f
    }

    // 我们自己的浮层（触控板/工具条）在屏幕上的范围：注入的落点进到里面就打到自己人，
    // 表现就是「光标压在触控板上 → 无限点击、卡死」。命中就跳过/绕开。
    @Volatile
    private var avoidL = -1f

    @Volatile
    private var avoidT = -1f

    @Volatile
    private var avoidR = -1f

    @Volatile
    private var avoidB = -1f

    fun setAvoidRect(l: Int, t: Int, r: Int, b: Int) {
        avoidL = l.toFloat()
        avoidT = t.toFloat()
        avoidR = r.toFloat()
        avoidB = b.toFloat()
    }

    private fun inOwnOverlay(x: Float, y: Float): Boolean {
        if (avoidL < 0f) return false
        return x >= avoidL && x <= avoidR && y >= avoidT && y <= avoidB
    }

    /** 挑一个不压在自己浮层上的起点给虚拟手指用 */
    private fun pickFingerStart(sw: Float, sh: Float): Pair<Float, Float> {
        val candidates = arrayOf(
            sw * 0.5f to sh * 0.5f,
            sw * 0.5f to sh * 0.30f,
            sw * 0.5f to sh * 0.70f,
            sw * 0.30f to sh * 0.50f,
            sw * 0.70f to sh * 0.50f
        )
        for (c in candidates) if (!inOwnOverlay(c.first, c.second)) return c
        return sw * 0.5f to sh * 0.5f
    }

    @Volatile
    private var fingerLastAt = 0L

    private val fingerWatchdog = Handler(Looper.getMainLooper())

    private val fingerIdleTick = object : Runnable {
        override fun run() {
            if (fingerId < 0) return
            // 左键按住（拖动锁定）期间绝不自己抬手：一抬手目标那边就认为这段拖拽结束了，
            // 表现就是「长按刚锁上，一拖又被取消」。等锁定解除再正常收尾。
            if (holdLocked) {
                fingerWatchdog.postDelayed(this, 200L)
                return
            }
            if (SystemClock.uptimeMillis() - fingerLastAt >= 130L) {
                endTouchDrag()
            } else {
                fingerWatchdog.postDelayed(this, 50L)
            }
        }
    }

    /**
     * 触摸档的左键按住：在触控板上按下一根不动的手指并保持。
     *
     * 为什么不在这里发鼠标 ACTION_DOWN：触摸档的位移是靠「手指在屏幕上滑」冒充目标自带的
     * 触摸板，目标会把任何一次新的手指按下当成「新手势开始」，顺手把之前收到的鼠标按下状态
     * 一起丢掉 —— 表现就是「按住成功，一动就松开」。触摸板上的按住本来就该是「手指按着不动」，
     * 所以这里只按手指，不再另发鼠标键。
     */
    @Synchronized
    fun touchHoldStart(): Boolean {
        if (moveMode != MOVE_TOUCH_DRAG) return false
        if (fingerId < 0) {
            val start = pickFingerStart(screenW.toFloat(), screenH.toFloat())
            fingerX = start.first
            fingerY = start.second
            fingerId = touchDown(fingerX, fingerY)
            fingerLastAt = SystemClock.uptimeMillis()
            fingerWatchdog.removeCallbacks(fingerIdleTick)
        }
        holdLocked = true
        diag("触摸板按住（手指）")
        return true
    }

    /** 触摸档的按住结束：抬手。用 CANCEL 收尾，免得被目标合成成一次点击 */
    @Synchronized
    fun touchHoldEnd() {
        holdLocked = false
        endTouchDrag()
        diag("触摸板放下（手指）")
    }

    /** 左键是否处于「按住锁定」状态（长按触控板进入） */
    @Volatile
    private var holdLocked = false

    fun setHoldLocked(locked: Boolean) {
        holdLocked = locked
        if (!locked) endTouchDrag()
    }

    /** 抬起虚拟手指：移动停顿、切档、退出时都走这里，避免它一直按在屏幕上 */
    @Synchronized
    fun endTouchDrag() {
        val id = fingerId
        if (id < 0) return
        fingerId = -1
        fingerWatchdog.removeCallbacks(fingerIdleTick)
        if (activePointers.size <= 1) {
            // 只剩这一根手指：整条手势用 CANCEL 收尾，不会被合成成一次点击
            releaseAllTouches()
        } else {
            touchUp(id)
        }
    }

    @Synchronized
    private fun touchDragMove(x: Float, y: Float): Boolean {
        val d = relStep(x, y)
        return fingerStep(d.first, d.second)
    }

    /**
     * 直接喂「手指在触控板上的原始增量」。
     *
     * 为什么不走光标坐标：光标夹在屏幕边界上，拖到边就再也不动了 ——
     * 但目标那边的光标才刚走到一半，表现就是「拖到一半突然断掉」。
     * 触摸档根本不用我们的坐标，所以直接拿原始增量，跟屏幕边界彻底解耦。
     */
    @Synchronized
    fun touchDragFeed(dx: Float, dy: Float): Boolean {
        if (moveMode != MOVE_TOUCH_DRAG) return false
        return fingerStep(dx, dy)
    }

    @Synchronized
    private fun fingerStep(dx: Float, dy: Float): Boolean {
        val now = SystemClock.uptimeMillis()
        val sw = screenW.toFloat()
        val sh = screenH.toFloat()
        if (fingerId < 0) {
            // 新手势：挑一个不压在自己浮层上的落点按下
            val start = pickFingerStart(sw, sh)
            fingerX = start.first
            fingerY = start.second
            fingerId = touchDown(fingerX, fingerY)
            fingerLastAt = now
            moveSends++
            fingerWatchdog.removeCallbacks(fingerIdleTick)
            fingerWatchdog.postDelayed(fingerIdleTick, 60L)
        }
        val nx = fingerX + dx * touchGain * touchScale
        val ny = fingerY + dy * touchGain * touchScale
        val loX = sw * 0.12f
        val hiX = sw * 0.88f
        val loY = sh * 0.12f
        val hiY = sh * 0.88f
        if (nx < loX || nx > hiX || ny < loY || ny > hiY || inOwnOverlay(nx, ny)) {
            if (holdLocked) {
                // 按住期间不能抬手：一抬手目标就认为这段拖拽结束了（正是「一拖就松」）。
                // 到边界就夹住不动，手势继续保持按住，等手往回走再继续搬。
                fingerLastAt = now
                return true
            }
            // 顶到边界、或者要走回我们自己的触控板上：抬手，下一拍重新按下。
            // 手指不能黏在屏幕边上出不来，更不能压在自己的小板上去（那是无限点击的来源）
            endTouchDrag()
            fingerLastAt = now
            return true
        }
        fingerX = nx
        fingerY = ny
        fingerLastAt = now
        val t0 = SystemClock.uptimeMillis()
        val ok = touchMove(fingerId, fingerX, fingerY)
        countMove(ok, SystemClock.uptimeMillis() - t0)
        return ok
    }

    /** 位移（异步）：拖动时由 MouseEngine 按固定节拍调用，不阻塞、不丢帧 */
    @Synchronized
    fun mouseMove(x: Float, y: Float): Boolean {
        // 触摸档不吃光标坐标：光标会被屏幕边界夹住，而那一边根本没走到一半。
        // 它由 touchDragFeed() 直接喂原始手指增量，这里什么都不做。
        if (moveMode == MOVE_TOUCH_DRAG) return true
        hoverActive = true
        val t0 = SystemClock.uptimeMillis()
        val ok = injectAsync(buildMove(x, y, 0, 0L))
        countMove(ok, SystemClock.uptimeMillis() - t0)
        return ok
    }


    /** 同步位移：松手定格用，等系统分发完再返回，保证最终位置一定落地 */
    @Synchronized
    fun mouseMoveSync(x: Float, y: Float): Boolean {
        if (moveMode == MOVE_TOUCH_DRAG) {
            endTouchDrag()   // 松手定格：虚拟手指跟着抬起来
            return true
        }
        hoverActive = true
        val t0 = SystemClock.uptimeMillis()
        val ok = injectMode(buildMove(x, y, 0, 0L), MODE_WAIT_FOR_RESULT)
        countMove(ok, SystemClock.uptimeMillis() - t0)
        return ok
    }

    /**
     * 触摸档下我们自己的光标坐标没有意义 —— 目标用的是它自己的光标。
     * 所以点击一律打「屏幕正中（避开自家浮层后的落点）」，保证一定落在目标窗口里，
     * 也不会跑到我们自己的触控板上。
     */
    private fun clickPoint(x: Float, y: Float): Pair<Float, Float> {
        if (moveMode != MOVE_TOUCH_DRAG) return x to y
        return pickFingerStart(screenW.toFloat(), screenH.toFloat())
    }

    /** 一次完整点击：悬停对齐 → 按下 → 90ms → 抬起（再补一发抬起兜底） */
    @Synchronized
    fun mouseClick(button: Int, x0: Float, y0: Float, touchFallback: Boolean = true): Boolean {
        val cp = clickPoint(x0, y0)
        val x = cp.first
        val y = cp.second
        val name = when (button) {
            MotionEvent.BUTTON_PRIMARY -> "左键"
            MotionEvent.BUTTON_SECONDARY -> "右键"
            else -> "中键"
        }
        // 光标压在自己的触控板/工具条上时绝不发点击：那一发会被我们自己的窗口收下，
        // 变成「按下 → 触发点击 → 再发 → 再触发」，就是那个无限循环点击、卡死的死结。
        // 这种情况本来也没有可点的东西（点的是自己的控制面板），直接丢掉。
        if (inOwnOverlay(x, y)) {
            diag("$name 落点在自己的浮层上,已丢弃")
            return false
        }
        val t0 = SystemClock.uptimeMillis()
        // 先把上一轮可能卡住的"按下"清掉：没有按下配对的抬起系统直接丢，不会有副作用
        runCatching {
            injectResult(mouseEvent(MotionEvent.ACTION_UP, x, y, 0,
                SystemClock.uptimeMillis(), SystemClock.uptimeMillis()))
        }
        hoverFirst(x, y)
        val holdMs = if (button == MotionEvent.BUTTON_PRIMARY) 60L else 120L
        val mouseOk = clickViaMouse(button, x, y, holdMs)  // 只看"按下"有没有被接受

        // 串流类应用（Moonlight / RustDesk / ToDesk 等）会把指针独占捕获（requestPointerCapture），
        // 有的还只收自己那套触摸手势，鼠标事件会被输入分发直接丢掉，注入返回 false ——
        // 就是我们看到的"注入失败"提示。这种情况改发一次真正的触摸点按：
        // 这类客户端本来就支持"点一下 = 左键单击"，右键同理，等于把键值送到了。
        if (!mouseOk && touchFallback) {
            val touchOk = clickViaTouch(x, y, holdMs)
            diag("$name 鼠标注入被拒,改用触摸${if (touchOk) "ok" else "也失败"}")
            return touchOk
        }
        diag("$name ${if (mouseOk) "ok" else "失败"} ${SystemClock.uptimeMillis() - t0}ms")
        return mouseOk
    }

    /** 绝对坐标鼠标点击（正常应用走这条） */
    private fun clickViaMouse(button: Int, x: Float, y: Float, holdMs: Long): Boolean {
        val downTime = SystemClock.uptimeMillis()
        val down = injectResult(
            mouseEvent(MotionEvent.ACTION_DOWN, x, y, button, downTime, downTime,
                actionButton = button)
        )
        var up = false
        try {
            // 左键 60ms（"点一下就是点一下"），右/中键 120ms（右键菜单需要按住一小会儿）
            SystemClock.sleep(holdMs)
            up = injectResult(
                mouseEvent(MotionEvent.ACTION_UP, x, y, 0, downTime, SystemClock.uptimeMillis(),
                    actionButton = button)
            )
            if (!up) {
                SystemClock.sleep(40)
                up = injectResult(
                    mouseEvent(MotionEvent.ACTION_UP, x, y, 0, downTime, SystemClock.uptimeMillis(),
                        actionButton = button)
                )
            }
        } catch (t: Throwable) {
            diag("抬起异常 ${t.javaClass.simpleName}")
        } finally {
            // 中途出什么事都要把抬起送出去：缺抬起 = 应用一直以为还按着
            runCatching {
                injectResult(mouseEvent(MotionEvent.ACTION_UP, x, y, 0, downTime,
                    SystemClock.uptimeMillis(), actionButton = button))
            }
        }
        return down
    }

    /** 触摸点按兜底：给只认触摸手势的串流客户端用 */
    private fun clickViaTouch(x: Float, y: Float, holdMs: Long): Boolean {
        val downTime = SystemClock.uptimeMillis()
        val down = injectResult(touchEvent(MotionEvent.ACTION_DOWN, x, y, downTime, downTime))
        var up = false
        try {
            SystemClock.sleep(holdMs)
            up = injectResult(
                touchEvent(MotionEvent.ACTION_UP, x, y, downTime, SystemClock.uptimeMillis())
            )
            if (!up) {
                SystemClock.sleep(40)
                up = injectResult(
                    touchEvent(MotionEvent.ACTION_UP, x, y, downTime, SystemClock.uptimeMillis())
                )
            }
        } finally {
            runCatching {
                injectResult(
                    touchEvent(MotionEvent.ACTION_UP, x, y, downTime, SystemClock.uptimeMillis())
                )
            }
        }
        return down && up
    }

    private fun touchEvent(
        action: Int,
        x: Float,
        y: Float,
        downTime: Long,
        eventTime: Long
    ): MotionEvent {
        val props = MotionEvent.PointerProperties().apply {
            id = 0
            toolType = MotionEvent.TOOL_TYPE_FINGER
        }
        val coords = MotionEvent.PointerCoords().apply {
            this.x = x
            this.y = y
            pressure = 1f
            size = 1f
        }
        return MotionEvent.obtain(
            downTime, eventTime, action, 1,
            arrayOf(props), arrayOf(coords),
            0, 0, 1f, 1f, 0, 0,
            InputDevice.SOURCE_TOUCHSCREEN, 0
        )
    }

    /** 当前按住的是哪个键（抬起时 getActionButton 要用） */
    private var heldButton = 0

    @Synchronized
    fun mouseButtonDown(button: Int, x0: Float, y0: Float): Boolean {
        val cp = clickPoint(x0, y0)
        val x = cp.first
        val y = cp.second
        // 同 mouseClick：落点在自己的浮层上就不发，否则会自己按自己、无限循环
        if (inOwnOverlay(x, y)) {
            diag("左键按住 落点在自己的浮层上,已丢弃")
            return false
        }
        hoverFirst(x, y)
        heldButton = button
        var ok = false
        var tries = 0
        while (tries < 2 && !ok) {
            tries++
            val now = SystemClock.uptimeMillis()
            mouseDownTime = now
            ok = injectResult(mouseEvent(MotionEvent.ACTION_DOWN, x, y, button, now, now,
                actionButton = button))
            if (!ok) {
                SystemClock.sleep(50)
                hoverFirst(x, y)
            }
        }
        diag(if (ok) "左键按住 ok" else "左键按住 失败(${tries}次)")
        // 没真按下去就别留着「按住」标记：否则后面每一帧位移都会带按钮状态，
        // 系统那边却没人真的按着，等于凭空造出一段拖拽
        if (!ok) {
            heldButton = 0
            mouseDownTime = 0L
        }
        return ok
    }

    @Synchronized
    fun mouseButtonUp(x0: Float, y0: Float): Boolean {
        // 抬起必须和按下同一个落点，否则目标那边配不上对
        val cp = clickPoint(x0, y0)
        val x = cp.first
        val y = cp.second
        var ok = false
        var tries = 0
        while (tries < 2 && !ok) {
            tries++
            val now = SystemClock.uptimeMillis()
            val down = if (mouseDownTime == 0L) now else mouseDownTime
            mouseDownTime = 0L
            ok = injectResult(mouseEvent(MotionEvent.ACTION_UP, x, y, 0, down, now,
                actionButton = heldButton))
            if (!ok) SystemClock.sleep(40)
        }
        diag(if (ok) "左键松开 ok" else "左键松开 失败(${tries}次)")
        heldButton = 0
        return ok
    }

    /** 真实鼠标滚轮：vertical > 0 向上，< 0 向下 */
    @Synchronized
    fun mouseWheel(x0: Float, y0: Float, vertical: Float): Boolean {
        val cp = clickPoint(x0, y0)
        val x = cp.first
        val y = cp.second
        hoverFirst(x, y)
        var ok = false
        var tries = 0
        while (tries < 2 && !ok) {
            tries++
            val now = SystemClock.uptimeMillis()
            ok = injectResult(mouseEvent(MotionEvent.ACTION_SCROLL, x, y, 0, now, now, vertical))
            if (!ok) {
                SystemClock.sleep(40)
                hoverFirst(x, y)
            }
        }
        diag(if (ok) "滚轮 ok" else "滚轮 失败(${tries}次)")
        return ok
    }

    /** 按住某个鼠标键状态下的移动（拖拽选择/拖动窗口），节拍线程用：等到分发再返回 */
    @Synchronized
    fun mouseDragSync(x: Float, y: Float, button: Int = MotionEvent.BUTTON_PRIMARY): Boolean {
        val t0 = SystemClock.uptimeMillis()
        val ok = injectResult(buildMove(x, y, button, mouseDownTime))
        countMove(ok, SystemClock.uptimeMillis() - t0)
        return ok
    }

    /** 同上，不等待回执的版本（一次性同步位置时用） */
    @Synchronized
    fun mouseDrag(x: Float, y: Float, button: Int = MotionEvent.BUTTON_PRIMARY): Boolean {
        val t0 = SystemClock.uptimeMillis()
        val ok = injectAsync(buildMove(x, y, button, mouseDownTime))
        countMove(ok, SystemClock.uptimeMillis() - t0)
        return ok
    }
}
