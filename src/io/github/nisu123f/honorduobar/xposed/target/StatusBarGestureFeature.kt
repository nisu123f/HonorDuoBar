package io.github.nisu123f.honorduobar.xposed.target

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import io.github.nisu123f.honorduobar.FeatureCatalog
import io.github.nisu123f.honorduobar.xposed.core.MountEngine
import io.github.nisu123f.honorduobar.xposed.core.XLog
import io.github.nisu123f.honorduobar.xposed.data.RemoteConfig
import java.lang.ref.WeakReference
import kotlin.math.abs

/**
 * 状态栏快捷手势（关闭 / 双击 / 长按）：作用于「状态栏时间显秒」与「三合一图标显示网速」。
 *
 * 设计原则（不偷触摸事件）：
 * - 不 hook 目标 View（时钟 / 三合一）自身的触摸：它们不是 clickable，不设置任何
 *   OnClickListener / OnLongClickListener，因此点击/滑动事件全部照常穿过状态栏视图，
 *   下拉面板、通知栏展开等原生手势完全不受影响；
 * - 只在状态栏视图（`HwPhoneStatusBarView`，状态栏窗口的触摸收口）的
 *   `onTouchEvent(MotionEvent)` 里**只读观察**：先 proceed 走原生逻辑，再记录一份
 *   坐标/时间，绝不改返回值、不改 MotionEvent；
 * - 命中判定用 rawX/rawY（屏幕坐标）与目标 View 的 getLocationOnScreen 矩形比对；
 * - 位移超过 touchSlop 立即放弃本次手势（视作滑动，不触发）；双击要求两次落点都
 *   命中同一目标且间隔 ≤ 系统双击阈值、落点距离 ≤ touchSlop；长按要求按住期间未滑动。
 *
 * 结果：在图标/时间上直接下滑仍然正常拉出面板（不再是「先判断点击再下滑」），
 * 只有「点两下」或「按住不动」才会触发功能。
 */
object StatusBarGestureFeature {

    private const val HOST_PACKAGE = "com.android.systemui"
    private const val CLS_STATUS_BAR_VIEW = "com.android.systemui.statusbar.phone.HwPhoneStatusBarView"
    private const val METHOD_TOUCH = "onTouchEvent"
    private const val ID_TOUCH = "systemui:gesture.statusBarView.onTouchEvent"
    private const val JUDGE_PREFIX = "SystemUiHook·Gesture"

    private const val GESTURE_OFF = 0
    private const val GESTURE_DOUBLE_TAP = 1
    private const val GESTURE_LONG_PRESS = 2

    private const val TARGET_NONE = 0
    private const val TARGET_CLOCK = 1
    private const val TARGET_TRIO = 2

    /** 命中容差（dp）：图标/时钟偏小，给一点边缘容错。 */
    private const val HIT_SLACK_DP = 4f

    @Volatile
    private var gesture: Int = GESTURE_DOUBLE_TAP

    @Volatile
    private var clockRef: WeakReference<View>? = null

    @Volatile
    private var trioRef: WeakReference<View>? = null

    private val mainHandler = Handler(Looper.getMainLooper())

    // ---- 触摸状态（仅主线程读写） ----
    private var downX = 0f
    private var downY = 0f
    private var downAt = 0L
    private var tracking = false
    private var cancelled = false
    private var target = TARGET_NONE
    private var longPressFired = false

    // ---- 双击状态 ----
    private var lastTapAt = 0L
    private var lastTapX = 0f
    private var lastTapY = 0f
    private var lastTapTarget = TARGET_NONE

    /** 时钟 View 登记（ClockFeature 在 attach 时调用；可能多个实例，保留最新可用）。 */
    fun registerClock(view: View) {
        clockRef = WeakReference(view)
    }

    /** 三合一 View 登记（TrioFeature 注入时调用）。 */
    fun registerTrio(view: View) {
        trioRef = WeakReference(view)
    }

    fun install(module: XposedModule, param: XposedModuleInterface.PackageLoadedParam) {
        gesture = RemoteConfig.int(
            FeatureCatalog.KEY_SYSTEMUI_STATUSBAR_GESTURE,
            FeatureCatalog.defaultStatusbarGesture(),
        ).let { FeatureCatalog.resolveStatusbarGesture(it) }
        if (gesture == GESTURE_OFF) {
            XLog.log(Log.INFO, MountEngine.TAG, "$JUDGE_PREFIX 手势开关=关闭，不挂载状态栏手势观察")
            return
        }
        val loader = param.defaultClassLoader
        val session = MountEngine.open(
            "SystemUiHook·Gesture",
            HOST_PACKAGE,
            param.applicationInfo?.sourceDir,
            FeatureCatalog.baselineVersionOf(HOST_PACKAGE),
        )
        val pending = listOf(
            MountEngine.SimpleTask(
                className = CLS_STATUS_BAR_VIEW,
                methodName = METHOD_TOUCH,
                paramCount = 1,
                returnType = "boolean",
                id = ID_TOUCH,
                description = "状态栏快捷手势观察（HwPhoneStatusBarView.onTouchEvent 只读观察：不消费事件，命中时钟/三合一后判点击/长按）",
                feature = FeatureCatalog.KEY_SYSTEMUI_STATUSBAR_GESTURE,
            ),
        )
        session.attemptMount(pending, module, loader) { task ->
            session.mount(task, module, loader, XposedInterface.Hooker { chain ->
                val result = chain.proceed()
                runCatching {
                    observe(chain.args?.getOrNull(0) as? MotionEvent, chain.thisObject as? View)
                }
                result
            })
        }
        XLog.log(
            Log.INFO,
            MountEngine.TAG,
            "$JUDGE_PREFIX 状态栏快捷手势=${if (gesture == GESTURE_DOUBLE_TAP) "双击" else "长按"}（只读观察，不消费触摸）",
        )
    }

