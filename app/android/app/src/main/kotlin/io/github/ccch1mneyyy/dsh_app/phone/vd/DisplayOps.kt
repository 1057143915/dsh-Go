package io.github.ccch1mneyyy.dsh_app.phone.vd

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.SparseArray
import android.os.Process
import android.view.Display
import android.view.accessibility.AccessibilityWindowInfo
import java.io.BufferedReader
import java.io.InputStreamReader
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject

/**
 * 副屏上的实际操作：启动应用、注入触摸/按键、读界面、截图、搬回主屏。
 *
 * 注入统一走 root 的 `input -d <displayId> ...`，不提供不带 -d 的路径。
 */
object DisplayOps {

    data class ObserveResult(
        val windows: List<AccessibilityWindowInfo>,
        val active: AccessibilityWindowInfo?
    )

    // -------------------------------------------------------------- 启动到副屏

    /**
     * 在副屏启动应用。优先 root 的 `am start --user <uid/100000> --display <id> -n <component>`，
     * 因为 ActivityTaskManager 会按 display 的 canHostTasks 与调用者权限校验一次；
     * 只有 am 失败才回退 ActivityOptions.setLaunchDisplayId。
     */
    fun launchOnVirtualDisplay(context: Context, displayId: Int, intent: Intent): Boolean {
        if (!VdContract.isVirtual(displayId)) return false
        val component = intent.component?.flattenToShortString()
        if (!component.isNullOrBlank()) {
            val userId = Process.myUid() / 100000
            if (rootExec("am start --user $userId --display $displayId -n " + VirtualDisplayHost.shellQuote(component))) {
                // am start 返回 0 只代表 ActivityManager 接受了 Intent，不代表窗口真的落到了
                // 目标 display；Android 16 上必须回读 Display #N 的实际 Window。
                repeat(4) {
                    if (hasWindowOnDisplay(displayId)) return true
                    runCatching { Thread.sleep(250L) }
                }
            }
        }
        if (launchWithActivityOptions(context, displayId, intent)) return true
        return launchOnMainThenMove(context, displayId, intent)
    }

    /**
     * 在副屏打开网页：优先 root 的 `am start -a VIEW -d <url>`；失败才回退
     * ActivityOptions.setLaunchDisplayId。URL 只走独立参数，不拼进组件名。
     *
     * 不能发裸的隐式 VIEW：这台 ROM 上裸 VIEW 会打开「默认浏览器应用」选择页
     * （com.android.intentresolver/.ChooserActivity），am 仍然返回 0，但目标
     * display 没有窗口。这里先解析已安装的浏览器包并显式带 -p，再用
     * hasWindowOnDisplay 回读，绝不把 chooser 当成成功。
     */
    fun launchUrlOnVirtualDisplay(context: Context, displayId: Int, url: String): Boolean {
        if (!VdContract.isVirtual(displayId)) return false
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return false
        val uri = Uri.parse(trimmed)
        val userId = Process.myUid() / 100000
        val packageName = resolveViewPackage(context, uri)
        val base = "am start --user $userId --display $displayId -a android.intent.action.VIEW -d " +
            VirtualDisplayHost.shellQuote(trimmed)
        val command = if (packageName.isNullOrBlank()) base else base + " -p " + VirtualDisplayHost.shellQuote(packageName)
        if (rootExec(command)) {
            repeat(4) {
                if (hasWindowOnDisplay(displayId)) return true
                runCatching { Thread.sleep(250L) }
            }
        }
        val viewIntent = Intent(Intent.ACTION_VIEW, uri)
        if (!packageName.isNullOrBlank()) viewIntent.setPackage(packageName)
        if (launchWithActivityOptions(context, displayId, viewIntent)) return true
        return launchOnMainThenMove(context, displayId, viewIntent)
    }

