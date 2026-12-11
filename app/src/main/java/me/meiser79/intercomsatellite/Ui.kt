package me.meiser79.intercomsatellite

import android.content.Context
import android.graphics.Color
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.AttrRes
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.appbar.MaterialToolbar

/** Small shared helpers for the Material 3 screens. */
internal object Ui {
    /**
     * Toolbar with a back arrow. Arrow and title are children of the same toolbar row, so they are
     * vertically aligned.
     */
    fun setupSubScreen(activity: AppCompatActivity, @StringRes title: Int): MaterialToolbar {
        val toolbar = activity.findViewById<MaterialToolbar>(R.id.toolbar)
        toolbar.setTitle(title)
        toolbar.setNavigationIcon(R.drawable.ic_arrow_back)
        toolbar.setNavigationContentDescription(R.string.nav_back)
        toolbar.setNavigationOnClickListener { activity.onBackPressedDispatcher.onBackPressed() }
        return toolbar
    }

    /**
     * Keeps scrolling content clear of the navigation bar (edge-to-edge). The app bar handles the
     * status bar itself.
     */
    fun applyBottomInsets(view: View) {
        val left = view.paddingLeft
        val top = view.paddingTop
        val right = view.paddingRight
        val bottom = view.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(view) { v, insets ->
            val bars = insets.getInsets(BARS)
            v.setPadding(left + bars.left, top, right + bars.right, bottom + bars.bottom)
            insets
        }
    }

    /** Lifts a floating button above the navigation bar / gesture area (edge-to-edge). */
    fun applyFabInsets(fab: View) {
        val lp = fab.layoutParams as ViewGroup.MarginLayoutParams
        val right = lp.rightMargin
        val bottom = lp.bottomMargin
        ViewCompat.setOnApplyWindowInsetsListener(fab) { v, insets ->
            val bars = insets.getInsets(BARS)
            val params = v.layoutParams as ViewGroup.MarginLayoutParams
            params.rightMargin = right + bars.right
            params.bottomMargin = bottom + bars.bottom
            v.layoutParams = params
            insets
        }
    }

    private val BARS = WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()

    /** Resolves a color attribute from the current (dynamic) theme. */
    fun color(context: Context, @AttrRes attr: Int): Int {
        val value = TypedValue()
        if (!context.theme.resolveAttribute(attr, value, true)) return Color.TRANSPARENT
        return if (value.resourceId != 0) context.getColor(value.resourceId) else value.data
    }

    fun primary(context: Context): Int = color(context, androidx.appcompat.R.attr.colorPrimary)

    fun onSurfaceVariant(context: Context): Int =
        color(context, com.google.android.material.R.attr.colorOnSurfaceVariant)

    fun toast(context: Context, @StringRes message: Int) {
        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
    }

    fun toast(context: Context, message: String?) {
        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
    }

    /** Fills an included item_setting_row. An empty subtitle hides the second line. */
    fun bindRow(row: View, @StringRes title: Int, subtitle: String?, action: Runnable?) {
        row.findViewById<TextView>(R.id.row_title).setText(title)
        val sub = row.findViewById<TextView>(R.id.row_subtitle)
        sub.text = subtitle
        sub.visibility = if (subtitle.isNullOrEmpty()) View.GONE else View.VISIBLE
        // Without an action the row only shows its value.
        row.setOnClickListener(if (action == null) null else View.OnClickListener { action.run() })
        row.isClickable = action != null
    }
}
