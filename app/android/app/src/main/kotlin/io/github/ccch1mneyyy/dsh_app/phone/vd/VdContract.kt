package io.github.ccch1mneyyy.dsh_app.phone.vd

import android.view.Display

/**
 * 副屏（受信任虚拟屏）契约常量。
 *
 * 数值全部取自 AOSP 源码，与 Eta 的 CanvasRoutingPolicy 完全一致：
 * - setFlags 用的是 android.hardware.display.DisplayManager.VIRTUAL_DISPLAY_FLAG_*
 * - Display.getFlags 返回的是 android.view.Display.DISPLAY_FLAG_*，两套数值不同，别混用
 */
object VdContract {

    /** 虚拟屏名称。DisplayManagerService 用它和调用包名一起做归属判断，必须固定。 */
    const val DISPLAY_NAME = "DshAgentVirtualDisplay"

    // ---- VirtualDisplayConfig.Builder.setFlags 用的 VIRTUAL_DISPLAY_FLAG_* ----
    /** 0x1: public display，系统可见。 */
    const val VD_FLAG_PUBLIC = 0x1
    /** 0x8: 只承载所有者自己的内容。 */
    const val VD_FLAG_OWN_CONTENT_ONLY = 0x8
    /** 0x40: 支持触摸。 */
    const val VD_FLAG_SUPPORTS_TOUCH = 0x40
    /** 0x400: 受信任显示，允许系统放置 task。 */
    const val VD_FLAG_TRUSTED = 0x400
    /** 0x800: 使用自己的 display group。 */
    const val VD_FLAG_OWN_DISPLAY_GROUP = 0x800
    /** 0x1000: 锁屏时仍可用。 */
    const val VD_FLAG_ALWAYS_UNLOCKED = 0x1000
    /** 0x2000: 关闭触摸反馈。 */
    const val VD_FLAG_TOUCH_FEEDBACK_DISABLED = 0x2000
    /** 0x4000: 副屏拥有自己的焦点。 */
    const val VD_FLAG_OWN_FOCUS = 0x4000
    /** 0x10000: 不抢主屏的 top focus。 */
    const val VD_FLAG_STEAL_TOP_FOCUS_DISABLED = 0x10000

    /**
     * 受信任后台画布的完整标志组合，十进制 97353，十六进制 0x17C49。
     *
     * - OWN_FOCUS 是 STEAL_TOP_FOCUS_DISABLED 的前置条件：副屏有自己的焦点，但不去抢主屏的 top focus；
     * - ALWAYS_UNLOCKED：锁屏状态下副屏里的应用照常运行；
     * - TOUCH_FEEDBACK_DISABLED：副屏点击不画涟漪，避免和主屏视觉串台；
     * - 故意不加 ROTATES_WITH_CONTENT 与 DESTROY_CONTENT_ON_REMOVAL：
     *   前者的旋转会重建 Surface，后者在跨应用/释放时会误杀应用进程。
     */
    const val TRUSTED_INTERACTIVE_FLAGS: Int =
        VD_FLAG_PUBLIC or
            VD_FLAG_OWN_CONTENT_ONLY or
            VD_FLAG_SUPPORTS_TOUCH or
            VD_FLAG_TRUSTED or
            VD_FLAG_OWN_DISPLAY_GROUP or
            VD_FLAG_ALWAYS_UNLOCKED or
            VD_FLAG_TOUCH_FEEDBACK_DISABLED or
            VD_FLAG_OWN_FOCUS or
            VD_FLAG_STEAL_TOP_FOCUS_DISABLED

    /**
     * 允许写入 VirtualDisplayConfig 的全部位。
     *
     * 只允许这 9 个受信任交互位；不在表里的位（ROTATES_WITH_CONTENT、
     * DESTROY_CONTENT_ON_REMOVAL 等）必须在反射 setFlags 前被拒绝。
     */
    const val ALLOWED_VIRTUAL_DISPLAY_FLAGS: Int =
        VD_FLAG_PUBLIC or
            VD_FLAG_OWN_CONTENT_ONLY or
            VD_FLAG_SUPPORTS_TOUCH or
            VD_FLAG_TRUSTED or
            VD_FLAG_OWN_DISPLAY_GROUP or
            VD_FLAG_ALWAYS_UNLOCKED or
            VD_FLAG_TOUCH_FEEDBACK_DISABLED or
            VD_FLAG_OWN_FOCUS or
            VD_FLAG_STEAL_TOP_FOCUS_DISABLED

