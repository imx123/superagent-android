package superagent.android.nativecapability

import android.app.Activity
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.BaseAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import superagent.android.BuildConfig

/** Foreground-only settings screen. App discovery never grants anything by itself. */
class NotificationAppPickerActivity : Activity() {
    private val store by lazy { NativeCapabilityStore(this) }
    private lateinit var search: EditText
    private lateinit var status: TextView
    private lateinit var adapter: Rows
    private var catalog = emptyList<NotificationApp>()
    private var selected = emptySet<String>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (BuildConfig.PROTECT_SENSITIVE_WINDOWS) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val padding = (16 * resources.displayMetrics.density).toInt()
        adapter = Rows()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding, padding, padding)
        }
        root.addView(TextView(this).apply { text = "选定通知应用"; textSize = 22f })
        search = EditText(this).apply {
            hint = "搜索应用名或包名"
            setSingleLine(true)
            setText(savedInstanceState?.getString("notificationSearch").orEmpty())
        }
        root.addView(search)
        status = TextView(this)
        root.addView(status)
        root.addView(ListView(this).apply { adapter = this@NotificationAppPickerActivity.adapter },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.isFocusableInTouchMode = true
        root.requestFocus()
        setContentView(root)
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = render()
            override fun afterTextChanged(s: Editable?) = Unit
        })
    }

    override fun onResume() {
        super.onResume()
        catalog = notificationAppCatalog()
        render()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("notificationSearch", search.text.toString())
        super.onSaveInstanceState(outState)
    }

    private fun render() {
        selected = store.notificationPackages()
        adapter.rows = notificationAppRows(catalog, selected, search.text.toString())
        status.text = "已选 ${selected.size} · ${adapter.rows.size} 个结果"
        adapter.notifyDataSetChanged()
    }

    private inner class Rows : BaseAdapter() {
        var rows = emptyList<NotificationApp>()
        override fun getCount() = rows.size
        override fun getItem(position: Int) = rows[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val app = getItem(position)
            return ((convertView as? CheckBox) ?: CheckBox(this@NotificationAppPickerActivity)).apply {
                setOnCheckedChangeListener(null)
                text = if (!app.eligible) "${app.packageName}（当前不可用，可取消）"
                    else "${app.label}\n${app.packageName}"
                isChecked = app.packageName in selected
                minHeight = (56 * resources.displayMetrics.density).toInt()
                setOnCheckedChangeListener { _, checked ->
                    val current = store.notificationPackages()
                    val next = updateNotificationSelection(current, app, checked)
                    if (next != current) {
                        store.setNotificationPackages(next)
                        HostNotificationListenerState.clear()
                    }
                    render()
                }
            }
        }
    }
}
