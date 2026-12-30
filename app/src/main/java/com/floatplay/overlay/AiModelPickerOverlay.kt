package com.floatplay.overlay

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import kotlin.math.roundToInt

/**
 * Compact dark floating chooser for selecting an AI model and thinking/effort level
 * on the active Gemini / Antigravity interface, toggling auto-apply, and refreshing discovery.
 */
internal class AiModelPickerOverlay(
    private val context: Context,
    private val surface: AiSurface,
    private val catalog: AiCatalog,
    private val currentState: AiCurrentState?,
    private val defaultTarget: AiSelectionTarget,
    private var autoApplyEnabled: Boolean,
    private val onApply: (target: AiSelectionTarget, saveAsDefault: Boolean) -> Unit,
    private val onToggleAutoApply: (Boolean) -> Unit,
    private val onRefresh: () -> Unit,
) {
    private val manager = context.getSystemService(WindowManager::class.java)
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private var rootView: View? = null

    private var selectedModel: String = resolveInitialModel()
    private var selectedThinking: String = resolveInitialThinking()
    private var saveAsDefault: Boolean = true

    private val modelButtons = mutableListOf<Pair<AiModelOption, TextView>>()
    private val thinkingButtons = mutableListOf<Pair<String, TextView>>()
    private var thinkingSection: View? = null
    private var applyButton: TextView? = null

    private val accent get() = ToolSettings.edgeTreeColor(context)

    fun show() {
        dismiss()
        val scrim = FrameLayout(context).apply {
            setBackgroundColor(0x88000000.toInt())
            setOnClickListener { dismiss() }
        }

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(16))
            background = GradientDrawable().apply {
                cornerRadius = dp(20).toFloat()
                setColor(0xFA131B24.toInt())
                setStroke(dp(1).coerceAtLeast(1), 0x44FFFFFF)
            }
            elevation = dp(12).toFloat()
            isClickable = true
        }

        // Header row: title + interface badge + Refresh + Close
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleStack = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        titleStack.addView(
            TextView(context).apply {
                text = context.getString(R.string.ai_model_picker_title)
                textSize = 17f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(Color.WHITE)
            },
        )
        val currentSummary = buildString {
            append(surface.displayName)
            if (currentState?.model != null) {
                append(" · ")
                append(currentState.model)
                if (!currentState.thinking.isNullOrBlank()) {
                    append(" ")
                    append(currentState.thinking)
                }
            }
        }
        titleStack.addView(
            TextView(context).apply {
                text = currentSummary
                textSize = 12f
                setTextColor(0xAAFFFFFF.toInt())
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            },
        )
        header.addView(titleStack, LinearLayout.LayoutParams(0, -2, 1f))

        header.addView(
            pillButton(context.getString(R.string.ai_model_refresh), secondary = true) {
                dismiss()
                handler.postDelayed({ onRefresh() }, 80L)
            },
            LinearLayout.LayoutParams(-2, dp(34)).apply { marginEnd = dp(6) },
        )
        header.addView(
            pillButton("✕", secondary = true) { dismiss() },
            LinearLayout.LayoutParams(dp(34), dp(34)),
        )
        card.addView(header, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })

        // Models section
        card.addView(sectionLabel(context.getString(R.string.ai_model_section_models)))
        val modelList = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        modelButtons.clear()
        for (option in catalog.models) {
            val row = TextView(context).apply {
                text = if (option.locked) "${option.displayName} (locked)" else option.displayName
                textSize = 14f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setPadding(dp(14), dp(10), dp(14), dp(10))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                isEnabled = !option.locked
                setOnClickListener {
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    selectedModel = option.displayName
                    refreshSelectionStyles()
                }
            }
            modelButtons.add(option to row)
            modelList.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })
        }
        val modelScroll = ScrollView(context).apply {
            addView(modelList, FrameLayout.LayoutParams(-1, -2))
        }
        card.addView(
            modelScroll,
            LinearLayout.LayoutParams(-1, if (catalog.models.size > 5) dp(220) else -2).apply { bottomMargin = dp(10) },
        )

        // Thinking / Effort section
        val thinkWrap = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        thinkWrap.addView(sectionLabel(context.getString(R.string.ai_model_section_thinking)))
        val thinkRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        thinkingButtons.clear()
        for (level in catalog.thinkingLevels) {
            val chip = TextView(context).apply {
                text = level
                textSize = 13f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                gravity = Gravity.CENTER
                setPadding(dp(8), dp(9), dp(8), dp(9))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setOnClickListener {
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    selectedThinking = level
                    refreshSelectionStyles()
                }
            }
            thinkingButtons.add(level to chip)
            thinkRow.addView(chip, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(6) })
        }
        thinkWrap.addView(thinkRow, LinearLayout.LayoutParams(-1, -2))
        thinkingSection = thinkWrap
        card.addView(thinkWrap, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })

        // Auto-apply toggle row (default ON)
        val autoRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(6), dp(4), dp(6))
        }
        autoRow.addView(
            TextView(context).apply {
                text = context.getString(R.string.ai_model_auto_apply_label)
                textSize = 13.5f
                setTextColor(0xE6FFFFFF.toInt())
            },
            LinearLayout.LayoutParams(0, -2, 1f),
        )
        autoRow.addView(
            Switch(context).apply {
                isChecked = autoApplyEnabled
                setOnCheckedChangeListener { _, checked ->
                    autoApplyEnabled = checked
                    onToggleAutoApply(checked)
                }
            },
        )
        card.addView(autoRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })

        // Action buttons: Apply + Save Default
        val apply = TextView(context).apply {
            textSize = 15f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(12), dp(14), dp(12))
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                val target = AiSelectionTarget(selectedModel, selectedThinking)
                dismiss()
                handler.postDelayed({ onApply(target, saveAsDefault) }, 80L)
            }
        }
        applyButton = apply
        card.addView(apply, LinearLayout.LayoutParams(-1, -2))

        val cardWidth = (manager.currentWindowMetrics.bounds.width() - dp(40)).coerceAtMost(dp(360))
        scrim.addView(card, FrameLayout.LayoutParams(cardWidth, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }

        refreshSelectionStyles()
        try {
            manager.addView(scrim, params)
            rootView = scrim
        } catch (_: RuntimeException) {
            rootView = null
        }
    }

    fun dismiss() {
        rootView?.let { view ->
            try {
                manager.removeView(view)
            } catch (_: RuntimeException) {
            }
        }
        rootView = null
    }

    private fun resolveInitialModel(): String {
        val preferred = defaultTarget.model
        val matched = catalog.models.firstOrNull { !it.locked && AiModelParsing.modelMatches(it.displayName, preferred) }
        return matched?.displayName ?: catalog.models.firstOrNull { !it.locked }?.displayName ?: preferred
    }

    private fun resolveInitialThinking(): String {
        val preferred = defaultTarget.thinking
        val matched = catalog.thinkingLevels.firstOrNull { AiModelParsing.thinkingMatches(it, preferred) }
        return matched ?: catalog.thinkingLevels.lastOrNull() ?: preferred
    }

    private fun refreshSelectionStyles() {
        val accentColor = accent
        val accentFg = if (Color.luminance(accentColor) > 0.45f) 0xFF10151C.toInt() else Color.WHITE
        val stroke = dp(1).coerceAtLeast(1)

        var selectedSupportsThinking = true
        for ((opt, view) in modelButtons) {
            val selected = AiModelParsing.modelMatches(opt.displayName, selectedModel)
            if (selected) selectedSupportsThinking = opt.supportsThinking
            view.background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(
                    when {
                        opt.locked -> 0x441E2833
                        selected -> accentColor
                        else -> 0xFF1B2633.toInt()
                    },
                )
                setStroke(
                    if (selected) dp(2) else stroke,
                    if (selected) Color.WHITE else 0x2EFFFFFF,
                )
            }
            view.setTextColor(
                when {
                    opt.locked -> 0x66FFFFFF
                    selected -> accentFg
                    else -> Color.WHITE
                },
            )
        }

        thinkingSection?.visibility = if (selectedSupportsThinking && catalog.thinkingLevels.isNotEmpty()) View.VISIBLE else View.GONE

        for ((level, view) in thinkingButtons) {
            val selected = AiModelParsing.thinkingMatches(level, selectedThinking)
            view.background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(if (selected) accentColor else 0xFF1B2633.toInt())
                setStroke(if (selected) dp(2) else stroke, if (selected) Color.WHITE else 0x2EFFFFFF)
            }
            view.setTextColor(if (selected) accentFg else Color.WHITE)
        }

        applyButton?.apply {
            val label = if (selectedSupportsThinking) "$selectedModel · $selectedThinking" else selectedModel
            text = context.getString(R.string.ai_model_apply_button, label)
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(accentColor)
            }
            setTextColor(accentFg)
        }
    }

    private fun sectionLabel(title: String): TextView = TextView(context).apply {
        text = title
        textSize = 12f
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        setTextColor(0x99FFFFFF.toInt())
        setPadding(dp(2), 0, 0, dp(6))
    }

    private fun pillButton(label: String, secondary: Boolean, onClick: () -> Unit): TextView = TextView(context).apply {
        text = label
        textSize = 12.5f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        gravity = Gravity.CENTER
        setPadding(dp(10), 0, dp(10), 0)
        setTextColor(Color.WHITE)
        background = GradientDrawable().apply {
            cornerRadius = dp(10).toFloat()
            setColor(if (secondary) 0xFF22303F.toInt() else accent)
            setStroke(dp(1).coerceAtLeast(1), 0x33FFFFFF)
        }
        setOnClickListener { onClick() }
    }

    private fun dp(value: Int): Int = (value * context.resources.displayMetrics.density).roundToInt()
}
