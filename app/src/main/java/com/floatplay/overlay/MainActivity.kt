package com.floatplay.overlay

import android.app.Activity
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.SharedPreferences
import android.database.ContentObserver
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.widget.*
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {
    private lateinit var playSwitch: Switch
    private lateinit var rotateSwitch: Switch
    private lateinit var brightnessSwitch: Switch
    private lateinit var tabsSwitch: Switch
    private lateinit var photosSwitch: Switch
    private lateinit var macrosSwitch: Switch
    private lateinit var snippetsSwitch: Switch
    private lateinit var speakSwitch: Switch
    private lateinit var masterSwitch: Switch
    private lateinit var edgeTreeSwitch: Switch
    private lateinit var selectToSpeakButton: Button
    private var activeToast: Toast? = null
    private var observingSelectToSpeak = false
    private val selectToSpeakObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            if (::selectToSpeakButton.isInitialized) refreshSelectToSpeakButton()
        }
    }
    // Tools can also be switched from the floating tools wheel while this screen is open.
    private val preferenceListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == OverlayService.KEY_MASTER_ENABLED ||
            key == OverlayService.KEY_EDGE_TREE_ENABLED ||
            ToolSettings.tools.any { OverlayService.enabledKey(it) == key }
        ) {
            refreshControls()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildScreen()
    }

    override fun onStart() {
        super.onStart()
        ToolSettings.prefs(this).registerOnSharedPreferenceChangeListener(preferenceListener)
        registerSelectToSpeakObserver()
    }

    override fun onStop() {
        unregisterSelectToSpeakObserver()
        ToolSettings.prefs(this).unregisterOnSharedPreferenceChangeListener(preferenceListener)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        if (::playSwitch.isInitialized) {
            refreshControls()
            if (overlayAllowed() && OverlayService.shouldRun(this)) OverlayService.start(this)
        }
    }

    private fun buildScreen() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), dp(24))
            setBackgroundColor(0xFF10151C.toInt())
        }
        selectToSpeakButton = Button(this).apply {
            isAllCaps = false
            textSize = 16f
            minHeight = dp(48)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            contentDescription = getString(R.string.select_to_speak_button_description)
            setOnClickListener { toggleSelectToSpeak() }
        }
        root.addView(selectToSpeakButton, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(16) })
        root.addView(TextView(this).apply {
            text = getString(R.string.widget_screen_description)
            textSize = 15f
            setTextColor(0xFFB6C2CF.toInt())
            setPadding(0, 0, 0, dp(24))
        })

        edgeTreeSwitch = addEdgeTreeCard(root)
        addAiModelCard(root)
        masterSwitch = addWidgetRow(root, R.string.master_widget_title, R.string.master_widget_description)
        playSwitch = addWidgetRow(root, R.string.play_widget_title, R.string.play_widget_description)
        rotateSwitch = addWidgetRow(root, R.string.rotate_widget_title, R.string.rotate_widget_description)
        brightnessSwitch = addWidgetRow(root, R.string.brightness_widget_title, R.string.brightness_widget_description)
        tabsSwitch = addWidgetRow(root, R.string.tabs_widget_title, R.string.tabs_widget_description)
        photosSwitch = addWidgetRow(root, R.string.photos_widget_title, R.string.photos_widget_description)
        macrosSwitch = addWidgetRow(root, R.string.macros_widget_title, R.string.macros_widget_description)
        snippetsSwitch = addWidgetRow(root, R.string.snippets_widget_title, R.string.snippets_widget_description)
        speakSwitch = addWidgetRow(root, R.string.speak_widget_title, R.string.speak_widget_description)
        root.addView(Button(this).apply {
            text = getString(R.string.add_home_widget)
            setOnClickListener {
                val manager = getSystemService(AppWidgetManager::class.java)
                if (manager.isRequestPinAppWidgetSupported) {
                    manager.requestPinAppWidget(ComponentName(this@MainActivity, ToolsWidget::class.java), null, null)
                } else Toast.makeText(this@MainActivity, R.string.add_widget_manually, Toast.LENGTH_LONG).show()
            }
        })
        val screen = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF10151C.toInt())
            setOnApplyWindowInsetsListener { view, insets ->
                val bars = insets.getInsets(android.view.WindowInsets.Type.systemBars())
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
        }
        val header = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(24), dp(12), dp(24), dp(12))
        }
        header.addView(TextView(this).apply {
            text = getString(R.string.app_name)
            textSize = 24f
            setTextColor(0xFFF2F5FA.toInt())
        }, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(Button(this).apply {
            text = getString(R.string.permissions_title)
            textSize = 14f
            setOnClickListener { startActivity(Intent(this@MainActivity, PermissionsActivity::class.java)) }
        })
        screen.addView(header)
        screen.addView(ScrollView(this).apply { addView(root) }, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(screen)
        refreshControls()
    }

    private fun addWidgetRow(root: LinearLayout, title: Int, description: Int): Switch {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            setBackgroundColor(0xFF202B35.toInt())
        }
        val label = TextView(this).apply {
            text = getString(title)
            textSize = 18f
            setTextColor(0xFFF2F5FA.toInt())
        }
        card.addView(label)
        card.addView(TextView(this).apply {
            text = getString(description)
            textSize = 14f
            setTextColor(0xFFB6C2CF.toInt())
            setPadding(0, dp(4), 0, dp(8))
        })
        val toggle = Switch(this).apply { text = getString(R.string.widget_enabled) }
        card.addView(toggle)
        val tool = when (title) {
            R.string.play_widget_title -> OverlayService.WIDGET_PLAY
            R.string.rotate_widget_title -> OverlayService.WIDGET_ROTATE
            R.string.brightness_widget_title -> OverlayService.WIDGET_BRIGHTNESS
            R.string.photos_widget_title -> OverlayService.WIDGET_PHOTOS
            R.string.macros_widget_title -> OverlayService.WIDGET_MACROS
            R.string.snippets_widget_title -> OverlayService.WIDGET_SNIPPETS
            R.string.speak_widget_title -> OverlayService.WIDGET_SPEAK
            R.string.master_widget_title -> OverlayService.WIDGET_MASTER
            else -> OverlayService.WIDGET_TABS
        }
        if (tool == OverlayService.WIDGET_SNIPPETS) {
            card.addView(Button(this).apply {
                setText(R.string.snippets_manage)
                setOnClickListener { startActivity(Intent(this@MainActivity, SnippetsActivity::class.java)) }
            })
        }
        addSettings(card, tool)
        root.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
        return toggle
    }

    private fun addSettings(card: LinearLayout, tool: String) {
        val prefs = ToolSettings.prefs(this)
        fun label(value: String) = TextView(this).apply {
            text = value
            setTextColor(0xFFB6C2CF.toInt())
            setPadding(0, dp(12), 0, dp(4))
            card.addView(this)
        }
        if (tool != OverlayService.WIDGET_MASTER) addTapChoice(card, tool, ::label)
        if (tool == OverlayService.WIDGET_PHOTOS) {
            addDragChoice(card, ::label, PhotosCrop.KEY_ROTATION_PX, R.string.photos_rotation_increment, listOf(
                0 to R.string.photos_step_smallest,
                1 to R.string.photos_step_1_scrub,
                24 to R.string.photos_step_24_rotate,
                25 to R.string.photos_step_25_rotate,
                27 to R.string.photos_step_27,
                28 to R.string.photos_step_28,
                30 to R.string.photos_step_30,
                32 to R.string.photos_step_32,
                36 to R.string.photos_step_36,
                40 to R.string.photos_step_40_rotate,
                48 to R.string.photos_step_48,
            ))
            addDragChoice(card, ::label, PhotosCrop.KEY_TRANSLATION_PX, R.string.photos_translation_increment, listOf(
                0 to R.string.photos_step_smallest,
                1 to R.string.photos_step_1_move,
                22 to R.string.photos_step_22,
                24 to R.string.photos_step_24_move,
                25 to R.string.photos_step_25_move,
                40 to R.string.photos_step_40_move,
            ))
        }
        if (tool == OverlayService.WIDGET_TABS) {
            val direction = label(getString(if (prefs.getBoolean(TabControls.REVERSE_SWIPE, false))
                R.string.tab_direction_reversed else R.string.tab_direction_default))
            card.addView(Switch(this).apply {
                text = getString(R.string.tab_reverse_swipe)
                isChecked = prefs.getBoolean(TabControls.REVERSE_SWIPE, false)
                setOnCheckedChangeListener { _, reversed ->
                    prefs.edit().putBoolean(TabControls.REVERSE_SWIPE, reversed).apply()
                    direction.text = getString(if (reversed) R.string.tab_direction_reversed else R.string.tab_direction_default)
                }
            })
        }
        if (tool == OverlayService.WIDGET_SPEAK) {
            addSpeakSettings(card, ::label)
        }
        val minimumSize = ToolSettings.minSize(tool)
        val maximumSize = ToolSettings.maxSize(tool)
        val sizeLabel = label(getString(R.string.button_size, ToolSettings.size(this, tool)))
        card.addView(SeekBar(this).apply {
            max = maximumSize - minimumSize
            progress = ToolSettings.size(this@MainActivity, tool) - minimumSize
            contentDescription = getString(R.string.size_description, minimumSize, maximumSize)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onStartTrackingTouch(bar: SeekBar?) = Unit
                override fun onStopTrackingTouch(bar: SeekBar?) = Unit
                override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    val size = progress + minimumSize
                    sizeLabel.text = getString(R.string.button_size, size)
                    prefs.edit().putInt("${tool}_size", size).apply()
                    updateAppearance()
                }
            })
        })
        if (tool == OverlayService.WIDGET_BRIGHTNESS) return
        card.addView(FloatingColorPicker(this, tool) { color ->
            prefs.edit().putInt("${tool}_color", color).apply()
            updateAppearance()
        })
    }

    private fun addTapChoice(card: LinearLayout, tool: String, label: (String) -> TextView) {
        val prefs = ToolSettings.prefs(this)
        label(getString(R.string.tap_count))
        val taps = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item,
                (1..ToolSettings.MAX_TAPS).map { getString(R.string.tap_count_value, it) })
            setSelection(ToolSettings.taps(this@MainActivity, tool) - 1)
            contentDescription = getString(R.string.tap_count)
        }
        card.addView(taps)
        taps.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val count = position + 1
                if (count == ToolSettings.taps(this@MainActivity, tool)) return
                if (ToolSettings.tools.any { it != tool && count == ToolSettings.taps(this@MainActivity, it) }) {
                    Toast.makeText(this@MainActivity, R.string.tap_count_conflict, Toast.LENGTH_LONG).show()
                    taps.setSelection(ToolSettings.taps(this@MainActivity, tool) - 1)
                } else prefs.edit().putInt("${tool}_taps", count).apply()
            }
        }
    }

    private fun addDragChoice(
        card: LinearLayout,
        label: (String) -> TextView,
        key: String,
        title: Int,
        choices: List<Pair<Int, Int>>,
    ) {
        label(getString(title))
        val prefs = ToolSettings.prefs(this)
        val stored = prefs.getInt(key, 0)
        val selected = choices.indexOfFirst { it.first == stored }.coerceAtLeast(0)
        val spinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                choices.map { getString(it.second) },
            )
            setSelection(selected)
            contentDescription = getString(title)
        }
        card.addView(spinner)
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val px = choices[position].first
                if (px == prefs.getInt(key, 0)) return
                prefs.edit().putInt(key, px).apply()
            }
        }
    }

    private fun updateAppearance() {
        if (OverlayService.shouldRun(this)) OverlayService.start(this)
    }

    private fun refreshControls() {
        val prefs = getSharedPreferences(OverlayService.PREFS, MODE_PRIVATE)
        val overlayReady = overlayAllowed()
        val rotateReady = Settings.System.canWrite(this)
        val macroAccess = MacroAccessibilityService.accessibilityEnabled(this)
        playSwitch.setOnCheckedChangeListener(null)
        rotateSwitch.setOnCheckedChangeListener(null)
        brightnessSwitch.setOnCheckedChangeListener(null)
        tabsSwitch.setOnCheckedChangeListener(null)
        photosSwitch.setOnCheckedChangeListener(null)
        macrosSwitch.setOnCheckedChangeListener(null)
        snippetsSwitch.setOnCheckedChangeListener(null)
        speakSwitch.setOnCheckedChangeListener(null)
        masterSwitch.setOnCheckedChangeListener(null)
        edgeTreeSwitch.setOnCheckedChangeListener(null)
        edgeTreeSwitch.isChecked = overlayReady && OverlayService.edgeTreeEnabled(this)
        edgeTreeSwitch.isEnabled = overlayReady
        masterSwitch.isChecked = overlayReady && OverlayService.masterEnabled(this)
        masterSwitch.isEnabled = overlayReady
        playSwitch.isChecked = overlayReady && prefs.getBoolean(OverlayService.KEY_PLAY_ENABLED, false)
        rotateSwitch.isChecked = overlayReady && rotateReady && prefs.getBoolean(OverlayService.KEY_ROTATE_ENABLED, false)
        playSwitch.isEnabled = overlayReady
        rotateSwitch.isEnabled = overlayReady && rotateReady
        brightnessSwitch.isChecked = overlayReady && rotateReady && prefs.getBoolean(OverlayService.KEY_BRIGHTNESS_ENABLED, false)
        brightnessSwitch.isEnabled = overlayReady && rotateReady
        tabsSwitch.isChecked = prefs.getBoolean(OverlayService.KEY_TABS_ENABLED, false)
        tabsSwitch.isEnabled = overlayReady && TabControls.accessibilityEnabled(this)
        photosSwitch.isChecked = prefs.getBoolean(OverlayService.KEY_PHOTOS_ENABLED, false)
        photosSwitch.isEnabled = overlayReady && PhotosCropService.accessibilityEnabled(this)
        macrosSwitch.isChecked = macroAccess && prefs.getBoolean(OverlayService.KEY_MACROS_ENABLED, false)
        macrosSwitch.isEnabled = overlayReady && macroAccess
        snippetsSwitch.isChecked = macroAccess && prefs.getBoolean(OverlayService.KEY_SNIPPETS_ENABLED, false)
        snippetsSwitch.isEnabled = overlayReady && macroAccess
        speakSwitch.isChecked = macroAccess && prefs.getBoolean(OverlayService.KEY_SPEAK_ENABLED, false)
        speakSwitch.isEnabled = overlayReady && macroAccess
        playSwitch.setOnCheckedChangeListener { _, enabled -> toggleWidget(OverlayService.WIDGET_PLAY, enabled) }
        rotateSwitch.setOnCheckedChangeListener { _, enabled -> toggleWidget(OverlayService.WIDGET_ROTATE, enabled) }
        brightnessSwitch.setOnCheckedChangeListener { _, enabled -> toggleWidget(OverlayService.WIDGET_BRIGHTNESS, enabled) }
        tabsSwitch.setOnCheckedChangeListener { _, enabled -> toggleWidget(OverlayService.WIDGET_TABS, enabled) }
        photosSwitch.setOnCheckedChangeListener { _, enabled -> toggleWidget(OverlayService.WIDGET_PHOTOS, enabled) }
        macrosSwitch.setOnCheckedChangeListener { _, enabled -> toggleWidget(OverlayService.WIDGET_MACROS, enabled) }
        snippetsSwitch.setOnCheckedChangeListener { _, enabled -> toggleWidget(OverlayService.WIDGET_SNIPPETS, enabled) }
        speakSwitch.setOnCheckedChangeListener { _, enabled -> toggleWidget(OverlayService.WIDGET_SPEAK, enabled) }
        masterSwitch.setOnCheckedChangeListener { _, enabled -> toggleMaster(enabled) }
        edgeTreeSwitch.setOnCheckedChangeListener { _, enabled -> toggleEdgeTree(enabled) }
        refreshSelectToSpeakButton()
    }

    private fun addEdgeTreeCard(root: LinearLayout): Switch {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            setBackgroundColor(0xFF202B35.toInt())
        }
        card.addView(TextView(this).apply {
            text = getString(R.string.edge_tree_title)
            textSize = 18f
            setTextColor(0xFFF2F5FA.toInt())
        })
        card.addView(TextView(this).apply {
            text = getString(R.string.edge_tree_description)
            textSize = 14f
            setTextColor(0xFFB6C2CF.toInt())
            setPadding(0, dp(4), 0, dp(8))
        })
        val toggle = Switch(this).apply { text = getString(R.string.widget_enabled) }
        card.addView(toggle)

        val minH = ToolSettings.MIN_EDGE_HEIGHT
        val maxH = ToolSettings.MAX_EDGE_HEIGHT
        val heightLabel = TextView(this).apply {
            text = getString(R.string.edge_tree_height, ToolSettings.edgeTreeHeight(this@MainActivity))
            setTextColor(0xFFB6C2CF.toInt())
            setPadding(0, dp(12), 0, dp(4))
        }
        card.addView(heightLabel)
        card.addView(SeekBar(this).apply {
            max = maxH - minH
            progress = ToolSettings.edgeTreeHeight(this@MainActivity) - minH
            contentDescription = getString(R.string.edge_tree_height_description, minH, maxH)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onStartTrackingTouch(bar: SeekBar?) = Unit
                override fun onStopTrackingTouch(bar: SeekBar?) = Unit
                override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    val height = progress + minH
                    heightLabel.text = getString(R.string.edge_tree_height, height)
                    ToolSettings.setEdgeTreeHeight(this@MainActivity, height)
                    updateAppearance()
                }
            })
        })
        val minOpacity = ToolSettings.MIN_EDGE_OPACITY
        val maxOpacity = ToolSettings.MAX_EDGE_OPACITY
        val opacityLabel = TextView(this).apply {
            text = getString(R.string.edge_tree_opacity, ToolSettings.edgeTreeOpacity(this@MainActivity))
            setTextColor(0xFFB6C2CF.toInt())
            setPadding(0, dp(12), 0, dp(4))
        }
        card.addView(opacityLabel)
        card.addView(SeekBar(this).apply {
            max = maxOpacity - minOpacity
            progress = ToolSettings.edgeTreeOpacity(this@MainActivity) - minOpacity
            contentDescription = getString(R.string.edge_tree_opacity_description, minOpacity, maxOpacity)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onStartTrackingTouch(bar: SeekBar?) = Unit
                override fun onStopTrackingTouch(bar: SeekBar?) = Unit
                override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    val opacity = progress + minOpacity
                    opacityLabel.text = getString(R.string.edge_tree_opacity, opacity)
                    ToolSettings.setEdgeTreeOpacity(this@MainActivity, opacity)
                    updateAppearance()
                }
            })
        })
        card.addView(FloatingColorPicker(this, OverlayService.WIDGET_EDGE_TREE) { color ->
            ToolSettings.prefs(this).edit().putInt("${OverlayService.WIDGET_EDGE_TREE}_color", color).apply()
            updateAppearance()
        })
        card.addView(Button(this).apply {
            text = getString(R.string.edge_tree_reset_position)
            isAllCaps = false
            setOnClickListener {
                ToolSettings.resetEdgeTreePosition(this@MainActivity)
                updateAppearance()
                showToast(getString(R.string.edge_tree_position_reset), Toast.LENGTH_SHORT)
            }
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        root.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
        return toggle
    }

    private fun addAiModelCard(root: LinearLayout) {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            setBackgroundColor(0xFF202B35.toInt())
        }
        card.addView(TextView(this).apply {
            text = getString(R.string.ai_default_title)
            textSize = 18f
            setTextColor(0xFFF2F5FA.toInt())
        })
        card.addView(TextView(this).apply {
            text = getString(R.string.ai_default_description)
            textSize = 14f
            setTextColor(0xFFB6C2CF.toInt())
            setPadding(0, dp(4), 0, dp(8))
        })
        card.addView(Switch(this).apply {
            text = getString(R.string.ai_default_auto_apply)
            isChecked = AiModelCatalogStore.autoApplyEnabled(this@MainActivity)
            setOnCheckedChangeListener { _, on -> AiModelCatalogStore.setAutoApplyEnabled(this@MainActivity, on) }
        })
        val families = listOf(
            AiFamily.GEMINI to R.string.ai_family_gemini,
            AiFamily.ANTIGRAVITY_APP to R.string.ai_family_agy_app,
            AiFamily.ANTIGRAVITY_WEB to R.string.ai_family_agy_web,
        )
        for ((family, labelRes) in families) addAiFamilyRow(card, family, labelRes)
        root.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
    }

    private fun addAiFamilyRow(card: LinearLayout, family: AiFamily, labelRes: Int) {
        card.addView(TextView(this).apply {
            text = getString(labelRes)
            setTextColor(0xFFB6C2CF.toInt())
            setPadding(0, dp(14), 0, dp(2))
        })
        val catalog = AiModelCatalogStore.catalog(this, family)
        val saved = AiModelCatalogStore.defaultTarget(this, family)
        val models = catalog.models.filter { !it.locked }.toMutableList()
        if (models.none { AiModelParsing.modelMatches(it.displayName, saved.model) }) {
            models.add(0, AiModelOption(saved.model, saved.model, supportsThinking = true))
        }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val modelSpinner = Spinner(this)
        val thinkSpinner = Spinner(this)
        modelSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, models.map { it.displayName })
        modelSpinner.contentDescription = getString(labelRes)
        row.addView(modelSpinner, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(thinkSpinner, LinearLayout.LayoutParams(0, -2, 1f))
        card.addView(row)

        fun levelsFor(opt: AiModelOption): List<String> =
            if (!opt.supportsThinking) emptyList() else opt.thinkingLevels.ifEmpty { catalog.thinkingLevels }

        fun bindThinking(opt: AiModelOption, preferred: String?) {
            val levels = levelsFor(opt)
            thinkSpinner.visibility = if (levels.isEmpty()) View.INVISIBLE else View.VISIBLE
            thinkSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, levels)
            val idx = levels.indexOfFirst { AiModelParsing.thinkingMatches(it, preferred) }.coerceAtLeast(0)
            if (levels.isNotEmpty()) thinkSpinner.setSelection(idx)
        }

        fun persist() {
            val opt = models.getOrNull(modelSpinner.selectedItemPosition) ?: return
            val level = if (levelsFor(opt).isEmpty()) {
                saved.thinking
            } else {
                thinkSpinner.selectedItem?.toString() ?: saved.thinking
            }
            AiModelCatalogStore.setDefaultTarget(this, family, AiSelectionTarget(opt.displayName, level))
        }

        val startIdx = models.indexOfFirst { AiModelParsing.modelMatches(it.displayName, saved.model) }.coerceAtLeast(0)
        modelSpinner.setSelection(startIdx)
        bindThinking(models[startIdx], saved.thinking)
        var ready = false
        modelSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (!ready) return
                bindThinking(models[position], AiModelCatalogStore.defaultTarget(this@MainActivity, family).thinking)
                persist()
            }
        }
        thinkSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (ready) persist()
            }
        }
        card.post { ready = true }
    }

    private fun toggleEdgeTree(enabled: Boolean) {
        if (enabled && !overlayAllowed()) {
            Toast.makeText(this, R.string.overlay_permission_needed, Toast.LENGTH_SHORT).show()
            refreshControls()
            return
        }
        ToolSettings.prefs(this).edit().putBoolean(OverlayService.KEY_EDGE_TREE_ENABLED, enabled).apply()
        if (OverlayService.shouldRun(this)) OverlayService.start(this) else OverlayService.stop(this)
        refreshControls()
    }

    private fun refreshSelectToSpeakButton() {
        val active = SelectToSpeak.isActive(this)
        selectToSpeakButton.text = getString(
            if (active) R.string.select_to_speak_button_on else R.string.select_to_speak_button_off
        )
        selectToSpeakButton.setTextColor(if (active) Color.WHITE else 0xFFF2F5FA.toInt())
        selectToSpeakButton.background = GradientDrawable().apply {
            cornerRadius = dp(10).toFloat()
            setColor(if (active) 0xFF0B8A7A.toInt() else 0xFF202B35.toInt())
            setStroke(dp(1), if (active) 0xFF6EDAE5.toInt() else 0xFF3A4B5C.toInt())
        }
    }

    private fun toggleSelectToSpeak() {
        if (!SelectToSpeak.isInstalled(this)) {
            showToast(getString(R.string.select_to_speak_not_installed), Toast.LENGTH_LONG)
            return
        }
        if (!SelectToSpeak.available(this)) {
            showToast(getString(R.string.select_to_speak_access_needed, ExtraDim.GRANT_COMMAND), Toast.LENGTH_LONG)
            return
        }
        val active = SelectToSpeak.toggle(this)
        refreshSelectToSpeakButton()
        when (active) {
            true -> showToast(getString(R.string.select_to_speak_on), Toast.LENGTH_SHORT)
            false -> showToast(getString(R.string.select_to_speak_off), Toast.LENGTH_SHORT)
            null -> showToast(getString(R.string.select_to_speak_failed), Toast.LENGTH_SHORT)
        }
    }

    private fun registerSelectToSpeakObserver() {
        if (observingSelectToSpeak) return
        for (key in SelectToSpeak.OBSERVED_KEYS) {
            contentResolver.registerContentObserver(Settings.Secure.getUriFor(key), false, selectToSpeakObserver)
        }
        observingSelectToSpeak = true
    }

    private fun unregisterSelectToSpeakObserver() {
        if (!observingSelectToSpeak) return
        contentResolver.unregisterContentObserver(selectToSpeakObserver)
        observingSelectToSpeak = false
    }

    private fun showToast(message: String, duration: Int) {
        activeToast?.cancel()
        activeToast = Toast.makeText(this, message, duration).also { it.show() }
    }

    private fun toggleMaster(enabled: Boolean) {
        if (enabled && !overlayAllowed()) {
            Toast.makeText(this, R.string.overlay_permission_needed, Toast.LENGTH_SHORT).show()
            refreshControls()
            return
        }
        ToolSettings.prefs(this).edit().putBoolean(OverlayService.KEY_MASTER_ENABLED, enabled)
            .putBoolean(OverlayService.KEY_MASTER_SHOWN, enabled).apply()
        if (OverlayService.shouldRun(this)) OverlayService.start(this) else OverlayService.stop(this)
        refreshControls()
    }

    private fun toggleWidget(widget: String, enabled: Boolean) {
        val needsWriteAccess = widget in listOf(OverlayService.WIDGET_ROTATE, OverlayService.WIDGET_BRIGHTNESS) && !Settings.System.canWrite(this)
        if (enabled && !overlayAllowed()) {
            Toast.makeText(this, R.string.overlay_permission_needed, Toast.LENGTH_SHORT).show()
            refreshControls()
            return
        }
        if (enabled && needsWriteAccess) {
            Toast.makeText(this, R.string.rotation_permission_needed, Toast.LENGTH_SHORT).show()
            refreshControls()
            return
        }
        if (enabled && widget == OverlayService.WIDGET_TABS && !TabControls.accessibilityEnabled(this)) {
            Toast.makeText(this, R.string.tab_accessibility_needed, Toast.LENGTH_LONG).show()
            refreshControls()
            return
        }
        if (enabled && widget == OverlayService.WIDGET_PHOTOS && !PhotosCropService.accessibilityEnabled(this)) {
            Toast.makeText(this, R.string.photos_accessibility_needed, Toast.LENGTH_LONG).show()
            refreshControls()
            return
        }
        if (enabled && OverlayService.usesMacroAccess(widget) && !MacroAccessibilityService.accessibilityEnabled(this)) {
            Toast.makeText(this, R.string.macro_accessibility_needed, Toast.LENGTH_LONG).show()
            refreshControls()
            return
        }
        getSharedPreferences(OverlayService.PREFS, MODE_PRIVATE).edit()
            .putBoolean(OverlayService.enabledKey(widget), enabled)
            .apply()
        if (OverlayService.shouldRun(this)) OverlayService.start(this) else OverlayService.stop(this)
        refreshControls()
    }

    private fun addSpeakSettings(card: LinearLayout, label: (String) -> TextView) {
        val modes = listOf(
            SpeakMode.SINGLE_ITEM to R.string.speak_mode_single,
            SpeakMode.SAME_SENDER to R.string.speak_mode_sender,
            SpeakMode.TO_END to R.string.speak_mode_end,
        )
        label(getString(R.string.speak_mode_label))
        val modeSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                modes.map { getString(it.second) },
            )
            setSelection(modes.indexOfFirst { it.first == ToolSettings.speakMode(this@MainActivity) }.coerceAtLeast(0))
            contentDescription = getString(R.string.speak_mode_label)
        }
        card.addView(modeSpinner)
        modeSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                ToolSettings.setSpeakMode(this@MainActivity, modes[position].first)
            }
        }

        val engines = listOf(
            SpeakEngine.POPUP to R.string.speak_engine_popup,
            SpeakEngine.ON_SCREEN to R.string.speak_engine_on_screen,
        )
        label(getString(R.string.speak_engine_label))
        val engineSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                engines.map { getString(it.second) },
            )
            setSelection(engines.indexOfFirst { it.first == ToolSettings.speakEngine(this@MainActivity) }.coerceAtLeast(0))
            contentDescription = getString(R.string.speak_engine_label)
        }
        card.addView(engineSpinner)
        engineSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                ToolSettings.setSpeakEngine(this@MainActivity, engines[position].first)
            }
        }

        card.addView(Switch(this).apply {
            text = getString(R.string.speak_auto_turn_off)
            isChecked = ToolSettings.speakAutoTurnOff(this@MainActivity)
            setPadding(0, dp(10), 0, dp(4))
            setOnCheckedChangeListener { _, enabled ->
                ToolSettings.setSpeakAutoTurnOff(this@MainActivity, enabled)
            }
        })
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