    fun isAllowedVirtualDisplayFlags(flags: Int): Boolean =
        flags != 0 && flags and ALLOWED_VIRTUAL_DISPLAY_FLAGS == flags

    // ---- Display.getFlags() 返回的 DISPLAY_FLAG_*（注意数值与上面不同） ----
    const val DISPLAY_FLAG_TRUSTED = 0x1 shl 7
    const val DISPLAY_FLAG_OWN_FOCUS = 0x1 shl 11
    const val DISPLAY_FLAG_STEAL_TOP_FOCUS_DISABLED = 0x1 shl 12

    const val REQUIRED_DISPLAY_FLAGS: Int =
        DISPLAY_FLAG_TRUSTED or DISPLAY_FLAG_OWN_FOCUS or DISPLAY_FLAG_STEAL_TOP_FOCUS_DISABLED

    /**
     * 副屏是否真的拿到了系统级受信任身份。
     * 这三个位同时存在才说明 DisplayManagerService 认了 TRUSTED 与 OWN_FOCUS，
     * 缺任何一个都说明拿到的只是普通 private display，应用放不上去。
     */
    fun hasRequiredDisplayFlags(flags: Int): Boolean =
        flags and REQUIRED_DISPLAY_FLAGS == REQUIRED_DISPLAY_FLAGS

    fun describeMissingDisplayFlags(flags: Int): String {
        val missing = mutableListOf<String>()
        if (flags and DISPLAY_FLAG_TRUSTED == 0) missing.add("TRUSTED")
        if (flags and DISPLAY_FLAG_OWN_FOCUS == 0) missing.add("OWN_FOCUS")
        if (flags and DISPLAY_FLAG_STEAL_TOP_FOCUS_DISABLED == 0) {
            missing.add("STEAL_TOP_FOCUS_DISABLED")
        }
        return missing.joinToString(",").ifEmpty { "none" }
    }

    // ---- 进程 uid ----
    const val UID_ROOT = 0
    const val UID_SYSTEM = 1000

    // ---- IWindowManager.setDisplayImePolicy 的取值 ----
    const val IME_POLICY_LOCAL = 0
    const val IME_POLICY_FALLBACK_DISPLAY = 1
    const val IME_POLICY_HIDE = 2

    fun isVirtual(displayId: Int): Boolean =
        displayId > 0 && displayId != Display.DEFAULT_DISPLAY

    // ---- Surface 交接通道（主进程 -> app_process 子进程） ----
    const val SURFACE_METHOD = "virtual_display_surface"
    const val EXTRA_PROTOCOL_VERSION = "protocol_version"
    const val PROTOCOL_VERSION = 1
    const val EXTRA_TOKEN = "surface_token"
    const val EXTRA_SURFACE = "surface"

    // ---- 子进程类名与 stdout 协议 ----
    const val BRIDGE_CLASS = "io.github.ccch1mneyyy.dsh_app.phone.vd.VirtualDisplayBridgeMain"
    const val READY_PREFIX = "VD_READY:"
    const val RESULT_PREFIX = "VD_RESULT:"
    const val SELF_CHECK_PREFIX = "VD_SELFCHECK:"

    /** Manifest 里注册的 provider authority，子进程按这个名字去找。 */
    fun surfaceAuthority(packageName: String): String = "$packageName.vd.surface"

    /**
     * 建屏后的结构化自检结果。
     *
     * 不是 Boolean：调用方需要拿到实际 flags、缺失位、IME 策略的实际值，
     * 失败时才能直接定位是 private display、IME 不可隔离，还是反射签名不对。
     */
    data class VdSelfCheck(
        val ok: Boolean,
        val code: String,
        val displayId: Int,
        val uid: Int,
        val displayFlags: Int,
        val displayFlagsHex: String,
        val trusted: Boolean,
        val ownFocus: Boolean,
        val stealTopFocusDisabled: Boolean,
        val missingFlags: String,
        val imePolicyExpected: Int,
        val imePolicyActual: Int?,
        val imePolicyOk: Boolean
    )
}
