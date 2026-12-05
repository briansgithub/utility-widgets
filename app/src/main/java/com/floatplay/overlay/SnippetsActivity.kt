package com.floatplay.overlay

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast

class SnippetsActivity : Activity() {
    private lateinit var store: MacroStore
    private lateinit var list: ListView
    private lateinit var empty: TextView
    private lateinit var add: Button
    private var snippets: List<MacroSnippet>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = MacroStore(this)
        val screen = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setOnApplyWindowInsetsListener { view, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                view.setPadding(bars.left + dp(24), bars.top + dp(12), bars.right + dp(24), bars.bottom + dp(12))
                insets
            }
        }
        val header = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        header.addView(TextView(this).apply {
            setText(R.string.snippets_widget_title)
            textSize = 24f
            isAccessibilityHeading = true
        }, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(Button(this).apply {
            setText(R.string.permissions_done)
            setOnClickListener { finish() }
        })
        screen.addView(header)

        add = Button(this).apply {
            setText(R.string.snippets_add)
            setOnClickListener { editSnippet(null) }
        }
        screen.addView(add, LinearLayout.LayoutParams(-1, -2))

        list = ListView(this).apply {
            setOnItemClickListener { _, _, index, _ -> editSnippet(index) }
        }
        empty = TextView(this).apply { setPadding(dp(16), dp(16), dp(16), dp(16)) }
        screen.addView(FrameLayout(this).apply {
            addView(list)
            addView(empty)
            list.emptyView = empty
        }, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(screen)
    }

    override fun onResume() {
        super.onResume()
        showSnippets(readSnippets())
    }

    private fun readSnippets() = try {
        store.loadSnippets()
    } catch (_: Exception) {
        null
    }

    private fun showSnippets(entries: List<MacroSnippet>?) {
        snippets = entries
        add.isEnabled = entries != null
        empty.setText(if (entries == null) R.string.snippets_load_error else R.string.snippets_empty)
        list.adapter = object : ArrayAdapter<MacroSnippet>(this, android.R.layout.simple_list_item_2, entries.orEmpty()) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val row = convertView ?: layoutInflater.inflate(android.R.layout.simple_list_item_2, parent, false)
                val entry = getItem(position)!!
                row.findViewById<TextView>(android.R.id.text1).text = entry.name
                row.findViewById<TextView>(android.R.id.text2).apply {
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    text = entry.text
                }
                return row
            }
        }
    }

    private fun editSnippet(index: Int?) {
        val current = snippets ?: return
        val existing = index?.let { current[it] }
        val name = EditText(this).apply {
            setHint(R.string.snippets_label)
            isSingleLine = true
            setText(existing?.name.orEmpty())
        }
        val text = EditText(this).apply {
            setHint(R.string.snippets_text)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 3
            maxLines = 7
            gravity = Gravity.TOP or Gravity.START
            setText(existing?.text.orEmpty())
        }
        val fields = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), 0, dp(24), 0)
            addView(name, LinearLayout.LayoutParams(-1, -2))
            addView(text, LinearLayout.LayoutParams(-1, -2))
        }
        val builder = AlertDialog.Builder(this)
            .setTitle(if (existing == null) R.string.snippets_add else R.string.snippets_edit)
            .setView(fields)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.snippets_save, null)
        if (existing != null) builder.setNeutralButton(R.string.snippets_remove, null)
        val dialog = builder.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).apply {
            setOnClickListener {
                val label = name.text.toString().trim()
                val body = text.text.toString()
                when {
                    label.length !in 1..64 -> name.error = getString(R.string.snippets_label_error)
                    label != existing?.name && current.indices.any { it != index && current[it].name.equals(label, ignoreCase = true) } ->
                        name.error = getString(R.string.snippets_label_duplicate)
                    body.isBlank() -> text.error = getString(R.string.snippets_text_error)
                    else -> {
                        val updated = current.toMutableList()
                        val entry = MacroSnippet(label, body)
                        if (index == null) updated.add(entry) else updated[index] = entry
                        if (save(current, updated)) dialog.dismiss()
                    }
                }
            }
        }
        if (existing != null) dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle(getString(R.string.snippets_remove_title, existing.name))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.snippets_remove) { _, _ ->
                    if (save(current, current.filterIndexed { position, _ -> position != index })) dialog.dismiss()
                }.show()
        }
    }

    private fun save(expected: List<MacroSnippet>, updated: List<MacroSnippet>): Boolean {
        val latest = readSnippets()
        if (latest != expected) {
            showSnippets(latest)
            Toast.makeText(this, R.string.snippets_changed, Toast.LENGTH_LONG).show()
            return false
        }
        try {
            store.saveSnippets(updated)
        } catch (_: Exception) {
            Toast.makeText(this, R.string.snippets_save_error, Toast.LENGTH_LONG).show()
            return false
        }
        showSnippets(updated)
        return true
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