    /**
     * URL 的 VIEW Intent 在本机没有稳定默认浏览器：优先用已知可用且已安装的浏览器，
     * 否则让 PackageManager 给出候选。只返回真实包名，不返回 chooser。
     */
    private fun resolveViewPackage(context: Context, uri: Uri): String? {
        val preferred = listOf(
            "net.quetta.browser",
            "mark.via",
            "com.android.chrome",
            "org.mozilla.firefox",
            "com.microsoft.emmx"
        )
        for (packageName in preferred) {
            val installed = runCatching {
                context.packageManager.getPackageInfo(packageName, 0)
                true
            }.getOrDefault(false)
            if (installed) return packageName
        }
        val query = Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_DEFAULT)
        return runCatching {
            context.packageManager.queryIntentActivities(query, 0)
                .asSequence()
                .mapNotNull { it.activityInfo?.packageName }
                .firstOrNull { it != "com.android.intentresolver" }
        }.getOrNull()
    }

    private fun launchWithActivityOptions(context: Context, displayId: Int, intent: Intent): Boolean {
        val launched = runCatching {
            val optionsClass = Class.forName("android.app.ActivityOptions")
            val options = optionsClass.getMethod("makeBasic").invoke(null)
            optionsClass.getMethod("setLaunchDisplayId", Int::class.javaPrimitiveType)
                .invoke(options, displayId)
            val bundle = optionsClass.getMethod("toBundle").invoke(options) as? Bundle
            context.startActivity(
                Intent(intent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                bundle
            )
            true
        }.getOrDefault(false)
        if (!launched) return false
        // Android 16 上 setLaunchDisplayId 可能被 SafeActivityOptions 静默忽略，
        // startActivity 不抛异常但窗口仍在主屏；必须回读目标 display 的实际 window。
        repeat(3) {
            if (hasWindowOnDisplay(displayId)) return true
            runCatching { Thread.sleep(250L) }
        }
        return false
    }

    private fun hasWindowOnDisplay(displayId: Int): Boolean {
        // Android 16 的 dumpsys window 既有 `Display #13: [...]` 也有无冒号的
        // `Display #13` 段；不能只匹配带冒号的旧格式。窗口实际归属看 Window #
        // 条目后面的 mDisplayId=。
        val output = rootExecOutput(
            "dumpsys window 2>/dev/null | grep -B2 -A1 'mDisplayId=$displayId' | head -20"
        ) ?: return false
        return output.contains("Window #") && output.contains("mDisplayId=$displayId")
    }

    /**
     * 最后兜底：Android 16 的 SafeActivityOptions 会因为缺少 ADD_TRUSTED_DISPLAY 拒绝
     * `am start --display` 与 setLaunchDisplayId。先在主屏正常启动，再用 root app_process
     * 调 IActivityTaskManager.moveRootTaskToDisplay(taskId, targetDisplayId)。
     *
     * 主路线仍是上面的 am start --display；这条只在两条标准路径都失败时执行。
     */
    private fun launchOnMainThenMove(context: Context, displayId: Int, intent: Intent): Boolean {
        val launchIntent = Intent(intent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val packageName = launchIntent.component?.packageName ?: runCatching {
            val query = Intent(launchIntent)
                .addCategory(Intent.CATEGORY_DEFAULT)
                .addCategory(Intent.CATEGORY_BROWSABLE)
            context.packageManager.queryIntentActivities(query, 0)
                .asSequence()
                .mapNotNull { it.activityInfo?.packageName }
                .firstOrNull()
        }.getOrNull() ?: runCatching {
            // 某些 ROM 的浏览器只声明 DEFAULT，不声明 BROWSABLE；再试一次裸 VIEW。
            context.packageManager.queryIntentActivities(Intent(launchIntent), 0)
                .asSequence()
                .mapNotNull { it.activityInfo?.packageName }
                .firstOrNull()
        }.getOrNull() ?: return false
        // 隐式 URL 在该 ROM 上没有 default，显式 setPackage 后系统才会选中浏览器。
        if (launchIntent.component == null) launchIntent.setPackage(packageName)
        val started = runCatching {
            context.startActivity(launchIntent)
            true
        }.getOrDefault(false)
        if (!started) return false
        repeat(5) {
            if (moveTaskToDisplay(context, 0, displayId, packageName)) return true
            runCatching { Thread.sleep(400L) }
        }
        return false
    }

    /** 通用 task 搬屏，供 launchOnMainThenMove 使用；moveToMainDisplay 仍是固定的 0 目标。 */
    private fun moveTaskToDisplay(
        context: Context,
        sourceDisplayId: Int,
        targetDisplayId: Int,
        packageName: String
    ): Boolean = runBridge(
        context,
        JSONObject()
            .put("action", "move_task_to_display")
            .put("display_id", sourceDisplayId)
            .put("target_display_id", targetDisplayId)
            .put("package_name", packageName)
    )?.optBoolean("ok") == true

    // ------------------------------------------------------------ root 注入

    fun tapOnDisplay(displayId: Int, x: Int, y: Int): Boolean =
        rootExec("input -d $displayId tap $x $y")

    fun swipeOnDisplay(
        displayId: Int,
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        durationMs: Int = 300
    ): Boolean =
        rootExec("input -d $displayId swipe $x1 $y1 $x2 $y2 ${durationMs.coerceIn(30, 3000)}")

    fun keyOnDisplay(displayId: Int, keyCode: Int): Boolean =
        rootExec("input -d $displayId keyevent $keyCode")

    /** input text 只支持 ASCII；空格和中文返回 false，不偷偷把输入打到主屏。 */
    fun textOnDisplay(displayId: Int, text: String): Boolean {
        if (text.any { it.toInt() > 127 || it == ' ' }) return false
        return rootExec("input -d $displayId text " + VirtualDisplayHost.shellQuote(text))
    }

    private fun rootExec(command: String): Boolean = rootExecResult(command).first

    private fun rootExecOutput(command: String): String? =
        rootExecResult(command).takeIf { it.first }?.second

    private fun rootExecResult(command: String): Pair<Boolean, String> = runCatching {
        val process = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
        val output = AtomicReference("")
        val latch = CountDownLatch(1)
        Thread({
            output.set(
                runCatching {
                    BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8)).readText()
                }.getOrDefault("")
            )
            latch.countDown()
        }, "vd-root-exec-reader").apply { isDaemon = true }.start()
        val drained = latch.await(8, TimeUnit.SECONDS)
        val exit = if (drained) runCatching { process.waitFor() }.getOrDefault(-1) else -1
        (drained && exit == 0) to output.get()
    }.getOrDefault(false to "")

    // ------------------------------------------------------------- 读界面

    /**
     * 取副屏上的窗口。必须开 flagRetrieveInteractiveWindows，
     * 否则 getWindowsOnAllDisplays() 只给主屏。
     */
    fun windowsOnDisplay(service: AccessibilityService, displayId: Int): List<AccessibilityWindowInfo> {
        val raw = runCatching {
            AccessibilityService::class.java
                .getMethod("getWindowsOnAllDisplays")
                .invoke(service) as? SparseArray<*>
        }.getOrNull()
        val windows = runCatching {
            @Suppress("UNCHECKED_CAST")
            raw?.get(displayId) as? List<AccessibilityWindowInfo>
        }.getOrNull().orEmpty()
        return windows.filter {
            it.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY &&
                it.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD
        }
    }

    /** 副屏当前应有的活动窗口：图层最高者优先，附带 active/focused 再排序一次。 */
    fun observeOnDisplay(service: AccessibilityService, displayId: Int): ObserveResult {
        val windows = windowsOnDisplay(service, displayId)
        val sorted = windows.sortedWith(
            compareByDescending<AccessibilityWindowInfo> { it.layer }
                .thenByDescending { it.isFocused || it.isActive }
        )
        return ObserveResult(windows, sorted.firstOrNull())
    }

    fun activeWindowOnDisplay(service: AccessibilityService, displayId: Int): AccessibilityWindowInfo? =
        observeOnDisplay(service, displayId).active

    // ------------------------------------------------------------- 截图

    /**
     * 截指定显示屏：优先 ImageReader 最新帧，没帧才走 AccessibilityService.takeScreenshot(displayId)。
     * takeScreenshot 是 API 30+ 的方法，本地用低版本 android.jar 编译时也必须走反射。
     */
    fun screenshotOnDisplay(service: AccessibilityService, displayId: Int): Bitmap? {
        VirtualDisplayHost.captureLatestFrame(displayId, 800L)?.let { return it }
        return screenshotViaAccessibility(service, displayId)
    }

    private fun screenshotViaAccessibility(service: AccessibilityService, displayId: Int): Bitmap? {
        if (Build.VERSION.SDK_INT < 30) return null
        val callbackClass = runCatching {
            Class.forName("android.accessibilityservice.AccessibilityService\$TakeScreenshotCallback")
        }.getOrNull() ?: return null
        val method = runCatching {
            AccessibilityService::class.java.getMethod(
                "takeScreenshot",
                Int::class.javaPrimitiveType,
                Executor::class.java,
                callbackClass
            )
        }.getOrNull() ?: return null

        val result = AtomicReference<Bitmap?>(null)
        val latch = CountDownLatch(1)
        val executor = Executor { command -> Thread(command, "vd-screenshot-callback").start() }
        val handler = InvocationHandler { _, called, args ->
            when (called?.name) {
                "onSuccess" -> {
                    val screenshot = args?.getOrNull(0)
                    result.set(bitmapFromScreenshot(screenshot))
                    latch.countDown()
                }
                "onFailure" -> latch.countDown()
            }
            null
        }
        val callback = Proxy.newProxyInstance(callbackClass.classLoader, arrayOf(callbackClass), handler)
        val scheduled = runCatching {
            method.invoke(service, displayId, executor, callback)
            true
        }.getOrDefault(false)
        if (!scheduled) return null
        runCatching { latch.await(3, TimeUnit.SECONDS) }
        return result.get()
    }

    private fun bitmapFromScreenshot(screenshot: Any?): Bitmap? {
        if (screenshot == null) return null
        return runCatching {
            val hardwareBuffer = screenshot.javaClass.getMethod("getHardwareBuffer").invoke(screenshot)
            val colorSpace = screenshot.javaClass.getMethod("getColorSpace").invoke(screenshot)
            if (hardwareBuffer == null) return null
            val hardwareBufferClass = Class.forName("android.hardware.HardwareBuffer")
            val colorSpaceClass = Class.forName("android.graphics.ColorSpace")
            val wrap = Bitmap::class.java.getMethod("wrapHardwareBuffer", hardwareBufferClass, colorSpaceClass)
            val bitmap = wrap.invoke(null, hardwareBuffer, colorSpace) as? Bitmap
            val copied = bitmap?.copy(Bitmap.Config.ARGB_8888, false)
            if (copied !== bitmap) runCatching { bitmap?.recycle() }
            copied
        }.also {
            runCatching {
                val hardwareBuffer = screenshot.javaClass.getMethod("getHardwareBuffer").invoke(screenshot)
                hardwareBuffer?.javaClass?.getMethod("close")?.invoke(hardwareBuffer)
            }
        }.getOrNull()
    }

    // --------------------------------------------------------- 搬回物理主屏

    /**
     * 把副屏里的任务原位搬到主屏。走到这一步说明需要用户本人看/操作
     * （收银台、验证码、FLAG_SECURE 窗口），不是后台任务了。
     */
    fun moveToMainDisplay(context: Context, displayId: Int, packageName: String? = null): Boolean =
        runBridge(
            context,
            JSONObject()
                .put("action", "move_to_main")
                .put("display_id", displayId)
                .put("package_name", packageName.orEmpty())
        )?.optBoolean("ok") == true

    /** 另起一个 uid 0 的 app_process 跑一次性动作（主副屏之间搬任务），不复用 hold 进程。 */
    private fun runBridge(context: Context, payload: JSONObject): JSONObject? {
        return runCatching {
            val command = "CLASSPATH=" + VirtualDisplayHost.shellQuote(context.applicationInfo.sourceDir) +
                " app_process /system/bin ${VdContract.BRIDGE_CLASS}"
            val process = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
            process.outputStream.write((payload.toString() + "\n").toByteArray(Charsets.UTF_8))
            process.outputStream.flush()
            process.outputStream.close()
            var result: JSONObject? = null
            BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8)).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.startsWith(VdContract.RESULT_PREFIX)) {
                        result = runCatching {
                            JSONObject(line.removePrefix(VdContract.RESULT_PREFIX).trim())
                        }.getOrNull()
                        break
                    }
                }
            }
            process.waitFor()
            result
        }.getOrNull()
    }
}