    /** 观察一次触摸事件：只读，不改事件、不改返回值。 */
    private fun observe(event: MotionEvent?, host: View?) {
        event ?: return
        val ctx = host?.context ?: return
        val vc = ViewConfiguration.get(ctx)
        val slop = vc.scaledTouchSlop.toFloat()
        val slopSq = slop * slop
        val maxTapMs = ViewConfiguration.getLongPressTimeout().toLong()
        val doubleTapMs = ViewConfiguration.getDoubleTapTimeout().toLong()
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                mainHandler.removeCallbacks(longPressRunnable)
                longPressFired = false
                cancelled = false
                val hit = hitTarget(event.rawX, event.rawY, ctx)
                if (hit == TARGET_NONE) {
                    tracking = false
                    target = TARGET_NONE
                    lastTapTarget = TARGET_NONE
                    lastTapAt = 0L
                    return
                }
                tracking = true
                target = hit
                downX = event.rawX
                downY = event.rawY
                downAt = SystemClock.uptimeMillis()
                if (gesture == GESTURE_LONG_PRESS) {
                    mainHandler.postDelayed(longPressRunnable, ViewConfiguration.getLongPressTimeout().toLong())
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (!tracking) return
                val dx = event.rawX - downX
                val dy = event.rawY - downY
                if (dx * dx + dy * dy > slopSq) {
                    // 判定为滑动：放弃本次手势（原逻辑已经 proceed，下拉照常）
                    cancelTracking()
                }
            }
            MotionEvent.ACTION_UP -> {
                if (!tracking) return
                mainHandler.removeCallbacks(longPressRunnable)
                val duration = SystemClock.uptimeMillis() - downAt
                val dx = event.rawX - downX
                val dy = event.rawY - downY
                val moved = dx * dx + dy * dy > slopSq
                val validTap = !cancelled && !longPressFired && !moved && duration <= maxTapMs
                tracking = false
                if (!validTap) {
                    lastTapTarget = TARGET_NONE
                    lastTapAt = 0L
                    return
                }
                if (gesture == GESTURE_LONG_PRESS) {
                    // 长按模式下单击无动作
                    return
                }
                // 双击判定：与上一次点击间隔 ≤ 双击阈值、落点接近且命中同一目标
                val now = SystemClock.uptimeMillis()
                if (lastTapTarget == target && lastTapAt != 0L &&
                    now - lastTapAt <= doubleTapMs
                ) {
                    val ldx = event.rawX - lastTapX
                    val ldy = event.rawY - lastTapY
                    if (ldx * ldx + ldy * ldy <= slopSq) {
                        lastTapTarget = TARGET_NONE
                        lastTapAt = 0L
                        fire(target)
                        return
                    }
                }
                lastTapTarget = target
                lastTapAt = now
                lastTapX = event.rawX
                lastTapY = event.rawY
            }
            MotionEvent.ACTION_CANCEL -> {
                cancelTracking()
            }
        }
    }

    private fun cancelTracking() {
        mainHandler.removeCallbacks(longPressRunnable)
        tracking = false
        cancelled = true
        lastTapTarget = TARGET_NONE
        lastTapAt = 0L
    }

    private val longPressRunnable = Runnable {
        if (tracking && !cancelled && !longPressFired && gesture == GESTURE_LONG_PRESS) {
            longPressFired = true
            fire(target)
        }
    }

    /** 触发动作：时钟切换显秒 / 三合一切换网速常驻显示。 */
    private fun fire(kind: Int) {
        when (kind) {
            TARGET_CLOCK -> {
                val clock = clockRef?.get() ?: return
                runCatching { ClockFeature.toggleSeconds(clock) }
                    .onFailure { XLog.diag(Log.WARN, MountEngine.TAG, "$JUDGE_PREFIX 时钟手势触发失败: $it") }
            }
            TARGET_TRIO -> {
                runCatching { NetSpeedShadeFeature.toggleForceShow() }
                    .onFailure { XLog.diag(Log.WARN, MountEngine.TAG, "$JUDGE_PREFIX 三合一手势触发失败: $it") }
            }
        }
    }

    /** 屏幕坐标命中哪个目标（三合一优先于时钟，两者不重叠）。 */
    private fun hitTarget(rawX: Float, rawY: Float, ctx: android.content.Context): Int {
        val slack = HIT_SLACK_DP * ctx.resources.displayMetrics.density
        trioRef?.get()?.let { if (isVisible(it) && hit(it, rawX, rawY, slack)) return TARGET_TRIO }
        clockRef?.get()?.let { if (isVisible(it) && hit(it, rawX, rawY, slack)) return TARGET_CLOCK }
        return TARGET_NONE
    }

    private fun isVisible(v: View): Boolean = v.visibility == View.VISIBLE && v.parent != null

    private fun hit(v: View, rawX: Float, rawY: Float, slack: Float): Boolean {
        if (v.width <= 0 || v.height <= 0) return false
        val loc = IntArray(2)
        v.getLocationOnScreen(loc)
        return rawX >= loc[0] - slack && rawX <= loc[0] + v.width + slack &&
            rawY >= loc[1] - slack && rawY <= loc[1] + v.height + slack
    }
}
