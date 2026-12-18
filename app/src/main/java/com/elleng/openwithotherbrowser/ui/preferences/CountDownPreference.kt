package com.elleng.openwithotherbrowser.ui.preferences

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.TypedArray
import android.graphics.Color
import android.util.AttributeSet
import android.view.View
import androidx.preference.DialogPreference
import com.elleng.openwithotherbrowser.R
import com.elleng.openwithotherbrowser.data.Prefs
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.slider.Slider
import com.google.android.material.textview.MaterialTextView
import kotlin.math.roundToInt

/**
 * 等待时间设置项（原「倒计时自动打开」的时长部分）。
 *
 * 只负责「自动打开前等待几秒」这一个数值：
 * - 弹窗标题为「等待时间」；
 * - 用横向 Slider（0~5 秒、0.1 秒一步）替代竖向 NumberPicker；
 * - 数值以「X 秒」实时显示在 Slider 上方。
 *
 * 「是否自动打开」由设置列表里的「自动跳转」总开关控制；本项只在总开关开启时显示。
 * 时长设为 0 秒时即「自动分流器」：不弹面板、直接分流，摘要与弹窗内均有说明。
 *
 * 存储单位从「0.5 秒/步（0..10）」改为「0.1 秒/步（0..50）」，Prefs 内做一次性迁移。
 */
class CountDownPreference : DialogPreference {

    var steps: Int = 0
        private set

    constructor(context: Context) : super(context)
    constructor(context: Context, attrs: AttributeSet?) : super(context, attrs)
    constructor(context: Context, attrs: AttributeSet?, defStyleAttr: Int) :
        super(context, attrs, defStyleAttr)

    constructor(
        context: Context,
        attrs: AttributeSet?,
        defStyleAttr: Int,
        defStyleRes: Int
    ) : super(context, attrs, defStyleAttr, defStyleRes)

    override fun onGetDefaultValue(a: TypedArray, index: Int): Any = a.getInt(index, 0)

    override fun onSetInitialValue(restorePersistedValue: Boolean, defaultValue: Any?) {
        val value = if (restorePersistedValue) {
            Prefs.getCountDownSteps(context)
        } else {
            (defaultValue as? Int) ?: 0
        }
        setSteps(value, persist = false)
    }

    fun setSteps(value: Int, persist: Boolean = true) {
        steps = value.coerceIn(0, Prefs.COUNT_DOWN_MAX)
        // 0 秒是「自动分流器」这一独立场景，摘要单独说明，避免显示成语义模糊的「0 秒后自动打开」
        summary = if (steps == 0) {
            context.getString(R.string.wait_time_summary_zero)
        } else {
            context.getString(
                R.string.wait_time_summary,
                Prefs.formatSeconds(steps * Prefs.MILLIS_PER_STEP)
            )
        }
        if (persist) {
            Prefs.setCountDownSteps(context, steps)
            notifyChanged()
        }
    }

    /** 取当前主题（含动态取色）解析出的颜色，与分词 Chip 的取色口径一致 */
    private fun resolveColorAttr(attr: Int): Int {
        val ta = context.obtainStyledAttributes(intArrayOf(attr))
        val c = ta.getColor(0, Color.GRAY)
        ta.recycle()
        return c
    }

    override fun onClick() {
        val ctx = context
        val view = View.inflate(ctx, R.layout.dialog_count_down_slider, null)
        val slider = view.findViewById<Slider>(R.id.slider)
        val valueText = view.findViewById<MaterialTextView>(R.id.count_down_value)

        val chipGroup = view.findViewById<ChipGroup>(R.id.chip_seconds)

        // 让 Chip 的选中态与「当前秒数」呼应（单选）：Slider 恰好落在某个整档时点亮对应 Chip，
        // 落在非整档（如 2.7s）时全部不点亮。
        // 选中样式与分词 Chip 完全一致：主色实心背景 + 反色文字（背景/文字颜色对调），
        // 未选中保持透明底 + 弱化文字。MD3 默认 Filter Chip 的选中底色是 secondaryContainer，
        // 与弹窗 surface 太接近，用户看不出选了哪个。
        fun syncChips(secs: Float) {
            val group = chipGroup ?: return
            for (i in 0 until group.childCount) {
                val chip = group.getChildAt(i) as? Chip ?: continue
                val v = (chip.tag as? String)?.toFloatOrNull() ?: continue
                val checked = kotlin.math.abs(v - secs) < 0.001f
                chip.isChecked = checked
                if (checked) {
                    chip.chipBackgroundColor = ColorStateList.valueOf(resolveColorAttr(android.R.attr.colorPrimary))
                    chip.setTextColor(resolveColorAttr(com.google.android.material.R.attr.colorOnPrimary))
                    // 对勾图标同步反色，避免在深色实心背景上变成深色看不见
                    chip.checkedIconTint = ColorStateList.valueOf(
                        resolveColorAttr(com.google.android.material.R.attr.colorOnPrimary)
                    )
                } else {
                    chip.chipBackgroundColor = ColorStateList.valueOf(Color.TRANSPARENT)
                    chip.setTextColor(resolveColorAttr(com.google.android.material.R.attr.colorOnSurfaceVariant))
                }
            }
        }

        // 0 秒不是「0.0 秒」，而是「立刻跳转」这一独立语义，标题文案随之切换
        fun renderValue(secs: Float) {
            valueText.text = if (secs <= 0.001f) {
                ctx.getString(R.string.dialog_title_count_down_zero)
            } else {
                ctx.getString(
                    R.string.dialog_title_count_down,
                    Prefs.formatSeconds((secs * 1000).toLong())
                )
            }
        }

        // 当前步数（0.1 秒/步）→ Slider 值（秒）
        slider.value = steps / 10f
        renderValue(slider.value)
        syncChips(slider.value)

        slider.addOnChangeListener { _, value, _ ->
            renderValue(value)
            syncChips(value)
        }

        // 快捷秒数 Chip：点击把 Slider 直接拨到对应数值（0/0.5/1/2/3/5 秒），
        // 并保证该 Chip 处于选中态（值未变化时 onChange 不触发，需显式再同步一次）。
        chipGroup?.let { group ->
            for (i in 0 until group.childCount) {
                val chip = group.getChildAt(i) as? Chip ?: continue
                chip.setOnClickListener {
                    val secs = (chip.tag as? String)?.toFloatOrNull() ?: return@setOnClickListener
                    slider.value = secs
                    renderValue(secs)
                    syncChips(secs)
                }
            }
        }

        // SafeDialogs：宿主销毁（转屏 / finish）时统一 dismiss，避免窗口泄漏（审查 #8）
        com.elleng.openwithotherbrowser.ui.base.SafeDialogs.show(ctx) {
            MaterialAlertDialogBuilder(ctx)
                .setTitle(R.string.wait_time)
                .setView(view)
                .setPositiveButton(R.string.ok) { _, _ ->
                    // Slider 秒值 → 步数（0.1 秒/步）
                    setSteps((slider.value * 10).roundToInt())
                }
                .setNegativeButton(R.string.cancel, null)
                .create()
        }
    }
}
