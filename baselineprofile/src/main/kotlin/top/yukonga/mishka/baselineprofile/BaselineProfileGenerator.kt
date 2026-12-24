package top.yukonga.mishka.baselineprofile

import android.content.res.Resources
import android.os.Build
import android.os.SystemClock
import androidx.benchmark.macro.junit4.BaselineProfileRule
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import org.junit.Rule
import org.junit.Test
import java.io.File

class BaselineProfileGenerator {

    @get:Rule
    val rule = BaselineProfileRule()

    @Test
    fun startup() = rule.collect(
        packageName = BuildConfig.TARGET_APP_ID,
        includeInStartupProfile = true,
    ) {
        pressHome()
        device.grantNotificationPermission()
        device.resetToInterpreted()
        startActivityAndWait()
        device.waitForIdle()
        SystemClock.sleep(PROFILE_SAVER_DELAY_MS)
    }

    @Test
    fun tabs() {
        val labels = InstrumentationRegistry.getInstrumentation().context.packageManager
            .getResourcesForApplication(BuildConfig.TARGET_APP_ID)
        val settings = labels.targetString("nav_settings")
        val tailscale = labels.targetString("nav_tailscale")
        val featureSummary = labels.targetString("settings_tailscale_summary")
        val configuration = By.desc(labels.targetString("tailscale_configuration")).pkg(BuildConfig.TARGET_APP_ID)
        val otherTabs = listOf("nav_home", "nav_proxy", "nav_subscription", "nav_settings").map { labels.targetString(it) }

        val result = rule.collectWithResults(packageName = BuildConfig.TARGET_APP_ID) {
            pressHome()
            device.grantNotificationPermission()
            device.resetToInterpreted()
            startActivityAndWait()
            device.waitForIdle()

            device.openTab(settings)
            val featureToggle = device.scrollToTailscaleToggle(featureSummary)
            val wasEnabled = featureToggle.isChecked
            var failure: Throwable? = null
            try {
                if (!wasEnabled) {
                    featureToggle.click()
                    device.settle()
                    check(device.scrollToTailscaleToggle(featureSummary).isChecked) {
                        "Could not enable Tailscale for profile capture"
                    }
                }
                for (tab in otherTabs) {
                    device.openTab(tab)
                    device.scrollContent()
                }
                device.openTab(tailscale)
                check(device.wait(Until.hasObject(configuration), UI_TIMEOUT_MS)) {
                    "The Tailscale page did not open for profile capture"
                }
                device.scrollContent()
                SystemClock.sleep(PROFILE_SAVER_DELAY_MS)
            } catch (t: Throwable) {
                failure = t
                throw t
            } finally {
                if (!wasEnabled) {
                    try {
                        device.openTab(settings)
                        val toggle = device.scrollToTailscaleToggle(featureSummary)
                        if (toggle.isChecked) {
                            toggle.click()
                            device.settle()
                            check(!device.scrollToTailscaleToggle(featureSummary).isChecked) {
                                "Could not restore the original Tailscale setting"
                            }
                        }
                    } catch (cleanupError: Throwable) {
                        if (failure != null) failure.addSuppressed(cleanupError) else throw cleanupError
                    }
                }
            }
        }
        check(result.baselineProfiles.any { path ->
            File(path).useLines { lines -> lines.any { TAILSCALE_SCREEN_RULE in it } }
        }) {
            "The baseline profile did not capture the Tailscale screen"
        }
    }

    private fun Resources.targetString(name: String): String {
        val id = getIdentifier(name, "string", BuildConfig.TARGET_APP_ID)
        check(id != 0) { "Target app string not found: $name" }
        return getString(id)
    }

    private fun UiDevice.openTab(label: String) {
        fun findTab(): UiObject2? {
            // 设置页的 Tailscale 开关与标签同名，不能在整个屏幕内查找。
            val navigation = findObject(By.res("main_navigation").pkg(BuildConfig.TARGET_APP_ID)) ?: return null
            val nodes = navigation.findObjects(By.desc(label)) + navigation.findObjects(By.text(label))
            // 取最近的交互节点，避免误点包含标签的整条底栏。
            return nodes.mapNotNull { node ->
                generateSequence(node) { it.parent }.firstOrNull { it.isSelected || it.isClickable }
            }.maxByOrNull { it.visibleCenter.y }
        }
        val tab = checkNotNull(findTab()) { "Navigation tab not found: $label" }
        if (tab.isSelected) return
        val center = tab.visibleCenter
        click(center.x, center.y)
        settle()
        check(findTab()?.isSelected == true) {
            "Navigation tab was not selected: $label at $center"
        }
    }

    private fun UiDevice.scrollToTailscaleToggle(summary: String): UiObject2 {
        val listSelector = By.res("settings_list").pkg(BuildConfig.TARGET_APP_ID)
        val summarySelector = By.text(summary)
        val switchSelector = By.checkable(true)
        repeat(MAX_SETTINGS_SCROLLS) { index ->
            val list = checkNotNull(findObject(listSelector)) { "Settings list not found" }
            val bounds = list.visibleBounds
            val edgeMargin = bounds.height() / 8
            // miuix 的开关节点是 View，不是 android.widget.Switch。
            val row = generateSequence(list.findObject(summarySelector)) { it.parent }.firstOrNull { it.isClickable }
            val toggle = row?.findObject(switchSelector)
            if (toggle != null && toggle.visibleCenter.y in (bounds.top + edgeMargin)..(bounds.bottom - edgeMargin)) {
                return toggle
            }
            // 分栏时屏幕中线可能落在详情页；保留滚动位置时先向列表顶部滑一次。
            val x = bounds.centerX()
            val top = bounds.top + 2 * edgeMargin
            val bottom = bounds.bottom - 2 * edgeMargin
            if (index == 0) swipe(x, top, x, bottom, SWIPE_STEPS)
            else swipe(x, bottom, x, top, SWIPE_STEPS)
            settle()
        }
        error("Tailscale feature switch not found in Settings")
    }

    // 授权框会挡住首帧；ROM 弹窗按钮无标准 resource-id，点不了只能直接授权
    private fun UiDevice.grantNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        executeShellCommand("pm grant ${BuildConfig.TARGET_APP_ID} android.permission.POST_NOTIFICATIONS")
    }

    // HyperOS 装包即 AOT，benchmark 的 compile --reset 回不到解释执行，采集恒为空
    private fun UiDevice.resetToInterpreted() {
        executeShellCommand("cmd package compile -f -m verify ${BuildConfig.TARGET_APP_ID}")
    }

    private fun UiDevice.scrollContent() {
        val x = displayWidth / 2
        swipe(x, displayHeight * 3 / 4, x, displayHeight / 4, SWIPE_STEPS)
        settle()
        swipe(x, displayHeight / 4, x, displayHeight * 3 / 4, SWIPE_STEPS)
        settle()
    }

    // Compose 动画不向 accessibility 报告 busy，waitForIdle 会在切换途中就返回
    private fun UiDevice.settle() {
        waitForIdle()
        SystemClock.sleep(SETTLE_MS)
    }

    private companion object {
        const val MAX_SETTINGS_SCROLLS = 12
        const val SWIPE_STEPS = 10
        const val SETTLE_MS = 600L
        const val UI_TIMEOUT_MS = 5_000L
        const val TAILSCALE_SCREEN_RULE = "Ltop/yukonga/mishka/ui/screen/settings/TailscaleScreenKt;"

        // ART profile saver 的 -Xps-save-resolved-classes-delay-ms 默认 5s
        const val PROFILE_SAVER_DELAY_MS = 7000L
    }
}
